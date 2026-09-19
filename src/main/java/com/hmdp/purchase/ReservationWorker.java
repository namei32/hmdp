package com.hmdp.purchase;

import com.hmdp.config.SchedulerProperties;
import com.xxl.job.core.handler.annotation.XxlJob;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
public class ReservationWorker {
    private final ReservationLedger ledger;
    private final ReservationCache cache;
    private final ReservationCoordinator coordinator;
    private final PurchasePublisher publisher;
    private final PurchaseProcessor processor;
    private final SchedulerProperties scheduler;
    private final MeterRegistry metrics;
    private final Semaphore sends;
    private final AtomicBoolean scanning=new AtomicBoolean();
    private long cursor;
    public ReservationWorker(ReservationLedger ledger,ReservationCache cache,ReservationCoordinator coordinator,
                             PurchasePublisher publisher,PurchaseProcessor processor,SchedulerProperties scheduler,
                             PurchaseProperties properties,MeterRegistry metrics) {
        this.ledger=ledger;this.cache=cache;this.coordinator=coordinator;this.publisher=publisher;
        this.processor=processor;this.scheduler=scheduler;this.metrics=metrics;
        sends=new Semaphore(Math.max(1,properties.getMaxInFlight()));
    }
    public CompletableFuture<Boolean> send(PurchaseMessage message) {
        if(!sends.tryAcquire()) return CompletableFuture.completedFuture(false);
        String token=UUID.randomUUID().toString();
        try {
            if(!cache.claim(message,token)) { sends.release();return CompletableFuture.completedFuture(false); }
            return publisher.send(message).handle((result,error)->{
                try {
                    if(error!=null) { count("send_retry");return false; }
                    try { cache.sent(message,token); } catch(RuntimeException lostAck) { count("ack_retry"); }
                    return true;
                } finally { sends.release(); }
            });
        } catch(RuntimeException error) { sends.release();count("send_retry");return CompletableFuture.completedFuture(false); }
    }
    @Scheduled(fixedDelayString="${hmdp.purchase.reservation-scan-ms:100}",scheduler="seckillWorkerScheduler")
    public void scheduled() { if(scheduler.isLocalEnabled()) scan(); }
    @XxlJob("couponReservationRepairJob")
    public void scan() {
        if(!scanning.compareAndSet(false,true)) return;
        try {
            var activities=ledger.activities(cursor,32);
            if(activities.isEmpty()) cursor=0;
            for(var activity:activities) {
                cursor=activity.voucherId();
                if(!"READY".equals(activity.state())) continue;
                try {
                    if(!cache.healthy(activity.voucherId(),activity.epoch())) {
                        coordinator.pause(activity.voucherId(),"Redis reservation keys missing");count("paused");continue;
                    }
                    for(var message:cache.due(activity.voucherId(),activity.epoch(),"send",32)) send(message);
                    for(var message:cache.due(activity.voucherId(),activity.epoch(),"resolve",32)) {
                        var result=processor.abort(message,"QUEUE_EXPIRED",true);
                        if("SUCCEEDED".equals(result.status())) coordinator.syncOrder(
                                new com.hmdp.seckill.SeckillOrderRepository.Purchase(Long.parseLong(result.orderId()),message.userId(),message.voucherId()));
                    }
                } catch(RuntimeException error) { log.warn("reservation repair deferred: voucher={}",activity.voucherId(),error);count("repair_error"); }
            }
            for(var release:ledger.releases(64)) {
                try { coordinator.release(release);count("released"); }
                catch(RuntimeException error) { ledger.retry(release.id(),error);count("release_retry"); }
            }
        } catch(RuntimeException error) { log.warn("reservation scan deferred",error);count("scan_error"); }
        finally { scanning.set(false); }
    }
    private void count(String outcome) { metrics.counter("hmdp.purchase.reservation","outcome",outcome).increment(); }
}

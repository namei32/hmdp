package com.hmdp.seckill;

import com.hmdp.config.SchedulerProperties;
import com.hmdp.messaging.KafkaTopics;
import com.xxl.job.core.handler.annotation.XxlJob;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.hmdp.seckill.SeckillOrderRepository.Delivery;
import static com.hmdp.seckill.SeckillOrderRepository.Destination;

@Slf4j
@Component
public class SeckillOrderWorker {
    @org.springframework.beans.factory.annotation.Autowired
    private com.hmdp.purchase.ReservationCoordinator reservations;
    private final SeckillOrderRepository repository;
    private final SeckillOrderCache cache;
    private final KafkaTemplate<String, Object> kafka;
    private final SeckillOrderProperties properties;
    private final SchedulerProperties scheduler;
    private final Executor executor;
    private final MeterRegistry metrics;
    private final Semaphore inFlight;
    private final AtomicBoolean publishing = new AtomicBoolean(), syncing = new AtomicBoolean(), waking = new AtomicBoolean();

    public SeckillOrderWorker(SeckillOrderRepository repository, SeckillOrderCache cache,
                              KafkaTemplate<String, Object> kafka, SeckillOrderProperties properties,
                              SchedulerProperties scheduler, @Qualifier("seckillWakeupExecutor") Executor executor,
                              MeterRegistry metrics) {
        this.repository = repository;
        this.cache = cache;
        this.kafka = kafka;
        this.properties = properties;
        this.scheduler = scheduler;
        this.executor = executor;
        this.metrics = metrics;
        inFlight = new Semaphore(Math.max(1, properties.getMaxPublishInFlight()));
    }

    @EventListener
    public void wake(SeckillOrderApplication.OrderObserved event) {
        if (!waking.compareAndSet(false, true)) return;
        try {
            executor.execute(() -> {
                try {
                    // Repair an evicted buyer cache on a duplicate/result lookup as well.
                    try { cache.remember(event.purchase()); } catch (RuntimeException ignored) { }
                    sync();
                    publish();
                } finally { waking.set(false); }
            });
        } catch (RuntimeException rejected) {
            waking.set(false);
        }
    }

    @Scheduled(fixedDelayString = "${hmdp.seckill.order.publish-delay-ms:250}", scheduler = "seckillWorkerScheduler")
    public void scheduledPublish() { if (scheduler.isLocalEnabled()) publish(); }

    @Scheduled(fixedDelayString = "${hmdp.seckill.order.cache-delay-ms:500}", scheduler = "seckillWorkerScheduler")
    public void scheduledSync() { if (scheduler.isLocalEnabled()) sync(); }

    @XxlJob("seckillOrderEventPublishJob")
    public void publish() {
        if (!publishing.compareAndSet(false, true)) return;
        try {
            int capacity = Math.min(properties.batchSize(), inFlight.availablePermits());
            if (capacity == 0) return;
            for (Delivery candidate : repository.due(Destination.KAFKA, capacity)) {
                if (!inFlight.tryAcquire()) break;
                Delivery delivery;
                try {
                    delivery = repository.claim(Destination.KAFKA, candidate, Math.max(1, properties.getLeaseSeconds()));
                } catch (RuntimeException error) {
                    inFlight.release();
                    throw error;
                }
                if (delivery == null) { inFlight.release(); continue; }
                try {
                    kafka.send(KafkaTopics.COUPON_ORDER_EVENTS, Long.toString(delivery.purchase().orderId()),
                            SeckillOrderEvent.from(delivery)).whenComplete((result, error) -> {
                        try {
                            if (error == null) {
                                if (repository.complete(Destination.KAFKA, delivery)) count("published");
                            } else retry(Destination.KAFKA, delivery, error);
                        } catch (RuntimeException acknowledgementFailure) {
                            // An expired lease is reclaimed. Its old callback cannot acknowledge the new lease.
                            log.error("seckill event acknowledgement failed: {}", delivery.purchase().orderId(), acknowledgementFailure);
                        } finally { inFlight.release(); }
                    });
                } catch (RuntimeException error) {
                    inFlight.release();
                    retry(Destination.KAFKA, delivery, error);
                }
            }
        } catch (RuntimeException error) {
            count("publish_scan_error");
            log.error("seckill event publish scan failed", error);
        } finally { publishing.set(false); }
    }

    @XxlJob("seckillOrderCacheSyncJob")
    public void sync() {
        if (!syncing.compareAndSet(false, true)) return;
        try {
            for (Delivery candidate : repository.due(Destination.CACHE, properties.batchSize())) {
                Delivery delivery = repository.claim(Destination.CACHE, candidate, Math.max(1, properties.getLeaseSeconds()));
                if (delivery == null) continue;
                try {
                    if(reservations!=null) reservations.syncOrder(delivery.purchase());
                    var inventory = repository.inventory(delivery.purchase().voucherId());
                    if (inventory == null) throw new IllegalStateException("committed order has no inventory");
                    // Hydrate current stock; events never apply arithmetic stock deltas.
                    cache.remember(delivery.purchase());
                    cache.warm(inventory);
                    if ("ORDER_CREATED".equals(delivery.eventType()) || "ORDER_CLOSED".equals(delivery.eventType()))
                        repository.requestVoucherList(delivery.purchase().orderId());
                    if (repository.complete(Destination.CACHE, delivery)) count("cache_synced");
                } catch (RuntimeException error) { retry(Destination.CACHE, delivery, error); }
            }
        } catch (RuntimeException error) {
            count("cache_scan_error");
            log.error("seckill event cache scan failed", error);
        } finally { syncing.set(false); }
    }

    private void retry(Destination destination, Delivery delivery, Throwable error) {
        count(destination == Destination.KAFKA ? "publish_retry" : "cache_retry");
        try {
            repository.retry(destination, delivery, properties.retrySeconds(delivery.attempts()), error.toString());
        } catch (RuntimeException persistenceFailure) {
            log.error("seckill event retry persistence failed: {}", delivery.purchase().orderId(), persistenceFailure);
        }
        log.warn("seckill event delivery deferred: destination={}, orderId={}", destination, delivery.purchase().orderId(), error);
    }

    private void count(String action) { metrics.counter("hmdp.seckill.order.events", "action", action).increment(); }
}

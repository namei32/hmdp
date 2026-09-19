package com.hmdp.purchase;

import com.hmdp.seckill.*;
import com.hmdp.seckill.SeckillOrderRepository.Purchase;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PurchaseProcessor {
    private final PurchaseRequestRepository requests;
    private final SeckillOrderRepository orders;
    private final ReservationLedger ledger;
    private final PurchaseProperties properties;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate transaction;
    public PurchaseProcessor(PurchaseRequestRepository requests,SeckillOrderRepository orders,
                             PurchaseProperties properties,SeckillOrderProperties limits,
                             PlatformTransactionManager manager,ApplicationEventPublisher events,ReservationLedger ledger) {
        this.requests=requests;this.orders=orders;this.properties=properties;this.events=events;this.ledger=ledger;
        transaction=new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(Math.max(1,limits.getTransactionTimeoutSeconds()));
    }
    public PurchaseResult process(PurchaseMessage message) {
        message.validate();
        PurchaseResult result;
        for(int attempt=0;;attempt++) {
            try { result=transaction.execute(status->execute(message));break; }
            catch(PessimisticLockingFailureException contention) { if(attempt>=1) throw contention; }
        }
        if("SUCCEEDED".equals(result.status())) {
            try { events.publishEvent(new SeckillOrderApplication.OrderObserved(
                    new Purchase(Long.parseLong(result.orderId()),message.userId(),message.voucherId()))); }
            catch(RuntimeException ignored) { /* A committed outbox survives a lost wake-up. */ }
        }
        return result;
    }
    private PurchaseResult execute(PurchaseMessage message) {
        var activity=ledger.lock(message.voucherId());
        var prior=requests.find(message.userId(),message.requestId());
        if(prior!=null && prior.voucherId()!=message.voucherId()) {
            ledger.release(message);
            return new PurchaseResult(message.requestId(),"REJECTED",null,"REQUEST_REBOUND","请求标识已用于另一张优惠券");
        }
        var request=requests.lock(message);
        if(request.terminal()) {
            if("REJECTED".equals(request.status())) ledger.release(message);
            return request.result();
        }
        if(activity.epoch()!=message.epoch()) return reject(message,"EPOCH_REPLACED");
        if(!"READY".equals(activity.state())) throw new IllegalStateException("Activity is paused; retain request for recovery");
        if(orders.userPurchase(message.userId(),message.voucherId())!=null) return reject(message,"ALREADY_PURCHASED");
        long now=requests.now();
        if(message.admittedAt()>now+5000) return reject(message,"INVALID_ADMISSION_TIME");
        if(now-message.admittedAt()>properties.getMaxQueueSeconds()*1000L) return reject(message,"QUEUE_EXPIRED");
        var inventory=orders.inventory(message.voucherId());
        if(inventory==null) return reject(message,"VOUCHER_NOT_FOUND");
        if(message.admittedAt()<inventory.beginMillis() || message.admittedAt()>=inventory.endMillis()) return reject(message,"OUTSIDE_ACTIVITY");
        var purchase=new Purchase(SeckillOrderApplication.orderId(message.userId(),message.voucherId(),message.requestId()),
                message.userId(),message.voucherId());
        try { orders.insertOrder(purchase); }
        catch(SeckillOrderTransaction.Unavailable invalid) { return reject(message,"VOUCHER_UNAVAILABLE"); }
        if(!requests.decrement(message)) {
            orders.discardUncommitted(purchase);
            // A Redis permit with no database stock is an integrity incident. Do not resell that token.
            ledger.pause(message.voucherId(),"Preallocated permit rejected by authoritative stock; reconcile before reopening");
            return reject(message,"INVENTORY_MISMATCH");
        }
        orders.enqueue(purchase);
        return requests.finish(message,purchase.orderId(),null);
    }
    private PurchaseResult reject(PurchaseMessage message,String reason) {
        var result=requests.finish(message,null,reason);
        ledger.release(message);
        return result;
    }
    /** Separate transaction: rollback of a failed creation must not erase the terminal decision. */
    public PurchaseResult abort(PurchaseMessage message,String reason,boolean onlyExpired) {
        message.validate();
        return transaction.execute(status->{
            ledger.lock(message.voucherId());
            var prior=requests.find(message.userId(),message.requestId());
            if(prior!=null && prior.voucherId()!=message.voucherId()) {
                ledger.release(message);
                return new PurchaseResult(message.requestId(),"REJECTED",null,"REQUEST_REBOUND","请求标识已用于另一张优惠券");
            }
            var request=requests.lock(message);
            if(request.terminal()) {
            if("REJECTED".equals(request.status())) ledger.release(message);
            return request.result();
        }
            if(onlyExpired && requests.now()-message.admittedAt()<properties.getMaxQueueSeconds()*1000L)
                return PurchaseResult.unknown(message.requestId());
            return reject(message,reason);
        });
    }
}

package com.hmdp.purchase;

import com.hmdp.merchant.MerchantAccess;
import com.hmdp.seckill.SeckillOrderRepository;
import com.hmdp.trade.TradeException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ReservationCoordinator {
    private final ReservationLedger ledger;
    private final ReservationCache cache;
    private final SeckillOrderRepository orders;
    private final JdbcTemplate jdbc;
    private final MerchantAccess access;
    private final TransactionTemplate transaction;
    public ReservationCoordinator(ReservationLedger ledger,ReservationCache cache,SeckillOrderRepository orders,
                                  JdbcTemplate jdbc,MerchantAccess access,PlatformTransactionManager manager) {
        this.ledger=ledger;this.cache=cache;this.orders=orders;this.jdbc=jdbc;this.access=access;
        transaction=new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(10);
    }
    public long prepare(long voucher) {
        var activity=ledger.activity(voucher);
        if(activity==null) { ledger.register(voucher);activity=ledger.activity(voucher); }
        if(activity==null) throw TradeException.missing();
        if("NEW".equals(activity.state())) return rebuild(voucher,false);
        if(!"READY".equals(activity.state())) throw new TradeException(503,"活动库存正在核对，请稍后再试");
        if(!cache.healthy(voucher,activity.epoch())) {
            pause(voucher,"Redis reservation state missing; fenced recovery required");
            throw new TradeException(503,"活动库存正在恢复，请保留原请求标识");
        }
        return activity.epoch();
    }
    public long recover(long shop,long voucher) {
        access.requireManage(shop);
        if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM tb_voucher WHERE id=? AND shop_id=?)",Boolean.class,voucher,shop)))
            throw TradeException.missing();
        ledger.register(voucher);
        return rebuild(voucher,true);
    }
    /** The activity lock fences consumers. Stock-changing closes also take this lock. */
    private long rebuild(long voucher,boolean force) {
        long[] ownedEpoch={0};
        try {
            long allocated=transaction.execute(status->{
                var activity=ledger.lock(voucher);
                if(!force && !"NEW".equals(activity.state())) {
                    if(!"READY".equals(activity.state()) || !cache.healthy(voucher,activity.epoch()))
                        throw new IllegalStateException("Concurrent initialization requires recovery");
                    return -activity.epoch();
                }
                long next=activity.epoch()+1;
                ledger.allocating(voucher,next);
                return next;
            });
            if(allocated<0) return -allocated;
            ownedEpoch[0]=allocated;
            return transaction.execute(status->{
                var activity=ledger.lock(voucher);
                if(activity.epoch()!=allocated || !"RECOVERING".equals(activity.state()))
                    throw new IllegalStateException("Recovery was superseded");
                long epoch=allocated;
                cache.pause(voucher);
                var inventory=orders.inventory(voucher);
                if(inventory==null) throw TradeException.missing();
                long active=jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=? AND status<>4",Long.class,voucher);
                int total=jdbc.queryForObject("SELECT total_stock FROM tb_seckill_voucher WHERE voucher_id=?",Integer.class,voucher);
                if(inventory.stock()<0 || inventory.stock()+active!=total)
                    throw new IllegalStateException("MySQL stock conservation failed; repair authoritative data first");
                ledger.cancelOld(voucher,epoch);
                cache.bootstrap(inventory,epoch,ledger.holders(voucher));
                ledger.ready(voucher,epoch);
                return epoch;
            });
        } catch(RuntimeException error) {
            if(ownedEpoch[0]>0) pause(voucher,"Bootstrap/recovery incomplete; retry explicit recovery");
            throw error;
        }
    }
    public void pause(long voucher,String reason) {
        // Persist first: even if Redis is unavailable, consumers see the closed admission fence.
        ledger.pause(voucher,reason);
        try { cache.pause(voucher); } catch(RuntimeException ignored) { }
    }
    public void syncOrder(SeckillOrderRepository.Purchase purchase) {
        transaction.executeWithoutResult(status->{
            var activity=ledger.activity(purchase.voucherId());
            // Pre-migration/direct test orders use the old display cache only until initialization.
            if(activity==null || "NEW".equals(activity.state())) return;
            activity=ledger.lock(purchase.voucherId());
            if(!"READY".equals(activity.state())) throw new IllegalStateException("Reservation recovery pending");
            var holder=ledger.holder(purchase.orderId());
            boolean closed=ledger.orderStatus(purchase.orderId())==4;
            // A closed order absent from a freshly reconstructed generation is already included in DB stock.
            if(!cache.healthy(purchase.voucherId(),activity.epoch())) throw new IllegalStateException("Redis recovery required");
            if(closed && !cache.exists(purchase.voucherId(),activity.epoch(),holder.user(),holder.request())
                    && ledger.coveredClose(purchase.voucherId(),purchase.orderId())) return;
            long applied=cache.apply(purchase.voucherId(),activity.epoch(),holder.user(),holder.request(),closed,
                    Long.toString(holder.order()),holder.version());
            if(applied<0) throw new IllegalStateException("Reservation state missing or fenced; do not invent stock");
        });
    }
    public void release(ReservationLedger.Release release) {
        transaction.executeWithoutResult(status->{
            var activity=ledger.lock(release.voucher());
            if(activity.epoch()>release.epoch()) { ledger.complete(release.id());return; }
            if(activity.epoch()!=release.epoch() || !"READY".equals(activity.state()))
                throw new IllegalStateException("Reservation release awaits recovery");
            if(!cache.healthy(release.voucher(),release.epoch())) throw new IllegalStateException("Redis recovery required");
            long applied=cache.apply(release.voucher(),release.epoch(),release.user(),release.request(),true,"",0);
            if(applied<0) throw new IllegalStateException("Missing reservation; release requires reconciliation");
            ledger.complete(release.id());
        });
    }
}

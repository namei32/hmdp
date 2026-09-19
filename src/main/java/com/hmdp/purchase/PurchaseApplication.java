package com.hmdp.purchase;

import com.hmdp.dto.Result;
import com.hmdp.utils.UserHolder;
import org.springframework.stereotype.Service;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Service
public class PurchaseApplication {
    private final PurchaseKafkaHealth health;
    private final PurchaseRequestRepository requests;
    private final ReservationCoordinator coordinator;
    private final ReservationCache cache;
    private final ReservationWorker worker;
    private final PurchaseProcessor processor;
    private final PurchaseFailures failures;
    private final PurchaseProperties properties;
    private final Semaphore inFlight,queries=new Semaphore(4);
    public PurchaseApplication(PurchaseKafkaHealth health,PurchaseRequestRepository requests,
                               ReservationCoordinator coordinator,ReservationCache cache,ReservationWorker worker,
                               PurchaseProcessor processor,PurchaseFailures failures,PurchaseProperties properties) {
        this.health=health;this.requests=requests;this.coordinator=coordinator;this.cache=cache;this.worker=worker;
        this.processor=processor;this.failures=failures;this.properties=properties;
        inFlight=new Semaphore(Math.max(1,properties.getMaxInFlight()));
    }
    public Result place(Long voucherId,String key) {
        if(UserHolder.getUser()==null) return Result.fail("请先登录");
        if(voucherId==null || voucherId<=0) return Result.fail("优惠券不存在");
        final String id;
        try { id=canonical(key); } catch(RuntimeException error) { return Result.fail("请提供标准 UUID 格式的 Idempotency-Key"); }
        if(!inFlight.tryAcquire()) return Result.fail("请求繁忙，请保留请求标识稍后查询或重试");
        boolean reserved=false;
        try {
            long user=UserHolder.getUser().getId();
            var prior=requests.find(user,id);
            if(prior!=null) {
                if(prior.voucherId()!=voucherId) return Result.fail("该请求标识已用于另一张优惠券");
                if(prior.terminal()) return Result.ok(prior.result());
            }
            if(!health.ready()) return Result.fail("抢购服务暂忙，请保留原请求标识稍后查询或重试");
            long epoch=coordinator.prepare(voucherId);
            var admission=cache.reserve(voucherId,epoch,user,id);
            if("CORRUPT".equals(admission.status())) coordinator.pause(voucherId,"Redis inventory invariant failed");
            if(admission.message()==null) return Result.fail(switch(admission.status()) {
                case "SOLD_OUT" -> "库存不足；已提交过请求请查看购买结果";
                case "NOT_STARTED" -> "活动尚未开始";
                case "ENDED" -> "活动已结束";
                case "DUPLICATE" -> "您已占用该优惠券名额，请查看原请求或订单";
                default -> "活动库存正在核对，请稍后再试";
            });
            reserved=true;
            boolean acknowledged=worker.send(admission.message()).get(properties.getSendTimeoutMillis(),TimeUnit.MILLISECONDS);
            return Result.ok(acknowledged?PurchaseResult.accepted(id):PurchaseResult.unknown(id));
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();return Result.ok(PurchaseResult.unknown(id));
        } catch(Exception uncertain) {
            // Timeout does not authorize release. The scanner retries the same reservation identity.
            return reserved?Result.ok(PurchaseResult.unknown(id))
                    :Result.fail("服务暂不可用，请保留原请求标识稍后查询或重试");
        } finally { inFlight.release(); }
    }
    public Result result(String key) {
        if(UserHolder.getUser()==null) return Result.fail("请先登录");
        final String id;
        try { id=canonical(key); } catch(RuntimeException invalid) { return Result.fail("请求标识无效"); }
        if(!queries.tryAcquire()) return Result.fail("查询繁忙，请稍后重试");
        try {
            long user=UserHolder.getUser().getId();
            var request=requests.find(user,id);
            if(request!=null && request.terminal()) return Result.ok(request.result());
            if(failures.needsReview(user,id)) return Result.ok(new PurchaseResult(id,"REVIEW",null,null,"请求正在恢复处理，请稍后查询"));
            return Result.ok(PurchaseResult.unknown(id));
        } finally { queries.release(); }
    }
    public Result cancel(long voucher,String key) {
        if(UserHolder.getUser()==null) return Result.fail("请先登录");
        String id=canonical(key);long user=UserHolder.getUser().getId();
        var prior=requests.find(user,id);
        if(prior!=null) {
            if(prior.voucherId()!=voucher) return Result.fail("请求与优惠券不匹配");
            if(prior.terminal()) return Result.ok(prior.result());
        }
        long epoch=coordinator.prepare(voucher);
        var message=cache.message(voucher,epoch,user,id);
        if(message==null) return Result.ok(PurchaseResult.unknown(id));
        return Result.ok(processor.abort(message,"USER_CANCELLED",false));
    }
    private static String canonical(String key) {
        if(key==null) throw new IllegalArgumentException("Missing key");
        String id=UUID.fromString(key).toString();
        if(!id.equalsIgnoreCase(key)) throw new IllegalArgumentException("Invalid key");return id;
    }
}

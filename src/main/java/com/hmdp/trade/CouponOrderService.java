package com.hmdp.trade;

import com.hmdp.merchant.MerchantAccess;
import com.hmdp.seckill.SeckillOrderApplication;
import com.hmdp.seckill.SeckillOrderRepository.Purchase;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

import static com.hmdp.trade.CouponTradeRepository.*;

@Service
public class CouponOrderService {
    public record OrderView(String orderId,String voucherId,String shopId,String title,String rules,Long amount,
                            String status,String version,LocalDateTime expiresAt,LocalDateTime useBegin,
                            LocalDateTime useEnd,String redeemCode,String closedReason,boolean managed,
                            String paymentNo,String paymentStatus) {}
    public record PaymentNotification(String paymentNo,String tradeNo,long amount) {}

    private final CouponTradeRepository repository;
    private final MerchantAccess access;
    private final PaymentGateway gateway;
    private final CouponTradeProperties properties;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate transaction;

    public CouponOrderService(CouponTradeRepository repository,MerchantAccess access,PaymentGateway gateway,
                              PlatformTransactionManager manager,ApplicationEventPublisher events,CouponTradeProperties properties) {
        this.repository=repository; this.access=access; this.gateway=gateway; this.events=events; this.properties=properties;
        transaction=new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(3);
    }
    public OrderView detail(long id) {
        long user=access.userId();
        Detail detail=repository.detail(id);
        if (detail==null) throw TradeException.missing();
        return view(owned(detail.order(),user),detail.payment(),true);
    }
    public List<OrderView> list(Long beforeId,int limit) {
        long user=access.userId();
        Order cursor=beforeId==null?null:owned(repository.order(beforeId),user);
        return repository.orders(user,cursor,Math.max(1,Math.min(50,limit)))
                .stream().map(order->view(order,null,false)).toList();
    }
    public Payment startPayment(long id) {
        long user=access.userId();
        return transaction.execute(status -> {
            Order order=owned(repository.lockOrder(id),user);
            managed(order);
            Payment existing=repository.paymentForOrder(id);
            if (existing!=null && order.status()==PAID) return existing;
            if (order.status()!=UNPAID || !order.expiresAt().isAfter(repository.now()))
                throw TradeException.conflict("订单已关闭或已超过支付期限");
            return existing!=null?existing:repository.createPayment(order);
        });
    }
    public OrderView simulatePayment(String paymentNo) {
        if (!properties.isMockPaymentEnabled()) throw new TradeException(404,"模拟支付未启用");
        Payment payment=repository.payment(paymentNo);
        if (payment==null) throw TradeException.missing();
        Order order=owned(repository.order(payment.orderId()),access.userId());
        if (!"PENDING".equals(payment.state())) return view(order,payment,true);
        if (order.status()!=UNPAID || !order.expiresAt().isAfter(repository.now()))
            throw TradeException.conflict("订单已超过支付期限");
        // External capture commits independently. A crash here is recovered by the payment poller.
        PaymentGateway.Receipt receipt=gateway.capture(payment);
        applyReceipt(receipt);
        return detail(order.id());
    }
    public void notification(PaymentNotification notification) {
        if (notification==null || notification.paymentNo()==null) throw new TradeException(400,"回调参数无效");
        PaymentGateway.Receipt receipt=gateway.find(notification.paymentNo());
        if (receipt==null || !Objects.equals(receipt.tradeNo(),notification.tradeNo()) || receipt.amount()!=notification.amount())
            throw TradeException.conflict("回调与支付网关记录不符");
        applyReceipt(receipt);
    }
    public void reconcilePayment(String paymentNo) {
        PaymentGateway.Receipt receipt=gateway.find(paymentNo);
        if (receipt!=null) applyReceipt(receipt);
    }
    private void applyReceipt(PaymentGateway.Receipt receipt) {
        if (!"CAPTURED".equals(receipt.state()) && !"REFUNDED".equals(receipt.state()))
            throw TradeException.conflict("支付网关尚未确认扣款");
        Payment snapshot=repository.payment(receipt.paymentNo());
        if (snapshot==null) throw TradeException.missing();
        Order result=transaction.execute(status -> {
            // Lock order before payment on every path, including close and refund completion.
            Order order=repository.lockOrder(snapshot.orderId());
            managed(order);
            Payment payment=repository.lockPayment(receipt.paymentNo());
            if (payment==null || payment.orderId()!=order.id() || payment.amount()!=receipt.amount())
                throw TradeException.conflict("支付流水或金额不匹配");
            if (!"PENDING".equals(payment.state())) {
                if (!Objects.equals(payment.tradeNo(),receipt.tradeNo())) throw TradeException.conflict("支付流水冲突");
                return order;
            }
            LocalDateTime now=repository.now();
            if (order.status()==UNPAID && order.expiresAt().isAfter(now)) {
                if (!repository.transition(order.id(),UNPAID,PAID,null)) throw new IllegalStateException("payment transition failed");
                repository.paid(payment,receipt.tradeNo(),false);
                repository.enqueue(order.id(),"ORDER_PAID");
            } else {
                if (order.status()==UNPAID) closeLocked(order,"PAYMENT_EXPIRED");
                else if (order.status()!=CLOSED) throw TradeException.conflict("订单与支付状态冲突");
                repository.paid(payment,receipt.tradeNo(),true);
                repository.requestRefund(payment);
                repository.bump(order.id());
                repository.enqueue(order.id(),"REFUND_REQUESTED");
            }
            return repository.order(order.id());
        });
        observed(result);
    }
    public OrderView close(long id) {
        long user=access.userId();
        Order result=transaction.execute(status -> {
            Order order=owned(repository.lockOrder(id),user);
            managed(order);
            if (order.status()==CLOSED) return order;
            if (order.status()!=UNPAID) throw TradeException.conflict("已支付或已核销订单不能关闭");
            closeLocked(order,"USER_CLOSED");
            return repository.order(id);
        });
        observed(result);
        return view(result,repository.paymentForOrder(id),false);
    }
    public void closeExpired(long id) {
        Order result=transaction.execute(status -> {
            Order order=repository.lockOrder(id);
            if (order==null || !order.managed() || order.status()!=UNPAID || order.expiresAt().isAfter(repository.now())) return null;
            closeLocked(order,"PAYMENT_EXPIRED");
            return repository.order(id);
        });
        observed(result);
    }
    private void closeLocked(Order order,String reason) {
        repository.lockInventoryFence(order.voucherId());
        if (!repository.transition(order.id(),UNPAID,CLOSED,reason)) throw new IllegalStateException("close transition failed");
        repository.returnStock(order.voucherId());
        repository.enqueue(order.id(),"ORDER_CLOSED");
    }
    public OrderView redeem(long shopId,String code) {
        long operator=access.requireRedeem(shopId);
        if (code==null || code.length()>64) throw TradeException.missing();
        Order snapshot=repository.byCode(code);
        if (snapshot==null || !Objects.equals(snapshot.shopId(),shopId)) throw TradeException.missing();
        Order result=transaction.execute(status -> {
            Order order=repository.lockOrder(snapshot.id());
            managed(order);
            if (!Objects.equals(order.shopId(),shopId)) throw TradeException.forbidden();
            if (order.status()==USED) return order;
            if (order.status()!=PAID) throw TradeException.conflict("只有已支付订单可以核销");
            LocalDateTime now=repository.now();
            if (now.isBefore(order.useBegin()) || !now.isBefore(order.useEnd())) throw TradeException.conflict("优惠券不在可使用时间内");
            if (!repository.transition(order.id(),PAID,USED,null)) throw new IllegalStateException("redemption transition failed");
            repository.redeem(order,operator);
            repository.enqueue(order.id(),"ORDER_USED");
            return repository.order(order.id());
        });
        observed(result);
        return view(result,null,false);
    }
    public boolean completeRefund(Refund delivery) {
        Order result=transaction.execute(status -> {
            Order order=repository.lockOrder(delivery.orderId());
            managed(order);
            Payment payment=repository.lockPayment(delivery.paymentNo());
            Refund current=repository.lockRefund(delivery.refundNo());
            if (current==null || !"READY".equals(current.state()) || !Objects.equals(current.token(),delivery.token())) return null;
            if (order.status()!=CLOSED || payment==null || !"REFUND_PENDING".equals(payment.state())
                    || current.orderId()!=order.id() || !current.paymentNo().equals(payment.paymentNo())
                    || current.amount()!=payment.amount())
                throw new IllegalStateException("refund/order invariant violated");
            repository.finishRefund(current);
            repository.bump(order.id());
            repository.enqueue(order.id(),"PAYMENT_REFUNDED");
            return repository.order(order.id());
        });
        observed(result);
        return result!=null;
    }
    private static Order owned(Order order,long user) {
        if (order==null || order.userId()!=user) throw TradeException.missing();
        return order;
    }
    private static void managed(Order order) {
        if (order==null) throw TradeException.missing();
        if (!order.managed()) throw TradeException.conflict("历史订单需核对后迁移，不能自动修改");
    }
    private void observed(Order order) {
        if (order==null) return;
        try { events.publishEvent(new SeckillOrderApplication.OrderObserved(new Purchase(order.id(),order.userId(),order.voucherId()))); }
        catch (RuntimeException ignored) { }
    }
    private static OrderView view(Order order,Payment payment,boolean includeCode) {
        String state=switch(order.status()) { case UNPAID->"UNPAID";case PAID->"PAID";case USED->"USED";case CLOSED->"CLOSED";default->"LEGACY"; };
        return new OrderView(Long.toString(order.id()),Long.toString(order.voucherId()),order.shopId()==null?null:order.shopId().toString(),
                order.title(),order.rules(),order.amount(),state,Long.toString(order.version()),order.expiresAt(),order.useBegin(),order.useEnd(),
                includeCode&&order.status()==PAID?order.redeemCode():null,order.closedReason(),order.managed(),
                payment==null?null:payment.paymentNo(),payment==null?null:payment.state());
    }
}

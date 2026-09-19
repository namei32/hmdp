package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.seckill.SeckillOrderApplication;
import com.hmdp.service.IVoucherOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper,VoucherOrder>
        implements IVoucherOrderService {
    private final SeckillOrderApplication orders;
    private final com.hmdp.purchase.PurchaseApplication purchases;
    @Override public Result addOrder(Long voucherId) { return purchases.place(voucherId,null); }
    @Override public Result addOrder(Long voucherId,String requestId) { return purchases.place(voucherId,requestId); }
    @Override public Result queryOrderStatus(Long orderId) { return orders.status(orderId); }
    @Override public Result queryOrderResult(Long voucherId) { return orders.resultByVoucher(voucherId); }
    @Override public Result cancelOrder(Long orderId) { return orders.cancel(orderId); }
    @Override public Result createVoucherOrder(Long voucherId) { return addOrder(voucherId); }
    @Override public VoucherOrder findByUserIdAndVoucherId(Long userId,Long voucherId) {
        return lambdaQuery().eq(VoucherOrder::getUserId,userId).eq(VoucherOrder::getVoucherId,voucherId)
                .last("LIMIT 1").one();
    }
}

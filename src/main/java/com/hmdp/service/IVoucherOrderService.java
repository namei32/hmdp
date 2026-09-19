package com.hmdp.service;

import com.hmdp.dto.Result;
import com.hmdp.entity.VoucherOrder;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IVoucherOrderService extends IService<VoucherOrder> {
    Result addOrder(Long voucherId);
    Result addOrder(Long voucherId, String requestId);
    Result createVoucherOrder(Long voucherId);
    Result queryOrderStatus(Long orderId);
    Result queryOrderResult(Long voucherId);
    Result cancelOrder(Long orderId);
    VoucherOrder findByUserIdAndVoucherId(Long userId, Long voucherId);
}

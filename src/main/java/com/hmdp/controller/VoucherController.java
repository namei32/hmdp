package com.hmdp.controller;

import com.hmdp.dto.Result;
import com.hmdp.entity.Voucher;
import com.hmdp.ratelimit.annotation.NoRepeatSubmit;
import com.hmdp.service.IShopService;
import com.hmdp.service.IVoucherService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@RestController
@RequestMapping("/voucher")
public class VoucherController {

    private final IVoucherService voucherService;
    private final IShopService shopService;

    public VoucherController(IVoucherService voucherService, IShopService shopService) {
        this.voucherService = voucherService;
        this.shopService = shopService;
    }

    /**
     * 新增普通券
     * @param voucher 优惠券信息
     * @return 优惠券id
     */
    @PostMapping
    @NoRepeatSubmit(key = "'voucher:create:' + #voucher.shopId + ':' + #voucher.title", message = "请勿重复提交优惠券")
    public Result addVoucher(@RequestBody Voucher voucher) {
        voucher.setType(0);
        Long shopId = voucher.getShopId();
        if (shopId == null) {
            return Result.fail("店铺id不能为空");
        }
        if (shopService.getById(shopId) == null) {
            return Result.fail("店铺不存在");
        }
        boolean success = voucherService.save(voucher);
        if (!success) {
            return Result.fail("新增优惠券失败");
        }
        return Result.ok(voucher.getId());
    }

    /**
     * 新增秒杀券
     * @param voucher 优惠券信息，包含秒杀信息
     * @return 优惠券id
     */
    @PostMapping("seckill")
    @NoRepeatSubmit(key = "'voucher:seckill:create:' + #voucher.shopId + ':' + #voucher.title", message = "请勿重复提交秒杀券")
    public Result addSeckillVoucher(@RequestBody Voucher voucher) {
        Long shopId = voucher.getShopId();
        if (shopId == null) {
            return Result.fail("店铺id不能为空");
        }
        if (shopService.getById(shopId) == null) {
            return Result.fail("店铺不存在");
        }
        boolean success = voucherService.addSeckillVoucher(voucher);
        if (!success) {
            return Result.fail("新增秒杀优惠券失败");
        }
        return Result.ok(voucher.getId());
    }

    /**
     * 查询店铺的优惠券列表
     * @param shopId 店铺id
     * @return 优惠券列表
     */
    @GetMapping("/list/{shopId}")
    public Result queryVoucherOfShop(@PathVariable("shopId") Long shopId) {
        return voucherService.queryVoucherOfShop(shopId);
    }
}

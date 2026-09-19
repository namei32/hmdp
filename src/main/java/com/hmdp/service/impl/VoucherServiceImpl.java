package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.github.benmanes.caffeine.cache.Cache;
import com.hmdp.cache.CacheInvalidationPublisher;
import com.hmdp.cache.CatalogCacheTasks;
import com.hmdp.merchant.MerchantAccess;
import com.hmdp.trade.TradeException;
import com.hmdp.dto.Result;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.Voucher;
import com.hmdp.mapper.VoucherMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherService;
import com.hmdp.service.validation.SeckillVoucherCreateValidationChain;
import com.hmdp.utils.CacheClient;
import com.hmdp.utils.RedisConstants;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Voucher service implementation.
 */
@Service
public class VoucherServiceImpl extends ServiceImpl<VoucherMapper, Voucher> implements IVoucherService {
    private final ISeckillVoucherService seckillVoucherService;
    private final StringRedisTemplate stringRedisTemplate;
    private final CacheClient cacheClient;
    private final Cache<Long, List<Voucher>> voucherListLocalCache;
    private final SeckillVoucherCreateValidationChain seckillVoucherCreateValidationChain;
    private final CacheInvalidationPublisher cacheInvalidationPublisher;
    private final MerchantAccess merchantAccess;
    private final CatalogCacheTasks cacheTasks;

    public VoucherServiceImpl(
            ISeckillVoucherService seckillVoucherService,
            StringRedisTemplate stringRedisTemplate,
            CacheClient cacheClient,
            @Qualifier("voucherListLocalCache") Cache<Long, List<Voucher>> voucherListLocalCache,
            SeckillVoucherCreateValidationChain seckillVoucherCreateValidationChain,
            CacheInvalidationPublisher cacheInvalidationPublisher, MerchantAccess merchantAccess, CatalogCacheTasks cacheTasks) {
        this.seckillVoucherService = seckillVoucherService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.cacheClient = cacheClient;
        this.voucherListLocalCache = voucherListLocalCache;
        this.seckillVoucherCreateValidationChain = seckillVoucherCreateValidationChain;
        this.cacheInvalidationPublisher = cacheInvalidationPublisher;
        this.merchantAccess = merchantAccess;
        this.cacheTasks = cacheTasks;
    }

    @Override
    @Transactional
    public boolean save(Voucher voucher) {
        merchantAccess.requireManage(voucher.getShopId());
        if (voucher.getTitle()==null || voucher.getTitle().isBlank() || voucher.getTitle().length()>255
                || voucher.getPayValue()==null || voucher.getPayValue()<=0 || voucher.getPayValue()>100_000_000L
                || voucher.getActualValue()==null || voucher.getActualValue()<voucher.getPayValue())
            throw new TradeException(400,"优惠券标题或金额无效");
        voucher.setId(null); voucher.setCreateTime(null); voucher.setUpdateTime(null); voucher.setStatus(1);
        boolean saved = super.save(voucher);
        if (saved) {
            handleVoucherListCacheEvict(voucher.getShopId());
        }
        return saved;
    }

    @Override
    public Result queryVoucherOfShop(Long shopId) {
        if (shopId == null || shopId <= 0) {
            return Result.fail("shopId is invalid");
        }

        long cacheEpoch=cacheInvalidationPublisher.epoch();
        List<Voucher> local = voucherListLocalCache.getIfPresent(shopId);
        if (local != null) {
            return Result.ok(local);
        }

        long ttlMinutes = RedisConstants.CACHE_VOUCHER_LIST_TTL
                + ThreadLocalRandom.current().nextLong(0, RedisConstants.CACHE_VOUCHER_LIST_TTL_JITTER + 1);
        List<Voucher> vouchers = cacheClient.queryWithPassThroughList(
                RedisConstants.CACHE_VOUCHER_LIST_KEY,
                shopId,
                Voucher.class,
                baseMapper::queryVoucherOfShop,
                ttlMinutes,
                TimeUnit.MINUTES
        );

        if (vouchers == null) {
            vouchers = Collections.emptyList();
        }
        List<Voucher> result=vouchers;
        cacheInvalidationPublisher.putIfUnchanged(cacheEpoch,()->voucherListLocalCache.put(shopId,result));


        return Result.ok(vouchers);
    }

    @Override
    @Transactional
    public boolean addSeckillVoucher(Voucher voucher) {
        seckillVoucherCreateValidationChain.validate(voucher);
        merchantAccess.requireManage(voucher.getShopId());
        voucher.setType(1);
        LocalDateTime useBegin= voucher.getUseBeginTime()==null?voucher.getBeginTime():voucher.getUseBeginTime();
        LocalDateTime useEnd= voucher.getUseEndTime()==null?voucher.getEndTime().plusDays(7):voucher.getUseEndTime();
        if (!useEnd.isAfter(useBegin) || useEnd.isBefore(voucher.getEndTime()))
            throw new TradeException(400,"优惠券使用期限无效");

        Integer stock = voucher.getStock();
        LocalDateTime beginTime = voucher.getBeginTime();
        LocalDateTime endTime = voucher.getEndTime();
        boolean voucherSaved = save(voucher);
        if (!voucherSaved) {
            throw new RuntimeException("voucher save failed");
        }

        SeckillVoucher seckillVoucher = new SeckillVoucher();
        seckillVoucher.setVoucherId(voucher.getId());
        seckillVoucher.setStock(stock);
        seckillVoucher.setTotalStock(stock);
        seckillVoucher.setUseBeginTime(useBegin);
        seckillVoucher.setUseEndTime(useEnd);
        seckillVoucher.setBeginTime(beginTime);
        seckillVoucher.setEndTime(endTime);
        boolean seckillSaved = seckillVoucherService.save(seckillVoucher);
        if (!seckillSaved) {
            throw new RuntimeException("seckill voucher save failed");
        }

        // The confirmed-order admission cache loads metadata lazily from the committed row.

        return true;
    }

    private void handleVoucherListCacheEvict(Long shopId) {
        if (shopId == null) {
            return;
        }
        cacheTasks.request("voucher_list",shopId);

        Runnable evict = () -> {
            cacheInvalidationPublisher.invalidateLocal(() -> voucherListLocalCache.invalidate(shopId));
            try { cacheInvalidationPublisher.publishVoucherListInvalidation(shopId, "voucher_list_changed"); }
            catch (RuntimeException ignored) { /* A durable task remains pending. */ }
        };

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict.run();
                }
            });
        } else {
            evict.run();
        }
    }
}

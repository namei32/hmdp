package com.hmdp.sharding;

import org.apache.shardingsphere.sharding.api.sharding.standard.PreciseShardingValue;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

class CouponTemplateShardingAlgorithmTest {

    @Test
    void doSharding_shouldReturnStableTargetForSameMerchant() {
        CouponTemplateShardingAlgorithm algorithm = new CouponTemplateShardingAlgorithm();
        List<String> targets = List.of("tb_coupon_template_0", "tb_coupon_template_1",
                "tb_coupon_template_2", "tb_coupon_template_3");

        String first = algorithm.doSharding(targets, preciseValue(10001L));
        String second = algorithm.doSharding(targets, preciseValue(10001L));

        assertThat(first).isEqualTo(second);
        assertThat(targets).contains(first);
    }

    @Test
    void doSharding_shouldSpreadContinuousMerchantIdsAcrossTargets() {
        CouponTemplateShardingAlgorithm algorithm = new CouponTemplateShardingAlgorithm();
        List<String> targets = List.of("tb_coupon_template_0", "tb_coupon_template_1",
                "tb_coupon_template_2", "tb_coupon_template_3");

        Map<String, Long> distribution = LongStream.rangeClosed(1, 400)
                .mapToObj(id -> algorithm.doSharding(targets, preciseValue(id)))
                .collect(Collectors.groupingBy(target -> target, Collectors.counting()));

        assertThat(distribution).hasSize(4);
        assertThat(distribution.values()).allSatisfy(count -> assertThat(count).isBetween(70L, 130L));
    }

    private static PreciseShardingValue<Long> preciseValue(Long merchantId) {
        return new PreciseShardingValue<>("tb_coupon_template", "merchant_id", null, merchantId);
    }
}

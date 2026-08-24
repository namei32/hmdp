package com.hmdp.sharding;

import org.apache.shardingsphere.sharding.api.sharding.standard.PreciseShardingValue;
import org.apache.shardingsphere.sharding.api.sharding.standard.RangeShardingValue;
import org.apache.shardingsphere.sharding.api.sharding.standard.StandardShardingAlgorithm;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Properties;

/**
 * Routes coupon templates by merchant id rather than by the template primary key.
 *
 * <p>Sorting the physical targets makes routing independent of configuration order. A SplitMix64 finalizer
 * spreads sequential merchant ids evenly while retaining stable routing for every merchant. The optional
 * {@code hash-shift} property lets database and table rules use different bit windows, preventing correlated
 * modulo rules from leaving physical shards idle.</p>
 */
public class CouponTemplateShardingAlgorithm implements StandardShardingAlgorithm<Long> {

    private int hashShift;

    @Override
    public String doSharding(Collection<String> availableTargetNames, PreciseShardingValue<Long> shardingValue) {
        List<String> targets = sortedTargets(availableTargetNames);
        Long merchantId = Objects.requireNonNull(shardingValue.getValue(), "merchant_id must not be null");
        int index = Math.floorMod(mix64(merchantId) >>> hashShift, targets.size());
        return targets.get(index);
    }

    @Override
    public Collection<String> doSharding(Collection<String> availableTargetNames, RangeShardingValue<Long> shardingValue) {
        // A merchant-id range can span all physical tables; returning all targets preserves query correctness.
        return sortedTargets(availableTargetNames);
    }

    @Override
    public void init(Properties props) {
        hashShift = parseHashShift(props == null ? "0" : props.getProperty("hash-shift", "0"));
    }

    @Override
    public String getType() {
        return "COUPON_TEMPLATE_HASH";
    }

    private List<String> sortedTargets(Collection<String> availableTargetNames) {
        if (availableTargetNames == null || availableTargetNames.isEmpty()) {
            throw new IllegalArgumentException("no coupon-template shard targets configured");
        }
        List<String> targets = new ArrayList<>(availableTargetNames);
        targets.sort(Comparator.naturalOrder());
        return targets;
    }

    private int parseHashShift(String value) {
        try {
            int result = Integer.parseInt(value);
            if (result < 0 || result > 62) {
                throw new IllegalArgumentException("hash-shift must be between 0 and 62");
            }
            return result;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("hash-shift must be an integer", e);
        }
    }

    private long mix64(long value) {
        long mixed = value + 0x9E3779B97F4A7C15L;
        mixed = (mixed ^ (mixed >>> 30)) * 0xBF58476D1CE4E5B9L;
        mixed = (mixed ^ (mixed >>> 27)) * 0x94D049BB133111EBL;
        return mixed ^ (mixed >>> 31);
    }
}

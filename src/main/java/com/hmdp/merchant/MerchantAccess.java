package com.hmdp.merchant;

import com.hmdp.trade.TradeException;
import com.hmdp.utils.UserHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class MerchantAccess {
    private final JdbcTemplate jdbc;

    public long userId() {
        if (UserHolder.getUser() == null) throw new TradeException(401, "请先登录");
        return UserHolder.getUser().getId();
    }

    public long requireMerchant() {
        long userId = userId();
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM merchant_account WHERE user_id=? AND enabled=TRUE)",
                Boolean.class, userId))) throw TradeException.forbidden();
        return userId;
    }

    public void requireManage(Long shopId) { requireMember(shopId, true); }
    public long requireRedeem(Long shopId) { return requireMember(shopId, false); }

    private long requireMember(Long shopId, boolean ownerOnly) {
        long userId = requireMerchant();
        if (shopId == null || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM merchant_shop_member
                WHERE shop_id=? AND user_id=? AND role IN ('OWNER','STAFF') AND (?=FALSE OR role='OWNER'))
                """, Boolean.class, shopId, userId, ownerOnly))) throw TradeException.forbidden();
        return userId;
    }

    public void registerOwner(long shopId, long userId) {
        jdbc.update("INSERT INTO merchant_shop_member(shop_id,user_id,role) VALUES (?,?,'OWNER')", shopId, userId);
    }

    public List<Map<String,Object>> shops() {
        long userId = requireMerchant();
        return jdbc.queryForList("""
                SELECT CAST(s.id AS CHAR) AS id,s.name,m.role FROM tb_shop s
                JOIN merchant_shop_member m ON m.shop_id=s.id WHERE m.user_id=? ORDER BY s.id LIMIT 100
                """, userId);
    }
}

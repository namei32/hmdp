package com.hmdp.trade;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

@Component
@RequiredArgsConstructor
public class PaymentCallbackVerifier {
    private final CouponTradeProperties properties;
    public String sign(String body,long timestamp) {
        if (!properties.isMockPaymentEnabled() || properties.getMockCallbackSecret().length()<32)
            throw new TradeException(503,"模拟支付回调密钥未配置");
        try {
            Mac mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(properties.getMockCallbackSecret().getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((timestamp+"\n"+body).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException impossible) { throw new IllegalStateException(impossible); }
    }
    public void verify(String body,String timestamp,String signature) {
        if (!properties.isMockPaymentEnabled()) throw new TradeException(404,"模拟支付未启用");
        try {
            long seconds=Long.parseLong(timestamp);
            long now=Instant.now().getEpochSecond();
            if (seconds<now-300 || seconds>now+300) throw new IllegalArgumentException();
            byte[] expected=HexFormat.of().parseHex(sign(body,seconds));
            if (!MessageDigest.isEqual(expected,HexFormat.of().parseHex(signature))) throw new IllegalArgumentException();
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new TradeException(401,"支付回调验证失败");
        }
    }
}

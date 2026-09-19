package com.hmdp.trade;

import lombok.Getter;

@Getter
public class TradeException extends RuntimeException {
    private final int httpStatus;
    public TradeException(int httpStatus, String message) { super(message); this.httpStatus = httpStatus; }
    public static TradeException conflict(String message) { return new TradeException(409, message); }
    public static TradeException forbidden() { return new TradeException(403, "无权操作该资源"); }
    public static TradeException missing() { return new TradeException(404, "记录不存在"); }
}

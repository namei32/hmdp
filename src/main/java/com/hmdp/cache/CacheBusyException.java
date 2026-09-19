package com.hmdp.cache;
public class CacheBusyException extends RuntimeException {
    public CacheBusyException() { super("数据正在加载，请稍后重试"); }
}

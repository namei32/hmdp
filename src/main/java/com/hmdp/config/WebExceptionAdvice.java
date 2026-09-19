package com.hmdp.config;

import com.hmdp.dto.Result;
import com.hmdp.trade.TradeException;
import com.hmdp.cache.CacheBusyException;
import org.springframework.http.ResponseEntity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class WebExceptionAdvice {

    @ExceptionHandler(CacheBusyException.class)
    public ResponseEntity<Result> handleCacheBusy(CacheBusyException e) {
        return ResponseEntity.status(503).body(Result.fail(e.getMessage()));
    }
    @ExceptionHandler(TradeException.class)
    public ResponseEntity<Result> handleTradeException(TradeException e) {
        return ResponseEntity.status(e.getHttpStatus()).body(Result.fail(e.getMessage()));
    }

    @ExceptionHandler(RuntimeException.class)
    public Result handleRuntimeException(RuntimeException e) {
        log.error(e.toString(), e);
        return Result.fail("服务器异常");
    }
}

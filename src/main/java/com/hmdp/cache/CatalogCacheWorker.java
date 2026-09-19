package com.hmdp.cache;

import com.hmdp.config.SchedulerProperties;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
@RequiredArgsConstructor
public class CatalogCacheWorker {
    private final CatalogCacheTasks tasks;
    private final CacheInvalidationPublisher publisher;
    private final SchedulerProperties scheduler;
    private final AtomicBoolean running=new AtomicBoolean();
    @Scheduled(fixedDelay=1000,scheduler="seckillWorkerScheduler")
    public void scheduled() { if(scheduler.isLocalEnabled()) sync(); }
    @XxlJob("catalogCacheSyncJob")
    public void sync() {
        if(!running.compareAndSet(false,true)) return;
        try {
            for(var candidate:tasks.due()) {
                var task=tasks.claim(candidate);
                if(task==null) continue;
                try {
                    if("shop".equals(task.name())) publisher.publishShopInvalidation(task.id(),"durable_catalog_change");
                    else if("voucher_list".equals(task.name())) publisher.publishVoucherListInvalidation(task.id(),"durable_catalog_change");
                    else throw new IllegalStateException("unknown catalog cache");
                    tasks.complete(task);
                } catch(RuntimeException error) {
                    tasks.retry(task);
                    log.warn("catalog invalidation deferred: cache={}, id={}",task.name(),task.id(),error);
                }
            }
        } finally { running.set(false); }
    }
}

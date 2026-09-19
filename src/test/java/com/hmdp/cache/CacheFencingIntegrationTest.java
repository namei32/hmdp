package com.hmdp.cache;

import com.hmdp.entity.Shop;
import com.hmdp.monitoring.HmdpMetrics;
import com.hmdp.utils.CacheClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

@EnabledIfSystemProperty(named="seckill.it",matches="true")
class CacheFencingIntegrationTest {
    private LettuceConnectionFactory connection;
    private StringRedisTemplate redis;
    private CacheClient cache;
    private String prefix;
    @BeforeEach void setup() {
        connection=new LettuceConnectionFactory("127.0.0.1",16388);connection.afterPropertiesSet();
        redis=new StringRedisTemplate(connection);redis.afterPropertiesSet();
        cache=new CacheClient(redis,new HmdpMetrics(new SimpleMeterRegistry()));
        prefix="cache:shop:test:"+UUID.randomUUID()+":";
        // Prepare the connection, scripts and JSON codecs separately from the cold target key.
        cache.queryWithMutex(prefix,-1L,Shop.class,id->new Shop().setId(id).setName("warmup"),1L,TimeUnit.MINUTES);
        cache.queryWithMutex(prefix,-1L,Shop.class,id->{throw new AssertionError("warmup cache miss");},1L,TimeUnit.MINUTES);
    }
    @AfterEach void close() { connection.destroy(); }
    @Test void oldLeaseOwnerCannotFillOrDeleteNewOwnersLock() {
        String key=prefix+1;
        assertThatThrownBy(()->cache.queryWithMutex(prefix,1L,Shop.class,id->{
            redis.opsForValue().set(CacheClient.lockKey(key),"new-owner",Duration.ofSeconds(30));
            return new Shop().setId(id).setName("old");
        },1L,TimeUnit.MINUTES)).isInstanceOf(CacheBusyException.class);
        assertThat(redis.opsForValue().get(CacheClient.lockKey(key))).isEqualTo("new-owner");
        assertThat(redis.opsForValue().get(key)).isNull();
    }
    @Test void invalidationDuringReadFencesStaleRefill() {
        String key=prefix+2;
        assertThatThrownBy(()->cache.queryWithMutex(prefix,2L,Shop.class,id->{
            redis.opsForValue().increment(CacheClient.generationKey(key));
            return new Shop().setId(id).setName("old");
        },1L,TimeUnit.MINUTES)).isInstanceOf(CacheBusyException.class);
        Shop fresh=cache.queryWithMutex(prefix,2L,Shop.class,id->new Shop().setId(id).setName("new"),1L,TimeUnit.MINUTES);
        assertThat(fresh.getName()).isEqualTo("new");
    }
    @Test void concurrentColdReadsCoalesceAndReturnRealData() throws Exception {
        var start=new CountDownLatch(1);var count=new AtomicInteger();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=new ArrayList<Future<Shop>>();
            for(int i=0;i<40;i++) futures.add(executor.submit(()->{
                start.await();
                return cache.queryWithMutex(prefix,3L,Shop.class,id->{
                    count.incrementAndGet();
                    try { Thread.sleep(30); } catch(InterruptedException e) { throw new RuntimeException(e); }
                    return new Shop().setId(id).setName("current");
                },1L,TimeUnit.MINUTES);
            }));
            start.countDown();
            for(var result:futures) assertThat(result.get(5,TimeUnit.SECONDS).getName()).isEqualTo("current");
        }
        assertThat(count.get()).isEqualTo(1);
    }
    @Test void localInvalidationPreventsAnOldReadFromRefillingL1() {
        var publisher=new CacheInvalidationPublisher(redis);
        long stamp=publisher.epoch();
        var puts=new AtomicInteger();
        publisher.invalidateLocal(()->{});
        publisher.putIfUnchanged(stamp,puts::incrementAndGet);
        assertThat(puts.get()).isZero();
        publisher.putIfUnchanged(publisher.epoch(),puts::incrementAndGet);
        assertThat(puts.get()).isEqualTo(1);
    }
}

package com.hmdp.purchase;

import com.hmdp.config.SchedulerProperties;
import com.hmdp.merchant.MerchantAccess;
import com.hmdp.seckill.*;
import com.hmdp.trade.CouponTradeProperties;
import com.zaxxer.hikari.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfSystemProperty(named="seckill.it",matches="true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReservationChainIntegrationTest {
    HikariDataSource source;JdbcTemplate jdbc;DataSourceTransactionManager manager;
    LettuceConnectionFactory connection;StringRedisTemplate redis;
    ReservationLedger ledger;ReservationCache cache;ReservationCoordinator coordinator;
    PurchaseRequestRepository requests;SeckillOrderRepository orders;PurchaseProcessor processor;
    PurchaseProperties properties;PurchasePublisher publisher;ReservationWorker worker;
    long voucher,epoch;static final AtomicLong IDS=new AtomicLong(1200000);
    @BeforeAll void infrastructure() {
        var config=new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://127.0.0.1:13388/hmdp_reservation_it?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai");
        config.setUsername("root");config.setMaximumPoolSize(16);config.setConnectionInitSql("SET SESSION sql_mode='NO_ENGINE_SUBSTITUTION'");
        source=new HikariDataSource(config);jdbc=new JdbcTemplate(source);manager=new DataSourceTransactionManager(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/hmdp.sql")).execute(source);
        connection=new LettuceConnectionFactory("127.0.0.1",16388);connection.afterPropertiesSet();redis=new StringRedisTemplate(connection);redis.afterPropertiesSet();
    }
    @BeforeEach void setup() {
        voucher=IDS.incrementAndGet();
        jdbc.update("INSERT INTO tb_voucher(id,shop_id,title,pay_value,actual_value,type,status) VALUES (?,1,'reservation test',500,1000,1,1)",voucher);
        jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock,total_stock,begin_time,end_time) VALUES (?,10,10,TIMESTAMPADD(HOUR,-1,NOW(3)),TIMESTAMPADD(HOUR,1,NOW(3)))",voucher);
        properties=new PurchaseProperties();ledger=new ReservationLedger(jdbc);cache=new ReservationCache(redis,properties);
        requests=new PurchaseRequestRepository(jdbc);orders=new SeckillOrderRepository(jdbc,new CouponTradeProperties());
        coordinator=new ReservationCoordinator(ledger,cache,orders,jdbc,mock(MerchantAccess.class),manager);
        processor=new PurchaseProcessor(requests,orders,properties,new SeckillOrderProperties(),manager,e->{},ledger);
        publisher=mock(PurchasePublisher.class);
        when(publisher.send(any())).thenReturn(CompletableFuture.completedFuture(null));
        worker=new ReservationWorker(ledger,cache,coordinator,publisher,processor,new SchedulerProperties(),properties,new SimpleMeterRegistry());
        epoch=coordinator.prepare(voucher);
    }
    @AfterAll void close() { if(connection!=null)connection.destroy();if(source!=null)source.close(); }
    PurchaseMessage reserve(long user) { return cache.reserve(voucher,epoch,user,UUID.randomUUID().toString()).message(); }
    int stock() { return Integer.parseInt(redis.opsForValue().get(ReservationCache.generation(voucher,epoch)+"stock")); }
    int dbStock() { return orders.inventory(voucher).stock(); }
    long orderCount() { return jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?",Long.class,voucher); }
    void releases() { for(var release:ledger.releases(1000)) if(release.voucher()==voucher)coordinator.release(release); }
    SeckillOrderRepository.Purchase purchase(PurchaseMessage m,PurchaseResult r) {
        return new SeckillOrderRepository.Purchase(Long.parseLong(r.orderId()),m.userId(),voucher);
    }
    void closeOrder(long id) {
        new TransactionTemplate(manager).executeWithoutResult(tx->{
            ledger.lock(voucher);
            jdbc.update("UPDATE tb_voucher_order SET status=4,order_version=order_version+1,closed_at=NOW(3) WHERE id=? AND status=1",id);
            jdbc.update("UPDATE tb_seckill_voucher SET stock=stock+1,stock_version=stock_version+1 WHERE voucher_id=?",voucher);
            jdbc.update("INSERT INTO seckill_order_outbox(order_id,user_id,voucher_id,event_type,event_version,order_status) SELECT id,user_id,voucher_id,'ORDER_CLOSED',order_version,status FROM tb_voucher_order WHERE id=?",id);
        });
    }
    @Test void eightyConcurrentBuyersReceiveExactlyTenPermitsAndTenCommittedOrders() throws Exception {
        var start=new CountDownLatch(1);var accepted=new ArrayList<PurchaseMessage>();
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=new ArrayList<Future<ReservationCache.Admission>>();
            for(int i=0;i<80;i++) { long user=IDS.incrementAndGet();futures.add(pool.submit(()->{start.await();return cache.reserve(voucher,epoch,user,UUID.randomUUID().toString());})); }
            start.countDown();
            for(var f:futures) { var result=f.get(10,TimeUnit.SECONDS);if(result.message()!=null)accepted.add(result.message());else assertThat(result.status()).isEqualTo("SOLD_OUT"); }
        }
        assertThat(accepted).hasSize(10);assertThat(stock()).isZero();assertThat(dbStock()).isEqualTo(10);
        for(var m:accepted)assertThat(processor.process(m).status()).isEqualTo("SUCCEEDED");
        assertThat(dbStock()).isZero();assertThat(orderCount()).isEqualTo(10);
        for(var m:accepted)coordinator.syncOrder(purchase(m,processor.process(m)));
        assertThat(stock()).isZero();
    }
    @Test void sameRequestReservesOnceAndDifferentRequestCannotStealQualification() {
        var m=reserve(100);
        for(int i=0;i<30;i++)assertThat(cache.reserve(voucher,epoch,100,m.requestId()).message()).isEqualTo(m);
        assertThat(cache.reserve(voucher,epoch,100,UUID.randomUUID().toString()).status()).isEqualTo("DUPLICATE");
        assertThat(stock()).isEqualTo(9);
        assertThat(redis.opsForZSet().zCard(ReservationCache.generation(voucher,epoch)+"send")).isEqualTo(1);
    }
    @Test void transactionRollbackRetainsRedisHoldAndWholeTransactionCanRetry() {
        var m=reserve(100);var broken=spy(orders);
        doAnswer(c->{c.callRealMethod();throw new IllegalStateException("after outbox insert");}).when(broken).enqueue(any());
        var failing=new PurchaseProcessor(requests,broken,properties,new SeckillOrderProperties(),manager,e->{},ledger);
        assertThatThrownBy(()->failing.process(m)).hasMessage("after outbox insert");
        assertThat(stock()).isEqualTo(9);assertThat(dbStock()).isEqualTo(10);assertThat(orderCount()).isZero();
        assertThat(requests.find(100,m.requestId())).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM seckill_order_outbox WHERE voucher_id=?",Long.class,voucher)).isZero();
        assertThat(processor.process(m).status()).isEqualTo("SUCCEEDED");assertThat(dbStock()).isEqualTo(9);
    }
    @Test void durableCancellationReleasesOnceAndLateKafkaDeliveryCannotCreateOrder() {
        var m=reserve(100);
        assertThat(processor.abort(m,"USER_CANCELLED",false).status()).isEqualTo("REJECTED");
        var release=ledger.releases(1000).stream().filter(x->x.voucher()==voucher).findFirst().orElseThrow();
        coordinator.release(release);coordinator.release(release);
        assertThat(stock()).isEqualTo(10);assertThat(processor.process(m).reason()).isEqualTo("USER_CANCELLED");
        assertThat(orderCount()).isZero();assertThat(dbStock()).isEqualTo(10);
    }
    @Test void committingOrderWinsOverRequestAbortWithoutReleasingItsInventory() {
        var m=reserve(100);var result=processor.process(m);
        assertThat(processor.abort(m,"USER_CANCELLED",false)).isEqualTo(result);
        releases();assertThat(stock()).isEqualTo(9);assertThat(dbStock()).isEqualTo(9);
        assertThat(processor.process(m)).isEqualTo(result);assertThat(orderCount()).isEqualTo(1);
    }
    @Test void closeThenRebuyAndOldCallbacksCannotReleaseNewReservation() {
        var m=reserve(100);var result=processor.process(m);var p=purchase(m,result);
        coordinator.syncOrder(p);closeOrder(p.orderId());coordinator.syncOrder(p);
        assertThat(stock()).isEqualTo(10);var next=reserve(100);assertThat(next).isNotNull();
        coordinator.syncOrder(p);assertThat(stock()).isEqualTo(9);
        assertThat(redis.opsForHash().get(ReservationCache.generation(voucher,epoch)+"users","100")).isEqualTo(next.requestId());
        assertThat(processor.process(next).status()).isEqualTo("SUCCEEDED");assertThat(orderCount()).isEqualTo(2);
        assertThat(processor.process(m)).isEqualTo(result);
    }
    @Test void redisLossStopsAdmissionAndRecoveryFencesUnbuiltOldMessages() {
        var committed=reserve(100);var result=processor.process(committed);
        var pending=reserve(101);
        redis.delete(ReservationCache.metadata(voucher));
        assertThatThrownBy(()->coordinator.prepare(voucher)).hasMessageContaining("恢复");
        assertThat(ledger.activity(voucher).state()).isEqualTo("PAUSED");
        long oldEpoch=epoch;epoch=coordinator.recover(1,voucher);
        assertThat(epoch).isGreaterThan(oldEpoch);assertThat(stock()).isEqualTo(9);
        assertThat(processor.process(committed)).isEqualTo(result);
        assertThat(processor.process(pending).reason()).isEqualTo("EPOCH_REPLACED");releases();assertThat(stock()).isEqualTo(9);
        assertThat(cache.reserve(voucher,epoch,100,UUID.randomUUID().toString()).status()).isEqualTo("DUPLICATE");
        assertThat(processor.process(reserve(102)).status()).isEqualTo("SUCCEEDED");assertThat(dbStock()).isEqualTo(8);
    }
    @Test void missingReservationCannotAuthorizeBlindStockIncrement() {
        var m=reserve(100);processor.abort(m,"USER_CANCELLED",false);
        redis.delete(ReservationCache.hold(voucher,epoch,100,m.requestId()));
        assertThatThrownBy(this::releases).hasMessageContaining("Missing reservation");assertThat(stock()).isEqualTo(9);
    }
    @Test void mismatchedInventoryPausesActivityInsteadOfResellingPhantomPermit() {
        var m=reserve(100);jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=?",voucher);
        assertThat(processor.process(m).reason()).isEqualTo("INVENTORY_MISMATCH");
        assertThat(ledger.activity(voucher).state()).isEqualTo("PAUSED");
        assertThatThrownBy(this::releases).hasMessageContaining("recovery");assertThat(stock()).isEqualTo(9);
    }
    @Test void changedRedisProcessIdentityRequiresFencedRecoveryEvenWhenKeysSurvive() {
        reserve(100);redis.opsForHash().put(ReservationCache.metadata(voucher),"runId","previous-server-process");
        assertThatThrownBy(()->coordinator.prepare(voucher)).hasMessageContaining("恢复");
        assertThat(ledger.activity(voucher).state()).isEqualTo("PAUSED");
        epoch=coordinator.recover(1,voucher);assertThat(stock()).isEqualTo(10);
    }
    @Test void corruptedUserKeyCannotPartiallyIncrementStockDuringRelease() {
        var m=reserve(100);processor.abort(m,"USER_CANCELLED",false);
        redis.delete(ReservationCache.generation(voucher,epoch)+"users");
        redis.opsForValue().set(ReservationCache.generation(voucher,epoch)+"users","wrong-type");
        assertThatThrownBy(this::releases).hasMessageContaining("Missing reservation");assertThat(stock()).isEqualTo(9);
        assertThatThrownBy(this::releases).hasMessageContaining("Missing reservation");assertThat(stock()).isEqualTo(9);
    }
    @Test void wrongRedisKeyTypeIsDetectedBeforeInventoryMutation() {
        redis.opsForValue().set(ReservationCache.generation(voucher,epoch)+"send","bad type");
        assertThat(cache.reserve(voucher,epoch,100,UUID.randomUUID().toString()).status()).isEqualTo("CORRUPT");assertThat(stock()).isEqualTo(10);
    }
    @Test void missingUserIndexIsDetectedByInventoryConservation() {
        reserve(100);redis.delete(ReservationCache.generation(voucher,epoch)+"users");
        assertThat(cache.reserve(voucher,epoch,101,UUID.randomUUID().toString()).status()).isEqualTo("CORRUPT");assertThat(stock()).isEqualTo(9);
    }
    @Test void senderCrashAfterLeaseIsReclaimedAndOldAcknowledgementIsFenced() {
        var m=reserve(100);assertThat(cache.claim(m,"old")).isTrue();
        assertThat(cache.claim(m,"new")).isFalse();
        redis.opsForZSet().add(ReservationCache.generation(voucher,epoch)+"send",ReservationCache.member(100,m.requestId()),0);
        assertThat(cache.claim(m,"new")).isTrue();cache.sent(m,"old");
        assertThat(redis.opsForZSet().zCard(ReservationCache.generation(voucher,epoch)+"send")).isEqualTo(1);
        cache.sent(m,"new");assertThat(redis.opsForZSet().zCard(ReservationCache.generation(voucher,epoch)+"send")).isZero();
        assertThat(stock()).isEqualTo(9);
    }
    @Test void lostProducerAckRetainsTaskForSameIdentityRetry() throws Exception {
        var m=reserve(100);when(publisher.send(any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("ack lost")));
        assertThat(worker.send(m).get()).isFalse();assertThat(stock()).isEqualTo(9);
        redis.opsForZSet().add(ReservationCache.generation(voucher,epoch)+"send",ReservationCache.member(100,m.requestId()),0);
        when(publisher.send(any())).thenReturn(CompletableFuture.completedFuture(null));
        assertThat(worker.send(m).get()).isTrue();verify(publisher,times(2)).send(m);
    }
    @Test void releaseAppliedButDatabaseAcknowledgementLostIsIdempotent() {
        var m=reserve(100);processor.abort(m,"USER_CANCELLED",false);
        assertThat(cache.apply(voucher,epoch,100,m.requestId(),true,"",0)).isEqualTo(1);
        releases();assertThat(stock()).isEqualTo(10);
    }
    @Test void oldRejectedIdentityRetriedInNewGenerationCannotLeakANewHold() {
        var old=reserve(100);processor.abort(old,"USER_CANCELLED",false);releases();
        epoch=coordinator.recover(1,voucher);
        // Models a request retry racing with persistence of an old terminal result.
        var retried=cache.reserve(voucher,epoch,100,old.requestId()).message();
        assertThat(stock()).isEqualTo(9);assertThat(processor.process(retried).status()).isEqualTo("REJECTED");
        releases();assertThat(stock()).isEqualTo(10);
    }
    @Test void snapshotAlreadyContainingClosedOrderDoesNotDoubleReturnStock() {
        var m=reserve(100);var p=purchase(m,processor.process(m));closeOrder(p.orderId());
        epoch=coordinator.recover(1,voucher);assertThat(stock()).isEqualTo(10);
        coordinator.syncOrder(p);assertThat(stock()).isEqualTo(10);
    }
    @Test void oldConfirmCannotResurrectReleasedReservation() {
        var m=reserve(100);var p=purchase(m,processor.process(m));coordinator.syncOrder(p);closeOrder(p.orderId());coordinator.syncOrder(p);
        assertThat(cache.apply(voucher,epoch,100,m.requestId(),false,Long.toString(p.orderId()),1)).isZero();assertThat(stock()).isEqualTo(10);
    }
    @Test void expiredRequestIsTerminatedBeforeReleaseAndLateReplayStaysRejected() {
        properties.setMaxQueueSeconds(0);var m=reserve(100);
        assertThat(processor.abort(m,"QUEUE_EXPIRED",true).status()).isEqualTo("REJECTED");
        releases();assertThat(stock()).isEqualTo(10);assertThat(processor.process(m).reason()).isEqualTo("QUEUE_EXPIRED");
    }
    @Test void cancelAndCreateRaceHaveOneDurableWinner() throws Exception {
        var m=reserve(100);var start=new CountDownLatch(1);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var create=pool.submit(()->{start.await();return processor.process(m);});
            var cancel=pool.submit(()->{start.await();return processor.abort(m,"USER_CANCELLED",false);});
            start.countDown();assertThat(create.get(10,TimeUnit.SECONDS)).isEqualTo(cancel.get(10,TimeUnit.SECONDS));
        }
        releases();assertThat(dbStock()+orderCount()).isEqualTo(10);assertThat(stock()).isEqualTo(dbStock());
    }
    @Test void incrementalMigrationPreservesExistingOrdersAndAllowsClosedOrderRebuy() throws Exception {
        var config=new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://127.0.0.1:13388/hmdp_reservation_migration_it?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai");
        config.setUsername("root");config.setConnectionInitSql("SET SESSION sql_mode='NO_ENGINE_SUBSTITUTION'");
        try(var migrationSource=new HikariDataSource(config)) {
            String full=new String(new ClassPathResource("db/hmdp.sql").getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            String old=full.substring(0,full.indexOf("-- Apply once after 2026-09-18-kafka-purchase.sql"));
            new ResourceDatabasePopulator(new org.springframework.core.io.ByteArrayResource(old.getBytes(java.nio.charset.StandardCharsets.UTF_8))).execute(migrationSource);
            var db=new JdbcTemplate(migrationSource);
            db.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES (99001,99001,99001,4)");
            new ResourceDatabasePopulator(new ClassPathResource("db/patches/2026-09-19-redis-reservation.sql")).execute(migrationSource);
            new PurchaseSchemaVerifier(db).afterPropertiesSet();new SeckillSchemaVerifier(db).afterPropertiesSet();
            db.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES (99002,99001,99001,1)");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE user_id=99001",Integer.class)).isEqualTo(2);
            assertThatThrownBy(()->db.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES (99003,99001,99001,1)"))
                    .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        }
    }
    @Test void concurrentColdInitializationDoesNotPauseWinningGeneration() throws Exception {
        long other=IDS.incrementAndGet();
        jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock,total_stock,begin_time,end_time) VALUES (?,1,1,TIMESTAMPADD(HOUR,-1,NOW(3)),TIMESTAMPADD(HOUR,1,NOW(3)))",other);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=new ArrayList<Future<?>>();
            for(int i=0;i<20;i++)futures.add(pool.submit(()->{try { coordinator.prepare(other); } catch(RuntimeException busy) { /* cold in-progress admission may fail closed */ }}));
            for(var f:futures)f.get(10,TimeUnit.SECONDS);
        }
        assertThat(ledger.activity(other).state()).isEqualTo("READY");assertThat(coordinator.prepare(other)).isGreaterThan(1);
    }
}

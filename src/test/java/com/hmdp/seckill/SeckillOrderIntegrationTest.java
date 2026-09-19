package com.hmdp.seckill;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.config.SchedulerProperties;
import com.hmdp.trade.CouponTradeProperties;
import com.hmdp.dto.SeckillOrderStatusDTO;
import com.hmdp.dto.UserDTO;
import com.hmdp.messaging.KafkaTopics;
import com.hmdp.utils.UserHolder;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.serializer.JsonSerializer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static com.hmdp.seckill.SeckillOrderRepository.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Uses only disposable services started by scripts/test-seckill.sh. */
@EnabledIfSystemProperty(named = "seckill.it", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SeckillOrderIntegrationTest {
    private HikariDataSource datasource;
    private LettuceConnectionFactory redisFactory;
    private JdbcTemplate jdbc;
    private StringRedisTemplate redis;
    private DataSourceTransactionManager manager;
    private SeckillOrderRepository repository;
    private SeckillOrderProperties properties;
    private SeckillOrderTransaction transaction;
    private SeckillOrderCache cache;
    private KafkaTemplate<String, Object> kafka;
    private SeckillOrderWorker worker;
    private SeckillOrderApplication app;
    private long voucher;
    private static final AtomicLong IDS = new AtomicLong(810000);

    @BeforeAll void infrastructure() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://127.0.0.1:13388/hmdp_confirmed_it?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai");
        config.setUsername("root");
        config.setPassword("");
        config.setMaximumPoolSize(16);
        config.setConnectionInitSql("SET SESSION sql_mode='NO_ENGINE_SUBSTITUTION'");
        datasource = new HikariDataSource(config);
        jdbc = new JdbcTemplate(datasource);
        manager = new DataSourceTransactionManager(datasource);
        new ResourceDatabasePopulator(new ClassPathResource("db/hmdp.sql")).execute(datasource);
        redisFactory = new LettuceConnectionFactory("127.0.0.1", 16388);
        redisFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(redisFactory);
        redis.afterPropertiesSet();
    }

    @BeforeEach @SuppressWarnings("unchecked") void setup() {
        jdbc.update("DELETE FROM seckill_order_outbox");
        jdbc.update("DELETE FROM tb_voucher_order");
        jdbc.update("DELETE FROM tb_seckill_voucher");
        voucher = IDS.incrementAndGet();
        jdbc.update("INSERT INTO tb_voucher(id,shop_id,title,pay_value,actual_value,type,status) VALUES (?,1,'测试券',500,1000,1,1)",voucher);
        jdbc.update("""
                INSERT INTO tb_seckill_voucher(voucher_id,stock,total_stock,begin_time,end_time)
                VALUES (?,10,10,TIMESTAMPADD(HOUR,-1,NOW(3)),TIMESTAMPADD(HOUR,1,NOW(3)))
                """, voucher);
        repository = new SeckillOrderRepository(jdbc,new CouponTradeProperties());
        properties = new SeckillOrderProperties();
        properties.setAdmissionBurst(1000);
        properties.setAdmissionRate(10000);
        properties.setMaxConcurrentOrders(16);
        transaction = new SeckillOrderTransaction(repository, manager, properties);
        cache = new SeckillOrderCache(redis, properties);
        kafka = mock(KafkaTemplate.class);
        doReturn(CompletableFuture.completedFuture(null)).when(kafka).send(anyString(), anyString(), any());
        worker = worker(repository, cache, kafka);
        app = app(repository, transaction, cache);
        UserDTO user = new UserDTO(); user.setId(10L); UserHolder.saveUser(user);
    }

    @AfterEach void clearUser() { UserHolder.removeUser(); }

    @AfterAll void close() {
        if (redisFactory != null) redisFactory.destroy();
        if (datasource != null) datasource.close();
    }

    private SeckillOrderApplication app(SeckillOrderRepository repo, SeckillOrderTransaction tx, SeckillOrderCache c) {
        return new SeckillOrderApplication(repo, tx, c, properties, event -> {});
    }

    private SeckillOrderWorker worker(SeckillOrderRepository repo, SeckillOrderCache c, KafkaTemplate<String, Object> k) {
        return new SeckillOrderWorker(repo, c, k, properties, new SchedulerProperties(),
                Runnable::run, new SimpleMeterRegistry());
    }

    private Purchase request(long user) { return new Purchase(IDS.incrementAndGet(), user, voucher); }
    private int stock() { return jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, voucher); }
    private long count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class); }
    private long done(Destination d) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM seckill_order_outbox WHERE " + d.column + "_done_at IS NOT NULL", Long.class);
    }
    private void due(Destination d) {
        jdbc.update("UPDATE seckill_order_outbox SET " + d.column + "_next_at=TIMESTAMPADD(SECOND,-1,NOW(3))");
    }

    @Test void responseIsReturnedOnlyAfterStockOrderAndEventCommit() {
        var result = app.place(voucher, UUID.randomUUID().toString());
        assertThat(result.getSuccess()).isTrue();
        long id = Long.parseLong((String) result.getData());
        assertThat(repository.purchase(id)).isEqualTo(new Purchase(id, 10, voucher));
        assertThat(stock()).isEqualTo(9);
        assertThat(count("seckill_order_outbox")).isEqualTo(1);
        assertThat(done(Destination.KAFKA)).isZero();
        assertThat(((SeckillOrderStatusDTO) app.status(id).getData()).status()).isEqualTo("SUCCEEDED");
        worker.publish();
        worker.sync();
        assertThat(done(Destination.KAFKA)).isEqualTo(1);
        assertThat(done(Destination.CACHE)).isEqualTo(1);
        assertThat(cache.inspect(voucher, 10, true).orderId()).isEqualTo(id);
        assertThat(redis.opsForHash().get(SeckillOrderCache.metadataKey(voucher), "stock")).isEqualTo("9");
    }

    @Test void concurrentBuyersNeverOversellAndEachOrderHasExactlyOneEvent() throws Exception {
        int attempts = 80;
        var ready = new CountDownLatch(attempts);
        var start = new CountDownLatch(1);
        var successes = new AtomicLong();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < attempts; i++) {
                Purchase purchase = request(1000 + i);
                futures.add(threads.submit(() -> {
                    ready.countDown();
                    start.await();
                    try { transaction.confirm(purchase); successes.incrementAndGet(); }
                    catch (SeckillOrderTransaction.Unavailable soldOut) { }
                    return null;
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (var future : futures) future.get(20, TimeUnit.SECONDS);
        }
        assertThat(successes.get()).isEqualTo(10);
        assertThat(stock()).isZero();
        assertThat(count("tb_voucher_order")).isEqualTo(10);
        assertThat(count("seckill_order_outbox")).isEqualTo(10);
        assertThat(repository.inventory(voucher).version()).isEqualTo(10);
    }

    @Test void concurrentDifferentRequestIdsForOneUserReturnSameOrder() throws Exception {
        var start = new CountDownLatch(1);
        var orders = ConcurrentHashMap.<Long>newKeySet();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 40; i++) {
                Purchase purchase = request(10);
                futures.add(threads.submit(() -> {
                    start.await();
                    orders.add(transaction.confirm(purchase).orderId());
                    return null;
                }));
            }
            start.countDown();
            for (var future : futures) future.get(20, TimeUnit.SECONDS);
        }
        assertThat(orders).hasSize(1);
        assertThat(stock()).isEqualTo(9);
        assertThat(count("tb_voucher_order")).isEqualTo(1);
        assertThat(count("seckill_order_outbox")).isEqualTo(1);
    }

    @Test void failureAfterOutboxInsertRollsBackAllThreeWrites() {
        var broken = spy(repository);
        doAnswer(call -> { call.callRealMethod(); throw new IllegalStateException("crash before commit"); })
                .when(broken).enqueue(any());
        var tx = new SeckillOrderTransaction(broken, manager, properties);
        assertThatThrownBy(() -> tx.confirm(request(10))).hasMessage("crash before commit");
        assertThat(stock()).isEqualTo(10);
        assertThat(count("tb_voucher_order")).isZero();
        assertThat(count("seckill_order_outbox")).isZero();
        assertThat(repository.inventory(voucher).version()).isZero();
    }

    @Test void unavailableInventoryRollsBackInsertedPurchaseQualification() {
        jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=?", voucher);
        Purchase purchase = request(10);
        assertThatThrownBy(() -> transaction.confirm(purchase)).isInstanceOf(SeckillOrderTransaction.Unavailable.class);
        assertThat(count("tb_voucher_order")).isZero();
        assertThat(count("seckill_order_outbox")).isZero();
        jdbc.update("UPDATE tb_seckill_voucher SET stock=1,stock_version=stock_version+1 WHERE voucher_id=?", voucher);
        assertThat(transaction.confirm(purchase)).isEqualTo(purchase);
        assertThat(stock()).isZero();
    }

    @Test void stalePositiveMetadataCannotBypassDatabaseActivityWindow() {
        cache.warm(repository.inventory(voucher));
        jdbc.update("UPDATE tb_seckill_voucher SET begin_time=TIMESTAMPADD(HOUR,2,NOW(3)),end_time=TIMESTAMPADD(HOUR,3,NOW(3)),stock_version=stock_version+1 WHERE voucher_id=?", voucher);
        assertThat(app.place(voucher, null).getErrorMsg()).contains("尚未开始");
        assertThat(stock()).isEqualTo(10);
        assertThat(count("tb_voucher_order")).isZero();
        assertThat(count("seckill_order_outbox")).isZero();
    }

    @Test void expiredActivityCannotCommitEvenWhenRedisAllowsIt() {
        cache.warm(repository.inventory(voucher));
        jdbc.update("UPDATE tb_seckill_voucher SET end_time=TIMESTAMPADD(SECOND,-1,NOW(3)),stock_version=stock_version+1 WHERE voucher_id=?", voucher);
        assertThat(app.place(voucher, null).getErrorMsg()).contains("结束");
        assertThat(count("tb_voucher_order")).isZero();
    }

    @Test void unrelatedOrderIdCollisionDoesNotBecomeFalseSuccess() {
        Purchase first = transaction.confirm(request(11));
        assertThatThrownBy(() -> transaction.confirm(new Purchase(first.orderId(), 12, voucher)))
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(stock()).isEqualTo(9);
        assertThat(count("seckill_order_outbox")).isEqualTo(1);
    }

    @Test void responseLostAfterCommitIsResolvedByBusinessKeyAndNeverRefunded() {
        String key = UUID.randomUUID().toString();
        var uncertain = spy(transaction);
        doAnswer(call -> { call.callRealMethod(); throw new IllegalStateException("commit response lost"); })
                .when(uncertain).confirm(any());
        var result = app(repository, uncertain, cache).place(voucher, key);
        assertThat(result.getSuccess()).isFalse();
        assertThat(((SeckillOrderStatusDTO) result.getData()).status()).isEqualTo("UNKNOWN");
        var query = (SeckillOrderStatusDTO) app.resultByVoucher(voucher).getData();
        assertThat(query.status()).isEqualTo("SUCCEEDED");
        assertThat(app.place(voucher, key).getData()).isEqualTo(query.orderId().toString());
        assertThat(stock()).isEqualTo(9);
        assertThat(count("seckill_order_outbox")).isEqualTo(1);
    }

    @Test void resultLookupWorksAfterCacheLossAndSelloutWithoutKnowingOrderId() {
        jdbc.update("UPDATE tb_seckill_voucher SET stock=1 WHERE voucher_id=?", voucher);
        Purchase purchase = transaction.confirm(request(10));
        // A MISS loads the sold-out snapshot; a separate bounded result lookup resolves the purchase.
        assertThat(app.place(voucher, UUID.randomUUID().toString()).getSuccess()).isFalse();
        var status = (SeckillOrderStatusDTO) app.resultByVoucher(voucher).getData();
        assertThat(status.orderId()).isEqualTo(purchase.orderId());
        assertThat(status.status()).isEqualTo("SUCCEEDED");
        assertThat(stock()).isZero();
    }

    @Test void cachedSoldoutDoesNotHitDatabase() {
        jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=?", voucher);
        cache.warm(repository.inventory(voucher));
        var tracked = spy(repository);
        var filtered = app(tracked, transaction, cache);
        for (int i = 0; i < 20; i++) assertThat(filtered.place(voucher, null).getSuccess()).isFalse();
        verifyNoInteractions(tracked);
    }

    @Test void kafkaOutageCannotDelayOrderCommitOrCacheSync() {
        var future = new CompletableFuture<org.springframework.kafka.support.SendResult<String, Object>>();
        when(kafka.send(anyString(), anyString(), any())).thenReturn(future);
        assertThat(app.place(voucher, null).getSuccess()).isTrue();
        worker.publish();
        worker.sync();
        assertThat(done(Destination.KAFKA)).isZero();
        assertThat(done(Destination.CACHE)).isEqualTo(1);
        future.completeExceptionally(new IllegalStateException("broker unavailable"));
        assertThat(done(Destination.KAFKA)).isZero();
        assertThat(stock()).isEqualTo(9);
        due(Destination.KAFKA);
        doReturn(CompletableFuture.completedFuture(null)).when(kafka).send(anyString(), anyString(), any());
        worker.publish();
        assertThat(done(Destination.KAFKA)).isEqualTo(1);
    }

    @Test void failedCacheDeliveryRemainsRetryableWithoutChangingOrder() {
        transaction.confirm(request(10));
        var unavailable = spy(cache);
        doThrow(new IllegalStateException("Redis down")).when(unavailable).remember(any());
        worker(repository, unavailable, kafka).sync();
        assertThat(done(Destination.CACHE)).isZero();
        assertThat(stock()).isEqualTo(9);
        due(Destination.CACHE);
        worker.sync();
        assertThat(done(Destination.CACHE)).isEqualTo(1);
        assertThat(stock()).isEqualTo(9);
    }

    @Test void lostCacheAcknowledgementAndReplayAreIdempotent() {
        transaction.confirm(request(10));
        var noAck = spy(repository);
        doThrow(new IllegalStateException("ack lost")).when(noAck).complete(eq(Destination.CACHE), any());
        worker(noAck, cache, kafka).sync();
        assertThat(done(Destination.CACHE)).isZero();
        due(Destination.CACHE);
        worker.sync();
        assertThat(done(Destination.CACHE)).isEqualTo(1);
        assertThat(redis.opsForHash().get(SeckillOrderCache.metadataKey(voucher), "stock")).isEqualTo("9");
        assertThat(stock()).isEqualTo(9);
    }

    @Test void stalePublisherCallbackCannotAcknowledgeANewerLease() {
        transaction.confirm(request(10));
        Delivery old = repository.claim(Destination.KAFKA, repository.due(Destination.KAFKA, 1).getFirst(), 120);
        due(Destination.KAFKA);
        Delivery current = repository.claim(Destination.KAFKA, repository.due(Destination.KAFKA, 1).getFirst(), 120);
        assertThat(repository.complete(Destination.KAFKA, old)).isFalse();
        repository.retry(Destination.KAFKA, old, 1, "old failure");
        assertThat(repository.complete(Destination.KAFKA, current)).isTrue();
    }

    @Test void retriesContinuePastEightFailuresAndRecover() {
        transaction.confirm(request(10));
        when(kafka.send(anyString(), anyString(), any())).thenThrow(new IllegalStateException("offline"));
        for (int i = 0; i < 10; i++) { due(Destination.KAFKA); worker.publish(); }
        assertThat(done(Destination.KAFKA)).isZero();
        due(Destination.KAFKA);
        doReturn(CompletableFuture.completedFuture(null)).when(kafka).send(anyString(), anyString(), any());
        worker.publish();
        assertThat(done(Destination.KAFKA)).isEqualTo(1);
        assertThat(stock()).isEqualTo(9);
    }

    @Test void delayedSnapshotCannotOverwriteNewerStockIncludingBigintVersions() {
        var inventory = repository.inventory(voucher);
        cache.warm(new Inventory(voucher, 4, 9007199254740993L, inventory.beginMillis(), inventory.endMillis(), inventory.observedMillis()));
        cache.warm(new Inventory(voucher, 5, 9007199254740992L, inventory.beginMillis(), inventory.endMillis(), inventory.observedMillis()));
        assertThat(redis.opsForHash().get(SeckillOrderCache.metadataKey(voucher), "stock")).isEqualTo("4");
    }

    @Test void replayAfterCacheDeletionHydratesCurrentStockInsteadOfOldDelta() {
        Purchase first = transaction.confirm(request(10));
        worker.sync();
        transaction.confirm(request(11));
        redis.delete(SeckillOrderCache.metadataKey(voucher));
        jdbc.update("UPDATE seckill_order_outbox SET cache_done_at=NULL,cache_next_at=NOW(3) WHERE order_id=?", first.orderId());
        worker.sync();
        assertThat(redis.opsForHash().get(SeckillOrderCache.metadataKey(voucher), "stock")).isEqualTo("8");
        assertThat(stock()).isEqualTo(8);
    }

    @Test void admissionTokensDoNotReserveAnyBusinessStock() {
        properties.setAdmissionBurst(1);
        properties.setAdmissionRate(1);
        cache.warm(repository.inventory(voucher));
        assertThat(cache.inspect(voucher, 10, true).status()).isEqualTo(SeckillOrderCache.Status.ALLOW);
        assertThat(cache.inspect(voucher, 11, true).status()).isEqualTo(SeckillOrderCache.Status.BUSY);
        assertThat(stock()).isEqualTo(10);
        assertThat(count("tb_voucher_order")).isZero();
    }

    @Test void cancellingConfirmedOrUnknownRequestNeverReleasesInventory() {
        Purchase purchase = transaction.confirm(request(10));
        assertThat(app.cancel(purchase.orderId()).getSuccess()).isFalse();
        assertThat(app.cancel(IDS.incrementAndGet()).getSuccess()).isFalse();
        assertThat(stock()).isEqualTo(9);
        assertThat(transaction.confirm(request(10)).orderId()).isEqualTo(purchase.orderId());
    }

    @Test void startupRejectsMissingBusinessUniqueConstraint() {
        new SeckillSchemaVerifier(jdbc).afterPropertiesSet();
        jdbc.execute("ALTER TABLE tb_voucher_order DROP INDEX uk_user_voucher");
        try {
            assertThatThrownBy(() -> new SeckillSchemaVerifier(jdbc).afterPropertiesSet())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("UNIQUE");
        } finally { jdbc.execute("ALTER TABLE tb_voucher_order ADD UNIQUE KEY uk_user_voucher(active_user_id,voucher_id)"); }
    }

    @Test void startupRejectsUndrainedOldTasks() {
        jdbc.execute("CREATE TABLE seckill_order_task(biz_status VARCHAR(16),redis_sync_status VARCHAR(16)) ENGINE=InnoDB");
        try {
            jdbc.update("INSERT INTO seckill_order_task VALUES ('ACCEPTED','WAIT_RESULT')");
            assertThatThrownBy(() -> new SeckillSchemaVerifier(jdbc).afterPropertiesSet()).hasMessageContaining("Drain old");
        } finally { jdbc.execute("DROP TABLE seckill_order_task"); }
    }

    @Test
    @EnabledIfSystemProperty(named = "seckill.kafka.it", matches = "true")
    void actualKafkaReceivesOnlyCommittedOrderCreatedFacts() throws Exception {
        var producerConfig = new HashMap<String, Object>();
        producerConfig.put("bootstrap.servers", "127.0.0.1:19092");
        producerConfig.put("acks", "all");
        producerConfig.put("enable.idempotence", true);
        producerConfig.put("key.serializer", StringSerializer.class);
        producerConfig.put("value.serializer", JsonSerializer.class);
        var factory = new DefaultKafkaProducerFactory<String, Object>(producerConfig);
        try {
            var template = new KafkaTemplate<String, Object>(factory);
            Purchase purchase = transaction.confirm(request(10));
            worker(repository, cache, template).publish();
            var consumerConfig = Map.<String, Object>of(
                    "bootstrap.servers", "127.0.0.1:19092",
                    "group.id", "confirmed-it-" + UUID.randomUUID(),
                    "auto.offset.reset", "earliest",
                    "enable.auto.commit", false,
                    "key.deserializer", StringDeserializer.class,
                    "value.deserializer", StringDeserializer.class);
            try (var consumer = new KafkaConsumer<String, String>(consumerConfig)) {
                consumer.subscribe(java.util.List.of(KafkaTopics.COUPON_ORDER_EVENTS));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                boolean received = false;
                while (!received && System.nanoTime() < deadline) {
                    for (var record : consumer.poll(Duration.ofMillis(200))) {
                        var event = new ObjectMapper().readValue(record.value(), SeckillOrderEvent.class);
                        if (!event.orderId().equals(Long.toString(purchase.orderId()))) continue;
                        assertThat(event.eventId()).isNotBlank();
                        assertThat(event.eventType()).isEqualTo("ORDER_CREATED");
                        assertThat(repository.purchase(purchase.orderId())).isEqualTo(purchase);
                        assertThat(stock()).isEqualTo(9);
                        received = true;
                    }
                }
                assertThat(received).isTrue();
            }
        } finally { factory.destroy(); }
    }
}

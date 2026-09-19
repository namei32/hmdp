package com.hmdp.purchase;

import com.hmdp.seckill.*;
import com.hmdp.trade.CouponTradeProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@EnabledIfSystemProperty(named="seckill.it",matches="true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PurchaseProcessorIntegrationTest {
    HikariDataSource source;
    JdbcTemplate jdbc;
    DataSourceTransactionManager manager;
    PurchaseRequestRepository requests;
    SeckillOrderRepository orders;
    PurchaseProcessor processor;
    PurchaseProperties properties;
    long voucher;
    static final AtomicLong IDS=new AtomicLong(990000);

    @BeforeAll void database() {
        var config=new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://127.0.0.1:13388/hmdp_purchase_it?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai");
        config.setUsername("root"); config.setPassword(""); config.setMaximumPoolSize(16);
        config.setConnectionInitSql("SET SESSION sql_mode='NO_ENGINE_SUBSTITUTION'");
        source=new HikariDataSource(config); jdbc=new JdbcTemplate(source); manager=new DataSourceTransactionManager(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/hmdp.sql")).execute(source);
    }
    @AfterAll void close() { if(source!=null) source.close(); }
    @BeforeEach void setup() {
        voucher=IDS.incrementAndGet();
        jdbc.update("INSERT INTO tb_voucher(id,shop_id,title,pay_value,actual_value,type,status) VALUES (?,1,'purchase test',500,1000,1,1)",voucher);
        jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock,total_stock,begin_time,end_time) VALUES (?,10,10,TIMESTAMPADD(HOUR,-1,NOW(3)),TIMESTAMPADD(HOUR,1,NOW(3)))",voucher);
        jdbc.update("INSERT INTO coupon_reservation_activity(voucher_id,epoch,state) VALUES (?,1,'READY')",voucher);
        requests=new PurchaseRequestRepository(jdbc);
        orders=new SeckillOrderRepository(jdbc,new CouponTradeProperties());
        properties=new PurchaseProperties();
        processor=processor(orders);
    }
    PurchaseProcessor processor(SeckillOrderRepository repository) {
        return new PurchaseProcessor(requests,repository,properties,new SeckillOrderProperties(),manager,event->{},new ReservationLedger(jdbc));
    }
    PurchaseMessage message(long user) { return new PurchaseMessage(2,UUID.randomUUID().toString(),user,voucher,requests.now()); }
    int stock() { return jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?",Integer.class,voucher); }
    long orders() { return jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?",Long.class,voucher); }
    long events() { return jdbc.queryForObject("SELECT COUNT(*) FROM seckill_order_outbox WHERE voucher_id=?",Long.class,voucher); }
    java.util.List<PurchaseResult> concurrent(java.util.List<PurchaseMessage> messages) throws Exception {
        var start=new CountDownLatch(1);
        try(var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=new ArrayList<Future<PurchaseResult>>();
            for(var message:messages) futures.add(threads.submit(()->{ start.await();return processor.process(message); }));
            start.countDown();
            var results=new ArrayList<PurchaseResult>();
            for(var future:futures) results.add(future.get(30,TimeUnit.SECONDS));
            return results;
        }
    }
    @Test void tenReservedBuyersCreateTenOrdersWithoutOverselling() throws Exception {
        var messages=new ArrayList<PurchaseMessage>();
        for(int i=0;i<10;i++) messages.add(message(IDS.incrementAndGet()));
        var outcomes=concurrent(messages);
        assertThat(outcomes.stream().filter(r->r.status().equals("SUCCEEDED"))).hasSize(10);
        assertThat(outcomes.stream().filter(r->r.status().equals("REJECTED"))).hasSize(0);
        assertThat(stock()).isZero(); assertThat(orders()).isEqualTo(10); assertThat(events()).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM coupon_purchase_request WHERE voucher_id=? AND status='PROCESSING'",Long.class,voucher)).isZero();
    }
    @Test void sameMessageConcurrentReplayDeductsOnce() throws Exception {
        var message=message(IDS.incrementAndGet());
        var results=concurrent(java.util.Collections.nCopies(30,message));
        assertThat(results.stream().map(PurchaseResult::orderId).distinct()).hasSize(1);
        assertThat(stock()).isEqualTo(9); assertThat(orders()).isEqualTo(1); assertThat(events()).isEqualTo(1);
    }
    @Test void differentRequestIdsForSameBuyerStillReturnOneOrder() throws Exception {
        long user=IDS.incrementAndGet();
        var messages=new ArrayList<PurchaseMessage>();
        for(int i=0;i<30;i++) messages.add(message(user));
        var results=concurrent(messages);
        assertThat(results.stream().filter(x->x.status().equals("SUCCEEDED"))).hasSize(1);
        assertThat(results.stream().filter(x->x.reason()!=null && x.reason().equals("ALREADY_PURCHASED"))).hasSize(29);
        assertThat(stock()).isEqualTo(9); assertThat(orders()).isEqualTo(1); assertThat(events()).isEqualTo(1);
    }
    @Test void failureAfterEventInsertRollsBackRequestStockOrderAndEvent() {
        var broken=spy(orders);
        doAnswer(call->{call.callRealMethod();throw new IllegalStateException("crash before commit");}).when(broken).enqueue(any());
        var message=message(IDS.incrementAndGet());
        assertThatThrownBy(()->processor(broken).process(message)).hasMessage("crash before commit");
        assertThat(stock()).isEqualTo(10); assertThat(orders()).isZero(); assertThat(events()).isZero();
        assertThat(requests.find(message.userId(),message.requestId())).isNull();
        assertThat(processor.process(message).status()).isEqualTo("SUCCEEDED");
    }
    @Test void lostAcknowledgementReplaysCommittedResult() {
        var message=message(IDS.incrementAndGet());
        var first=processor.process(message);
        // No Kafka offset/ACK is recorded; redelivery executes the same handler again.
        var repeated=processor.process(message);
        assertThat(repeated).isEqualTo(first);
        assertThat(stock()).isEqualTo(9); assertThat(orders()).isEqualTo(1); assertThat(events()).isEqualTo(1);
    }
    @Test void rejectedRequestDoesNotBecomeSuccessfulAfterRestock() {
        jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=?",voucher);
        var message=message(IDS.incrementAndGet());
        var rejected=processor.process(message);
        assertThat(rejected.status()).isEqualTo("REJECTED");
        jdbc.update("UPDATE tb_seckill_voucher SET stock=10 WHERE voucher_id=?",voucher);
        assertThat(processor.process(message)).isEqualTo(rejected);
        assertThat(stock()).isEqualTo(10);assertThat(orders()).isZero();
    }
    @Test void admittedBeforeEndCanBeProcessedAfterEnd() {
        long now=requests.now();
        jdbc.update("UPDATE tb_seckill_voucher SET end_time=TIMESTAMPADD(SECOND,-1,NOW(3)) WHERE voucher_id=?",voucher);
        var message=new PurchaseMessage(2,UUID.randomUUID().toString(),IDS.incrementAndGet(),voucher,now-2000);
        assertThat(processor.process(message).status()).isEqualTo("SUCCEEDED");
    }
    @Test void expiredQueueRequestHasDurableRejectionAndNoStockChange() {
        var message=new PurchaseMessage(2,UUID.randomUUID().toString(),IDS.incrementAndGet(),voucher,requests.now()-301000);
        assertThat(processor.process(message).reason()).isEqualTo("QUEUE_EXPIRED");
        assertThat(stock()).isEqualTo(10);assertThat(events()).isZero();
    }
    @Test void requestCannotBeReboundToAnotherVoucher() {
        var original=message(IDS.incrementAndGet());
        processor.process(original);
        var changed=new PurchaseMessage(2,original.requestId(),original.userId(),voucher+1,original.admittedAt());
        jdbc.update("INSERT IGNORE INTO coupon_reservation_activity(voucher_id,epoch,state) VALUES (?,1,'READY')",voucher+1);
        assertThat(processor.process(changed).reason()).isEqualTo("REQUEST_REBOUND");
        assertThat(requests.find(original.userId(),original.requestId()).voucherId()).isEqualTo(voucher);
    }
    @Test void unrelatedOrderIdConflictIsNotReportedAsSuccess() {
        var message=message(IDS.incrementAndGet());
        long id=SeckillOrderApplication.orderId(message.userId(),voucher,message.requestId());
        jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id) VALUES (?,?,?)",id,message.userId()+1,voucher);
        assertThatThrownBy(()->processor.process(message)).isInstanceOf(DuplicateKeyException.class);
        assertThat(requests.find(message.userId(),message.requestId())).isNull();
        assertThat(stock()).isEqualTo(10);
    }
    @Test void migrationCanBeAppliedAgainWithoutDeletingRequests() {
        var message=message(IDS.incrementAndGet());
        var result=processor.process(message);
        new ResourceDatabasePopulator(new ClassPathResource("db/patches/2026-09-18-kafka-purchase.sql")).execute(source);
        new PurchaseSchemaVerifier(jdbc).afterPropertiesSet();
        assertThat(requests.find(message.userId(),message.requestId()).result()).isEqualTo(result);
    }
    @Test void expiredUsePeriodDoesNotCreateAnUnpayableOrder() {
        jdbc.update("UPDATE tb_seckill_voucher SET use_end_time=TIMESTAMPADD(SECOND,-1,NOW(3)) WHERE voucher_id=?",voucher);
        assertThat(processor.process(message(IDS.incrementAndGet())).reason()).isEqualTo("VOUCHER_UNAVAILABLE");
        assertThat(stock()).isEqualTo(10);assertThat(orders()).isZero();assertThat(events()).isZero();
    }
}

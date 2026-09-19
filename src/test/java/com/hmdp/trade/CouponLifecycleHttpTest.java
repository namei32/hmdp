package com.hmdp.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.auth.JwtTokenService;
import com.hmdp.dto.UserDTO;
import com.hmdp.utils.UserHolder;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfSystemProperty(named="seckill.it",matches="true")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@SuppressWarnings({"rawtypes","unchecked"})
class CouponLifecycleHttpTest {
    private static final String URL="jdbc:mysql://127.0.0.1:13388/hmdp_lifecycle_http_it?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
    private static final AtomicLong USERS=new AtomicLong(970000);
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) throws Exception {
        var source=new DriverManagerDataSource(URL,"root","");
        try (var connection=source.getConnection()) {
            connection.createStatement().execute("SET SESSION sql_mode='NO_ENGINE_SUBSTITUTION'");
            new ResourceDatabasePopulator(new ClassPathResource("db/hmdp.sql")).populate(connection);
        }
        registry.add("spring.datasource.url",()->URL);
        registry.add("spring.datasource.username",()->"root");
        registry.add("spring.datasource.password",()->"");
        registry.add("spring.datasource.hikari.maximum-pool-size",()->16);
        registry.add("spring.data.redis.host",()->"127.0.0.1");
        registry.add("spring.data.redis.port",()->16388);
        registry.add("spring.data.redis.database",()->14);
        registry.add("spring.kafka.bootstrap-servers",()->"127.0.0.1:19092");
        registry.add("spring.ai.model.chat",()->"none");
        registry.add("spring.ai.openai.api-key",()->"unused-test-key");
        registry.add("hmdp.ai.enabled",()->false);
        registry.add("spring.ai.mcp.server.enabled",()->false);
        registry.add("hmdp.scheduler.local-enabled",()->false);
        registry.add("hmdp.canal.enabled",()->false);
        registry.add("xxl.job.enabled",()->false);
        registry.add("hmdp.trade.mock-payment-enabled",()->true);
        registry.add("hmdp.trade.mock-callback-secret",()->"isolated-test-callback-secret-at-least-32-characters");
    }
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtTokenService jwt;
    @Autowired CouponOrderService orders;
    @Autowired CouponTradeRepository repository;
    @Autowired PaymentGateway gateway;
    @Autowired CouponLifecycleWorker worker;
    @Autowired PaymentCallbackVerifier signatures;
    @Autowired ObjectMapper mapper;
    @Autowired CouponTradeProperties tradeProperties;
    @Autowired com.hmdp.utils.CacheClient cacheClient;
    @Autowired com.hmdp.cache.CatalogCacheTasks catalogTasks;
    @Autowired com.hmdp.cache.CatalogCacheWorker catalogWorker;
    @org.springframework.boot.test.web.server.LocalServerPort int port;
    @Autowired com.hmdp.seckill.SeckillOrderWorker eventWorker;
    @Autowired org.springframework.data.redis.core.StringRedisTemplate redis;
    @Autowired com.hmdp.purchase.PurchaseKafkaHealth purchaseHealth;
    @Autowired com.hmdp.purchase.PurchasePublisher purchasePublisher;
    @Autowired com.hmdp.purchase.ReservationCoordinator reservationCoordinator;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("purchaseRequestContainer")
    org.springframework.kafka.listener.ConcurrentMessageListenerContainer<String,String> purchaseListener;
    private long owner,otherMerchant,buyer;
    @BeforeEach void identities() {
        owner=USERS.incrementAndGet(); otherMerchant=USERS.incrementAndGet(); buyer=USERS.incrementAndGet();
        jdbc.update("INSERT INTO merchant_account(user_id) VALUES (?),(?)",owner,otherMerchant);
        jdbc.update("INSERT INTO merchant_shop_member VALUES (1,?,'OWNER'),(2,?,'OWNER')",owner,otherMerchant);
    }
    @AfterEach void clearUser() { UserHolder.removeUser(); }
    private HttpHeaders headers(Long user) {
        var h=new HttpHeaders(); h.setContentType(MediaType.APPLICATION_JSON); h.set("Idempotency-Key",UUID.randomUUID().toString());
        if (user!=null) {
            var u=new UserDTO(); u.setId(user);u.setNickName("integration");
            h.setBearerAuth(jwt.createAccessToken(u));
        }
        return h;
    }
    private ResponseEntity<Map> call(HttpMethod method,String path,Object body,Long user) {
        return http.exchange(path,method,new HttpEntity<>(body,headers(user)),Map.class);
    }
    private Map data(ResponseEntity<Map> result) {
        assertThat(result.getStatusCode().is2xxSuccessful()).as(String.valueOf(result.getBody())).isTrue();
        assertThat(result.getBody().get("success")).isEqualTo(true);
        return (Map)result.getBody().get("data");
    }
    private long voucher(int stock) {
        var body=new LinkedHashMap<String,Object>();
        body.put("shopId",1);body.put("title","Lifecycle "+UUID.randomUUID());body.put("rules","限到店使用");
        body.put("payValue",500);body.put("actualValue",1000);body.put("stock",stock);
        body.put("beginTime",LocalDateTime.now().minusMinutes(1).toString());
        body.put("endTime",LocalDateTime.now().plusDays(1).toString());
        var result=call(HttpMethod.POST,"/voucher/seckill",body,owner);
        assertThat(result.getBody().get("success")).as(String.valueOf(result.getBody())).isEqualTo(true);
        return ((Number)result.getBody().get("data")).longValue();
    }
    private long buy(long voucher,long user) {
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20))
                .pollInterval(java.time.Duration.ofMillis(500)).until(purchaseHealth::ready);
        var result=call(HttpMethod.POST,"/voucher-order/seckill/"+voucher,null,user);
        assertThat(result.getBody().get("success")).as(String.valueOf(result.getBody())).isEqualTo(true);
        Map initial=(Map)result.getBody().get("data");
        if ("SUCCEEDED".equals(initial.get("status"))) return Long.parseLong((String)initial.get("orderId"));
        assertThat(initial.get("status")).isIn("ACCEPTED","UNKNOWN");
        var completed=new java.util.concurrent.atomic.AtomicReference<Map>();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20))
                .pollInterval(java.time.Duration.ofMillis(500)).untilAsserted(()->{
                    Map outcome=data(call(HttpMethod.GET,"/seckill/requests/"+initial.get("requestId"),null,user));
                    assertThat(outcome.get("status")).as(outcome.toString()).isEqualTo("SUCCEEDED");
                    completed.set(outcome);
                });
        return Long.parseLong((String)completed.get().get("orderId"));
    }

    @Test void kafkaAcceptedRequestSurvivesStoppedConsumerAndDoesNotReserveStock() {
        long voucher=voucher(2);
        var listener=purchaseListener;
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).until(purchaseHealth::ready);
        listener.stop();
        try {
            Map accepted=data(call(HttpMethod.POST,"/seckill/"+voucher+"/requests",null,buyer));
            assertThat(accepted.get("status")).isEqualTo("ACCEPTED");
            assertThat(accepted.get("orderId")).isNull();
            assertThat(jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?",Integer.class,voucher)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?",Integer.class,voucher)).isZero();
            String request=(String)accepted.get("requestId");
            assertThat(data(call(HttpMethod.GET,"/seckill/requests/"+request,null,buyer)).get("status")).isEqualTo("UNKNOWN");
            listener.start();
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).pollInterval(java.time.Duration.ofMillis(500))
                    .untilAsserted(()->assertThat(data(call(HttpMethod.GET,"/seckill/requests/"+request,null,buyer)).get("status")).isEqualTo("SUCCEEDED"));
            assertThat(data(call(HttpMethod.GET,"/seckill/requests/"+request,null,otherMerchant)).get("status")).isEqualTo("UNKNOWN");
            conservation(voucher);
        } finally { if(!listener.isRunning()) listener.start(); }
    }

    @Test void malformedKafkaMessageIsDurablyQuarantined() throws Exception {
        String invalid="malformed-"+UUID.randomUUID();
        purchasePublisher.sendRaw("invalid",invalid).get(5,TimeUnit.SECONDS);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(()->
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM coupon_purchase_failure WHERE payload=?",Integer.class,invalid)).isEqualTo(1));
    }

    @Test void failedOrderGoesToDltAndOwnerCanReplayAfterRepairWithoutChangingRequest() {
        long voucher=voucher(2);
        String request=UUID.randomUUID().toString();
        reservationCoordinator.prepare(voucher);
        long collision=com.hmdp.seckill.SeckillOrderApplication.orderId(buyer,voucher,request);
        jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id) VALUES (?,?,?)",collision,USERS.incrementAndGet(),voucher);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).until(purchaseHealth::ready);
        var headers=headers(buyer);headers.set("Idempotency-Key",request);
        Map accepted=data(http.exchange("/seckill/"+voucher+"/requests",HttpMethod.POST,new HttpEntity<>(null,headers),Map.class));
        assertThat(accepted.get("status")).isEqualTo("ACCEPTED");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).pollInterval(java.time.Duration.ofMillis(500))
                .untilAsserted(()->assertThat(data(call(HttpMethod.GET,"/seckill/requests/"+request,null,buyer)).get("status")).isEqualTo("REVIEW"));
        long failure=jdbc.queryForObject("SELECT MAX(id) FROM coupon_purchase_failure WHERE user_id=? AND request_id=?",Long.class,buyer,request);
        assertThat(call(HttpMethod.POST,"/merchant/shops/1/purchase-failures/"+failure+"/replay",null,otherMerchant).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?",Integer.class,voucher)).isEqualTo(2);
        jdbc.update("DELETE FROM tb_voucher_order WHERE id=?",collision);
        assertThat(call(HttpMethod.POST,"/merchant/shops/1/purchase-failures/"+failure+"/replay",null,owner).getBody().get("success")).isEqualTo(true);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).pollInterval(java.time.Duration.ofMillis(500))
                .untilAsserted(()->assertThat(data(call(HttpMethod.GET,"/seckill/requests/"+request,null,buyer)).get("status")).isEqualTo("SUCCEEDED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?",Integer.class,voucher)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM seckill_order_outbox WHERE voucher_id=? AND event_type='ORDER_CREATED'",Integer.class,voucher)).isEqualTo(1);
        conservation(voucher);
    }
    private String payment(long orderId,long user) {
        return (String)data(call(HttpMethod.POST,"/orders/"+orderId+"/payment",null,user)).get("paymentNo");
    }
    private <T> T as(long user,Supplier<T> action) {
        var dto=new UserDTO();dto.setId(user);UserHolder.saveUser(dto);
        try { return action.get(); } finally { UserHolder.removeUser(); }
    }
    private void callback(PaymentGateway.Receipt receipt) throws Exception {
        String body=mapper.writeValueAsString(new CouponOrderService.PaymentNotification(receipt.paymentNo(),receipt.tradeNo(),receipt.amount()));
        long timestamp=Instant.now().getEpochSecond();
        var h=headers(null);
        h.set("X-Payment-Timestamp",Long.toString(timestamp));h.set("X-Payment-Signature",signatures.sign(body,timestamp));
        var result=http.exchange("/payments/callback",HttpMethod.POST,new HttpEntity<>(body,h),Map.class);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(result.getBody().get("success")).isEqualTo(true);
    }
    private void conservation(long voucher) {
        Integer total=jdbc.queryForObject("SELECT total_stock FROM tb_seckill_voucher WHERE voucher_id=?",Integer.class,voucher);
        Integer available=jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?",Integer.class,voucher);
        Long active=jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=? AND status IN (1,2,3)",Long.class,voucher);
        assertThat(available).isGreaterThanOrEqualTo(0);
        assertThat(available+active).isEqualTo(total.longValue());
    }

    @Test void completeHttpPublishBuyPayRedeemUsesSnapshotsAndThreeEvents() {
        long voucher=voucher(3);
        assertThat(call(HttpMethod.GET,"/shop/1",null,null).getStatusCode()).isEqualTo(HttpStatus.OK);
        long order=buy(voucher,buyer);
        Map unpaid=data(call(HttpMethod.GET,"/orders/"+order,null,buyer));
        assertThat(unpaid.get("status")).isEqualTo("UNPAID");
        assertThat(unpaid.get("amount")).isEqualTo(500);
        assertThat(unpaid).doesNotContainKey("redeemCode");
        jdbc.update("UPDATE tb_voucher SET pay_value=900,rules='new rules' WHERE id=?",voucher);
        String payment=payment(order,buyer);
        Map paid=data(call(HttpMethod.POST,"/payments/"+payment+"/simulate",null,buyer));
        assertThat(paid.get("status")).isEqualTo("PAID");
        assertThat(paid.get("amount")).isEqualTo(500);
        assertThat(paid.get("rules")).isEqualTo("限到店使用");
        String code=(String)paid.get("redeemCode");
        assertThat(code).hasSize(32);
        Map used=data(call(HttpMethod.POST,"/merchant/shops/1/redemptions",Map.of("code",code),owner));
        assertThat(used.get("status")).isEqualTo("USED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM coupon_redemption WHERE order_id=?",Integer.class,order)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT event_type FROM seckill_order_outbox WHERE order_id=? ORDER BY event_version",String.class,order))
                .containsExactly("ORDER_CREATED","ORDER_PAID","ORDER_USED");
        conservation(voucher);
    }

    @Test void ownerCanRecoverLostRedisStateAndOldQueuedRequestIsFenced() throws Exception {
        long voucher=voucher(1);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).until(purchaseHealth::ready);
        purchaseListener.stop();
        String request;
        try {
            Map accepted=data(call(HttpMethod.POST,"/seckill/"+voucher+"/requests",null,buyer));
            request=accepted.get("requestId").toString();
            redis.delete(com.hmdp.purchase.ReservationCache.metadata(voucher));
            assertThat(call(HttpMethod.POST,"/seckill/"+voucher+"/requests",null,USERS.incrementAndGet()).getBody().get("success")).isEqualTo(false);
            String path="/merchant/shops/1/vouchers/"+voucher+"/reservation-recovery";
            assertThat(call(HttpMethod.POST,path,null,otherMerchant).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(data(call(HttpMethod.POST,path,null,owner)).get("epoch")).isNotNull();
        } finally { purchaseListener.start(); }
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).pollInterval(java.time.Duration.ofMillis(500))
                .untilAsserted(()->assertThat(data(call(HttpMethod.GET,"/seckill/requests/"+request,null,buyer)).get("reason")).isEqualTo("EPOCH_REPLACED"));
        assertThat(jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?",Integer.class,voucher)).isEqualTo(1);
        buy(voucher,buyer);conservation(voucher);
    }

    @Test void oneHundredHttpBuyersForFiftyCouponsProduceReproducibleLatencyEvidence() throws Exception {
        long voucher=voucher(50);reservationCoordinator.prepare(voucher);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).until(purchaseHealth::ready);
        var start=new java.util.concurrent.CountDownLatch(1);
        var permits=new java.util.concurrent.Semaphore(20);
        var records=new java.util.concurrent.ConcurrentHashMap<String,java.util.concurrent.atomic.AtomicLongArray>();
        var responses=new java.util.concurrent.CopyOnWriteArrayList<Map<String,Object>>();
        var measuring=new java.util.concurrent.atomic.AtomicBoolean(true);
        long began=System.nanoTime();
        try(var threads=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var observer=threads.submit(()->{
                while(measuring.get()) {
                    for(var row:jdbc.queryForList("SELECT request_id,status FROM coupon_purchase_request WHERE voucher_id=?",voucher)) {
                        var sample=records.get(row.get("request_id").toString());
                        if(sample!=null && sample.get(1)==0 && "SUCCEEDED".equals(row.get("status"))) sample.compareAndSet(1,0,System.nanoTime());
                    }
                    try { Thread.sleep(10); } catch(InterruptedException e) { Thread.currentThread().interrupt();return; }
                }
            });
            var futures=new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for(int i=0;i<100;i++) {
                long user=USERS.incrementAndGet();String request=UUID.randomUUID().toString();
                futures.add(threads.submit(()->{
                    start.await();permits.acquire();
                    try {
                        var headers=headers(user);headers.set("Idempotency-Key",request);
                        long t=System.nanoTime();records.put(request,new java.util.concurrent.atomic.AtomicLongArray(new long[]{t,0}));
                        var response=http.exchange("/seckill/"+voucher+"/requests",HttpMethod.POST,new HttpEntity<>(null,headers),Map.class);
                        double millis=(System.nanoTime()-t)/1_000_000.0;
                        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
                        boolean admitted=Boolean.TRUE.equals(response.getBody().get("success"));
                        responses.add(Map.of("requestId",request,"apiMillis",millis,"admitted",admitted));
                    } finally { permits.release(); }
                    return null;
                }));
            }
            start.countDown();
            try {
                for(var future:futures)future.get(30,TimeUnit.SECONDS);
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(()->
                    assertThat(records.values().stream().filter(x->x.get(1)>0).count()).isEqualTo(50));
            } finally { measuring.set(false);observer.get(5,TimeUnit.SECONDS); }
        }
        assertThat(responses.stream().filter(x->Boolean.TRUE.equals(x.get("admitted"))).count()).isEqualTo(50);
        conservation(voucher);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?",Integer.class,voucher)).isEqualTo(50);
        var api=responses.stream().mapToDouble(x->(Double)x.get("apiMillis")).sorted().toArray();
        var terminal=records.values().stream().filter(x->x.get(1)>0).mapToDouble(x->(x.get(1)-x.get(0))/1_000_000.0).sorted().toArray();
        var evidence=new java.util.LinkedHashMap<String,Object>();
        evidence.put("scenario","single local broker; warm activity; 100 unique buyers, 20 HTTP workers, 50 coupons; no payment");
        evidence.put("measuredAt",java.time.Instant.now().toString());evidence.put("buyers",100);evidence.put("workers",20);
        evidence.put("stock",50);evidence.put("orders",50);evidence.put("oversold",0);
        evidence.put("apiAllRequestsMillis",Map.of("p50",api[49],"p95",api[94],"p99",api[98]));
        evidence.put("submitToObservedCommittedOrderMillis",Map.of("p50",terminal[24],"p95",terminal[47],"p99",terminal[49]));
        evidence.put("observationIntervalMillis",10);evidence.put("scenarioElapsedMillis",(System.nanoTime()-began)/1_000_000.0);
        evidence.put("warning","A short correctness scenario, not sustainable QPS/TPS. Terminal latency includes database polling delay.");
        mapper.writerWithDefaultPrettyPrinter().writeValue(java.nio.file.Path.of("target/reservation-http-measurement.json").toFile(),evidence);
    }

    @Test void anonymousAndCrossMerchantWritesAndForeignOrdersAreRejected() {
        assertThat(call(HttpMethod.POST,"/shop",Map.of("name","unauthorized"),null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(call(HttpMethod.PUT,"/shop",Map.of("id",1,"name","unauthorized"),buyer).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(call(HttpMethod.PUT,"/shop",Map.of("id",1,"name","unauthorized"),otherMerchant).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        long voucher=voucher(1),order=buy(voucher,buyer);
        assertThat(call(HttpMethod.GET,"/orders/"+order,null,otherMerchant).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        String payment=payment(order,buyer);
        Map paid=data(call(HttpMethod.POST,"/payments/"+payment+"/simulate",null,buyer));
        assertThat(call(HttpMethod.POST,"/merchant/shops/1/redemptions",Map.of("code",paid.get("redeemCode")),otherMerchant).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        conservation(voucher);
    }

    @Test void timeoutReturnsStockOnceAndSameUserCanBuyAgain() {
        long voucher=voucher(1),order=buy(voucher,buyer);
        jdbc.update("UPDATE tb_voucher_order SET expires_at=TIMESTAMPADD(SECOND,-1,NOW(3)) WHERE id=?",order);
        worker.closeExpired();worker.closeExpired();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(()-> {
            eventWorker.sync();
            assertThat(redis.opsForHash().get(com.hmdp.seckill.SeckillOrderCache.metadataKey(voucher),"stock")).isEqualTo("1");
        });
        assertThat(data(call(HttpMethod.GET,"/orders/"+order,null,buyer)).get("status")).isEqualTo("CLOSED");
        data(call(HttpMethod.POST,"/orders/"+order+"/close",null,buyer));
        long repeated=buy(voucher,buyer);
        assertThat(repeated).isNotEqualTo(order);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?",Integer.class,voucher)).isEqualTo(2);
        conservation(voucher);
    }

    @Test void delayedSignedPaymentAfterClosureCreatesAndCompletesRefund() throws Exception {
        long voucher=voucher(2),order=buy(voucher,buyer);
        String payNo=payment(order,buyer);
        var receipt=gateway.capture(repository.payment(payNo));
        data(call(HttpMethod.POST,"/orders/"+order+"/close",null,buyer));
        callback(receipt);callback(receipt);
        assertThat(repository.payment(payNo).state()).isEqualTo("REFUND_PENDING");
        worker.refund();worker.refund();
        assertThat(repository.payment(payNo).state()).isEqualTo("REFUNDED");
        assertThat(gateway.find(payNo).state()).isEqualTo("REFUNDED");
        assertThat(repository.order(order).status()).isEqualTo(CouponTradeRepository.CLOSED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM coupon_refund WHERE order_id=?",Integer.class,order)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT event_type FROM seckill_order_outbox WHERE order_id=? ORDER BY event_version",String.class,order))
                .containsExactly("ORDER_CREATED","ORDER_CLOSED","REFUND_REQUESTED","PAYMENT_REFUNDED");
        conservation(voucher);
    }

    @Test void unsignedCallbackCannotPayAndMissingCallbackIsRecoveredFromGateway() {
        long voucher=voucher(2),order=buy(voucher,buyer);
        String payment=payment(order,buyer);
        assertThat(call(HttpMethod.POST,"/payments/callback",Map.of("paymentNo",payment,"tradeNo","fake","amount",500),null)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(repository.order(order).status()).isEqualTo(CouponTradeRepository.UNPAID);
        gateway.capture(repository.payment(payment));
        orders.reconcilePayment(payment);
        assertThat(repository.order(order).status()).isEqualTo(CouponTradeRepository.PAID);
        conservation(voucher);
    }

    @Test void concurrentPaymentAndCloseHaveExactlyOneWinnerAndResolveMoney() throws Exception {
        long voucher=voucher(2),order=buy(voucher,buyer);
        String payment=payment(order,buyer);
        var receipt=gateway.capture(repository.payment(payment));
        var start=new CountDownLatch(1);
        try(var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var confirm=threads.submit(()->{
                start.await();
                orders.notification(new CouponOrderService.PaymentNotification(payment,receipt.tradeNo(),receipt.amount()));
                return null;
            });
            var close=threads.submit(()->{
                start.await();
                try { as(buyer,()->orders.close(order)); }
                catch(TradeException e) { assertThat(e.getHttpStatus()).isEqualTo(409); }
                return null;
            });
            start.countDown();confirm.get(10,TimeUnit.SECONDS);close.get(10,TimeUnit.SECONDS);
        }
        int state=repository.order(order).status();
        assertThat(state).isIn(CouponTradeRepository.PAID,CouponTradeRepository.CLOSED);
        worker.refund();
        assertThat(repository.payment(payment).state()).isEqualTo(state==CouponTradeRepository.PAID?"SUCCEEDED":"REFUNDED");
        conservation(voucher);
    }

    @Test void concurrentRedemptionProducesOneAuditRecordAndOneEvent() throws Exception {
        long voucher=voucher(2),order=buy(voucher,buyer);
        String payment=payment(order,buyer);
        Map paid=data(call(HttpMethod.POST,"/payments/"+payment+"/simulate",null,buyer));
        String code=(String)paid.get("redeemCode");
        var start=new CountDownLatch(1);
        try(var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=new ArrayList<Future<?>>();
            for(int i=0;i<20;i++) futures.add(threads.submit(()->{
                start.await();as(owner,()->orders.redeem(1,code));return null;
            }));
            start.countDown();for(var future:futures) future.get(15,TimeUnit.SECONDS);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM coupon_redemption WHERE order_id=?",Integer.class,order)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM seckill_order_outbox WHERE order_id=? AND event_type='ORDER_USED'",Integer.class,order)).isEqualTo(1);
        conservation(voucher);
    }

    @Test void refundAckLossRetriesSameProviderOperationWithoutDoubleRefund() {
        long voucher=voucher(1),order=buy(voucher,buyer);
        String payment=payment(order,buyer);
        var receipt=gateway.capture(repository.payment(payment));
        as(buyer,()->orders.close(order));
        orders.notification(new CouponOrderService.PaymentNotification(payment,receipt.tradeNo(),receipt.amount()));
        var refund=repository.dueRefunds(100).stream().filter(r->r.orderId()==order).findFirst().orElseThrow();
        var delivery=repository.claimRefund(refund,30);
        gateway.refund(delivery.paymentNo(),delivery.refundNo(),delivery.amount());
        // Process dies before local ACK; expire only this test's lease and recover.
        jdbc.update("UPDATE coupon_refund SET next_at=NOW(3) WHERE refund_no=?",delivery.refundNo());
        worker.refund();
        assertThat(repository.payment(payment).state()).isEqualTo("REFUNDED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mock_payment_ledger WHERE payment_no=? AND state='REFUNDED'",Integer.class,payment)).isEqualTo(1);
        conservation(voucher);
    }
    @Test void demoScriptRunsEntireHttpLifecycle() throws Exception {
        var process=new ProcessBuilder("python3","scripts/demo-coupon-flow.py").redirectErrorStream(true);
        process.environment().put("HMDP_DEMO_BASE_URL","http://127.0.0.1:"+port);
        process.environment().put("HMDP_DEMO_MERCHANT_TOKEN",headers(owner).getFirst(HttpHeaders.AUTHORIZATION));
        process.environment().put("HMDP_DEMO_BUYER_TOKEN",headers(buyer).getFirst(HttpHeaders.AUTHORIZATION));
        process.environment().put("HMDP_DEMO_SHOP_ID","1");
        var child=process.start();
        try {
            assertThat(child.waitFor(30,TimeUnit.SECONDS)).isTrue();
            String output=new String(child.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            assertThat(child.exitValue()).as(output).isZero();
            Map result=mapper.readValue(output,Map.class);
            assertThat(result.get("verified")).isEqualTo(true);
            conservation(Long.parseLong((String)result.get("voucherId")));
        } finally { if(child.isAlive()) child.destroyForcibly(); }
    }

    @Test void signedAmountMismatchDoesNotChangeOrderAndValidProviderFactStillRecovers() throws Exception {
        long voucher=voucher(2),order=buy(voucher,buyer);
        String payment=payment(order,buyer);
        var receipt=gateway.capture(repository.payment(payment));
        String body=mapper.writeValueAsString(new CouponOrderService.PaymentNotification(payment,receipt.tradeNo(),999));
        long time=Instant.now().getEpochSecond();var h=headers(null);
        h.set("X-Payment-Timestamp",Long.toString(time));h.set("X-Payment-Signature",signatures.sign(body,time));
        var result=http.exchange("/payments/callback",HttpMethod.POST,new HttpEntity<>(body,h),Map.class);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(repository.order(order).status()).isEqualTo(CouponTradeRepository.UNPAID);
        orders.reconcilePayment(payment);
        assertThat(repository.order(order).status()).isEqualTo(CouponTradeRepository.PAID);
        conservation(voucher);
    }

    @Test void newCatalogChangeCannotBeAcknowledgedByAnOldLease() {
        catalogTasks.request("shop",1);
        var candidate=catalogTasks.due().stream().filter(t->t.name().equals("shop")&&t.id()==1).findFirst().orElseThrow();
        var old=catalogTasks.claim(candidate);
        catalogTasks.request("shop",1);
        catalogTasks.complete(old);
        assertThat(jdbc.queryForObject("SELECT pending FROM catalog_cache_task WHERE cache_name='shop' AND cache_id=1",Integer.class)).isEqualTo(1);
        catalogWorker.sync();
        assertThat(jdbc.queryForObject("SELECT pending FROM catalog_cache_task WHERE cache_name='shop' AND cache_id=1",Integer.class)).isZero();
    }

    @Test void staffCanRedeemButCannotManageMerchantCatalog() {
        jdbc.update("UPDATE merchant_shop_member SET role='STAFF' WHERE user_id=? AND shop_id=1",owner);
        assertThat(call(HttpMethod.PUT,"/shop",Map.of("id",1,"name","forbidden"),owner).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        jdbc.update("UPDATE merchant_shop_member SET role='OWNER' WHERE user_id=? AND shop_id=1",owner);
        long voucher=voucher(1),order=buy(voucher,buyer);String payment=payment(order,buyer);
        Map paid=data(call(HttpMethod.POST,"/payments/"+payment+"/simulate",null,buyer));
        jdbc.update("UPDATE merchant_shop_member SET role='STAFF' WHERE user_id=? AND shop_id=1",owner);
        assertThat(data(call(HttpMethod.POST,"/merchant/shops/1/redemptions",Map.of("code",paid.get("redeemCode")),owner)).get("status")).isEqualTo("USED");
        conservation(voucher);
    }

    @Test void fortyConcurrentColdCacheReadsExecuteOneActualMysqlQuery() throws Exception {
        String prefix="cache:shop:http-test:"+UUID.randomUUID()+":";
        var count=new java.util.concurrent.atomic.AtomicInteger();
        var start=new CountDownLatch(1);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=new ArrayList<Future<com.hmdp.entity.Shop>>();
            for(int i=0;i<40;i++) futures.add(executor.submit(()->{
                start.await();
                return cacheClient.queryWithMutex(prefix,1L,com.hmdp.entity.Shop.class,id->{
                    count.incrementAndGet();
                    return jdbc.queryForObject("SELECT id,name FROM tb_shop WHERE id=?",(rs,n)->
                            new com.hmdp.entity.Shop().setId(rs.getLong(1)).setName(rs.getString(2)),id);
                },1L,TimeUnit.MINUTES);
            }));
            start.countDown();
            for(var future:futures) assertThat(future.get(5,TimeUnit.SECONDS).getId()).isEqualTo(1L);
        }
        assertThat(count.get()).isEqualTo(1);
    }

    @Test void unpaidAndExpiredCouponsCannotBeRedeemed() {
        long voucher=voucher(2),order=buy(voucher,buyer);
        String code=repository.order(order).redeemCode();
        assertThat(call(HttpMethod.POST,"/merchant/shops/1/redemptions",Map.of("code",code),owner).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        String payment=payment(order,buyer);
        data(call(HttpMethod.POST,"/payments/"+payment+"/simulate",null,buyer));
        jdbc.update("UPDATE tb_voucher_order SET use_end_time=TIMESTAMPADD(SECOND,-1,NOW(3)) WHERE id=?",order);
        assertThat(call(HttpMethod.POST,"/merchant/shops/1/redemptions",Map.of("code",code),owner).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM coupon_redemption WHERE order_id=?",Integer.class,order)).isZero();
        conservation(voucher);
    }

    @Test void mockPaymentSwitchPreventsProviderMutation() {
        long voucher=voucher(1),order=buy(voucher,buyer);
        String payment=payment(order,buyer);
        tradeProperties.setMockPaymentEnabled(false);
        try {
            assertThat(call(HttpMethod.POST,"/payments/"+payment+"/simulate",null,buyer).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mock_payment_ledger WHERE payment_no=?",Integer.class,payment)).isZero();
        } finally { tradeProperties.setMockPaymentEnabled(true); }
        conservation(voucher);
    }

}

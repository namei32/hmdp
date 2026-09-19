package com.hmdp.purchase;

import com.hmdp.dto.UserDTO;
import com.hmdp.utils.UserHolder;
import org.junit.jupiter.api.*;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PurchaseApplicationTest {
    PurchaseKafkaHealth health;
    PurchaseRequestRepository requests;
    ReservationCoordinator coordinator;
    ReservationCache cache;
    ReservationWorker worker;
    PurchaseProcessor processor;
    PurchaseFailures failures;
    PurchaseApplication app;
    String id;
    @BeforeEach void setup() {
        health=mock(PurchaseKafkaHealth.class);requests=mock(PurchaseRequestRepository.class);
        coordinator=mock(ReservationCoordinator.class);cache=mock(ReservationCache.class);
        worker=mock(ReservationWorker.class);processor=mock(PurchaseProcessor.class);failures=mock(PurchaseFailures.class);
        var properties=new PurchaseProperties();properties.setSendTimeoutMillis(20);
        app=new PurchaseApplication(health,requests,coordinator,cache,worker,processor,failures,properties);
        var user=new UserDTO();user.setId(10L);UserHolder.saveUser(user);id=UUID.randomUUID().toString();
        when(health.ready()).thenReturn(true);when(coordinator.prepare(20)).thenReturn(2L);
        when(cache.reserve(20,2,10,id)).thenReturn(new ReservationCache.Admission("RESERVED",
                new PurchaseMessage(2,id,10,20,System.currentTimeMillis(),2)));
    }
    @AfterEach void clear() { UserHolder.removeUser(); }
    @Test void acceptedOnlyAfterBrokerAcknowledgementWithoutSynchronousOrderCreation() {
        when(worker.send(any())).thenReturn(CompletableFuture.completedFuture(true));
        assertThat(((PurchaseResult)app.place(20L,id).getData()).status()).isEqualTo("ACCEPTED");
        verifyNoInteractions(processor);
    }
    @Test void unknownOnSendTimeoutKeepsReservation() {
        when(worker.send(any())).thenReturn(new CompletableFuture<>());
        assertThat(((PurchaseResult)app.place(20L,id).getData()).status()).isEqualTo("UNKNOWN");
        verifyNoInteractions(processor);verify(cache,never()).apply(anyLong(),anyLong(),anyLong(),anyString(),anyBoolean(),anyString(),anyLong());
    }
    @Test void terminalResultWorksWhileRedisAndKafkaAreOffline() {
        when(requests.find(10,id)).thenReturn(new PurchaseRequestRepository.Request(id,10,20,"SUCCEEDED",99L,null));
        assertThat(((PurchaseResult)app.place(20L,id).getData()).orderId()).isEqualTo("99");
        verifyNoInteractions(cache,worker,health,coordinator);
    }
    @Test void backlogRejectsBeforeReservation() {
        when(health.ready()).thenReturn(false);
        assertThat(app.place(20L,id).getSuccess()).isFalse();verifyNoInteractions(cache,worker);
    }
    @Test void redisFailureDoesNotPublish() {
        when(cache.reserve(20,2,10,id)).thenThrow(new IllegalStateException("offline"));
        assertThat(app.place(20L,id).getSuccess()).isFalse();verifyNoInteractions(worker);
    }
    @Test void queryIsUserScopedAndDltIsNotBusinessRejection() {
        when(failures.needsReview(10,id)).thenReturn(true);
        assertThat(((PurchaseResult)app.result(id).getData()).status()).isEqualTo("REVIEW");verify(requests).find(10,id);
    }
    @Test void requestIdentityCannotChangeVoucher() {
        when(requests.find(10,id)).thenReturn(new PurchaseRequestRepository.Request(id,10,21,"SUCCEEDED",99L,null));
        assertThat(app.place(20L,id).getSuccess()).isFalse();verifyNoInteractions(cache,worker);
    }
    @Test void duplicateBuyerIsFilteredBeforeKafka() {
        when(cache.reserve(20,2,10,id)).thenReturn(new ReservationCache.Admission("DUPLICATE",null));
        assertThat(app.place(20L,id).getSuccess()).isFalse();verifyNoInteractions(worker);
    }
    @Test void uncertainSendDoesNotReturnAccepted() {
        when(worker.send(any())).thenReturn(CompletableFuture.completedFuture(false));
        assertThat(((PurchaseResult)app.place(20L,id).getData()).status()).isEqualTo("UNKNOWN");
    }
}

package com.hmdp.seckill;

import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.hmdp.seckill.SeckillOrderRepository.Purchase;

@Service
public class SeckillOrderTransaction {
    public static class Unavailable extends RuntimeException {}

    private final SeckillOrderRepository repository;
    private final TransactionTemplate transaction;

    public SeckillOrderTransaction(SeckillOrderRepository repository, PlatformTransactionManager manager,
                                   SeckillOrderProperties properties) {
        this.repository = repository;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(Math.max(1, properties.getTransactionTimeoutSeconds()));
    }

    public Purchase confirm(Purchase requested) {
        for (int attempt = 0; ; attempt++) {
            try {
                return transaction.execute(status -> {
                    repository.insertOrder(requested);
                    if (!repository.decrement(requested.voucherId())) throw new Unavailable();
                    repository.enqueue(requested);
                    return requested;
                });
            } catch (DuplicateKeyException conflict) {
                // The entire transaction has rolled back. Read outside its old snapshot.
                // An unrelated primary-key/event conflict must never be reported as this user's success.
                Purchase existing = repository.userPurchase(requested.userId(), requested.voucherId());
                if (existing == null) throw conflict;
                return existing;
            } catch (PessimisticLockingFailureException retryable) {
                if (attempt >= 1) throw retryable;
            }
        }
    }
}

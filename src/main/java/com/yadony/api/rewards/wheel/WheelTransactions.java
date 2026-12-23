package com.yadony.api.rewards.wheel;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Écritures de la roue après un fait métier : toujours dans leur propre transaction, jamais longtemps. */
@Component
class WheelTransactions {

    /** Une ligne verrouillée ailleurs ne retient jamais longtemps la requête qui a accepté, livré ou annulé. */
    static final int TIMEOUT_SECONDS = 10;
    private static final int MAX_ATTEMPTS = 6;
    /** Entre deux essais, le temps que la transaction qui attendait se réveille et passe. */
    private static final long YIELD_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    /** PostgreSQL : verrou non obtenu dans le délai, interblocage. */
    private static final Set<String> LOCK_NOT_OBTAINED = Set.of("55P03", "40P01");

    private final TransactionTemplate newTransaction;

    WheelTransactions(PlatformTransactionManager transactionManager) {
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.newTransaction.setTimeout(TIMEOUT_SECONDS);
    }

    void run(Runnable work) {
        newTransaction.executeWithoutResult(tx -> work.run());
    }

    /**
     * Un verrou trop long à venir ({@link WheelParcels#lock}) ou un interblocage relâche tout et recommence, après une
     * courte pause : sans elle, la roue peut reprendre le colis avant le réveil de celui qui l'attend, et lui imposer
     * une seconde attente entière.
     */
    void runRetrying(Runnable work) {
        for (int attempt = 1; ; attempt++) {
            try {
                run(work);
                return;
            } catch (RuntimeException e) {
                if (attempt == MAX_ATTEMPTS || !lockNotObtained(e)) {
                    throw e;
                }
                LockSupport.parkNanos(YIELD_NANOS);
            }
        }
    }

    private static boolean lockNotObtained(RuntimeException e) {
        return NestedExceptionUtils.getMostSpecificCause(e) instanceof SQLException sql
                && LOCK_NOT_OBTAINED.contains(String.valueOf(sql.getSQLState()));
    }
}

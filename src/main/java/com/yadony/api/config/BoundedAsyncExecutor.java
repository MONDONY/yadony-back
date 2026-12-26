package com.yadony.api.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pool borné qui ne perd aucune tâche.
 *
 * <p><b>File pleine.</b> La tâche part sur un fil temporaire. Ni refus (une notification ou un
 * remboursement disparaîtrait), ni {@code CallerRunsPolicy} : un écouteur {@code AFTER_COMMIT} est
 * soumis par un fil dont la transaction, déjà validée, est encore attachée. Un service en
 * {@code REQUIRED} exécuté là s'y rattacherait et ses écritures seraient perdues sans erreur.
 *
 * <p><b>Arrêt.</b> {@link #stop()} attend, au plus {@code drainTimeout}, que toutes les tâches soient
 * finies, y compris celles qu'elles lancent. L'attente a lieu en phase 0 du cycle de vie : après
 * l'arrêt du serveur web (plus de nouvelle requête) et avant la destruction des beans (la base et les
 * clients réseau répondent encore). Le pool accepte des tâches jusqu'à sa destruction.
 */
class BoundedAsyncExecutor extends ThreadPoolTaskExecutor {

    private static final Logger log = LoggerFactory.getLogger(BoundedAsyncExecutor.class);
    private static final long OVERFLOW_LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
    private static final long DRAIN_POLL_MILLIS = 20;

    private final Duration drainTimeout;
    /** Tâches soumises et pas encore finies, fils temporaires compris. */
    private final AtomicInteger pending = new AtomicInteger();
    private final AtomicLong overflowed = new AtomicLong();
    private final AtomicLong lastOverflowLog = new AtomicLong(System.nanoTime() - OVERFLOW_LOG_INTERVAL_NANOS);

    BoundedAsyncExecutor(int threads, int queueCapacity, Duration drainTimeout, TaskDecorator decorator) {
        this.drainTimeout = drainTimeout;
        // Même valeur pour les deux : un ThreadPoolExecutor ne dépasse corePoolSize qu'une fois la file pleine.
        setCorePoolSize(threads);
        setMaxPoolSize(threads);
        setAllowCoreThreadTimeOut(true);
        setQueueCapacity(queueCapacity);
        setThreadNamePrefix("async-");
        setTaskDecorator(task -> tracked(decorator.decorate(task)));
        setRejectedExecutionHandler((task, pool) -> runOnTemporaryThread(task));
        setWaitForTasksToCompleteOnShutdown(true);
        setPhase(0);
    }

    private Runnable tracked(Runnable task) {
        pending.incrementAndGet();
        return () -> {
            try {
                task.run();
            } finally {
                pending.decrementAndGet();
            }
        };
    }

    private void runOnTemporaryThread(Runnable task) {
        long count = overflowed.incrementAndGet();
        long now = System.nanoTime();
        long last = lastOverflowLog.get();
        if (now - last >= OVERFLOW_LOG_INTERVAL_NANOS && lastOverflowLog.compareAndSet(last, now)) {
            log.error("Pool @Async débordé : {} tâche(s) sur fil temporaire depuis le démarrage, {} en cours ou en "
                    + "attente. Un service externe répond sans doute très lentement.", count, pending.get());
        }
        new Thread(task, "async-overflow-" + count).start();
    }

    @Override
    public void stop() {
        long deadline = System.nanoTime() + drainTimeout.toNanos();
        while (pending.get() > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(DRAIN_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int left = pending.get();
        if (left > 0) {
            log.error("Arrêt : {} tâche(s) @Async non terminée(s) après {} s", left, drainTimeout.toSeconds());
        }
    }

    @Override
    public void stop(Runnable callback) {
        try {
            stop();
        } finally {
            callback.run();
        }
    }
}

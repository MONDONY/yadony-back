package com.yadony.api.config;

import com.yadony.api.common.supervision.ExchangeTaskDecorator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.AsyncConfigurer;

import java.time.Duration;
import java.util.concurrent.Executor;

/**
 * Exécuteur des {@code @Async} sans qualifieur : notifications, e-mails, messagerie, et les paiements
 * qui suivent un événement (capture, virement, remboursement).
 *
 * <p>Spring Boot ne fournit pas ici son {@code applicationTaskExecutor} : il s'efface dès qu'un autre
 * {@code Executor} est déclaré ({@code broadcastExecutor}, {@code dac7Executor}). Sans cette classe,
 * Spring se rabat sur un fil par tâche, sans limite.
 *
 * <p><b>8 fils.</b> Une tâche peut tenir deux connexions JDBC (transaction de l'écouteur, puis
 * {@code REQUIRES_NEW} d'un service) : 16 sur les 20 de Hikari, il en reste pour les requêtes.
 *
 * <p><b>File de 10 000.</b> Une rafale attend son tour ; au-delà, voir {@link BoundedAsyncExecutor}.
 *
 * <p>Tout appel réseau fait dans un {@code @Async} doit avoir un délai : 8 appels sans réponse
 * arrêteraient toutes les notifications. File mesurée par {@code executor_queued_tasks{name="asyncExecutor"}}.
 */
@Configuration
public class AsyncConfig implements AsyncConfigurer {

    public static final String EXECUTOR = "asyncExecutor";

    private static final int THREADS = 8;
    private static final int QUEUE_CAPACITY = 10_000;
    /** Avec les 30 s laissées aux requêtes web, doit tenir dans {@code stop_grace_period} (compose). */
    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(30);

    @Bean(EXECUTOR)
    BoundedAsyncExecutor asyncExecutor() {
        return new BoundedAsyncExecutor(THREADS, QUEUE_CAPACITY, DRAIN_TIMEOUT, new ExchangeTaskDecorator());
    }

    @Override
    public Executor getAsyncExecutor() {
        return asyncExecutor();
    }
}

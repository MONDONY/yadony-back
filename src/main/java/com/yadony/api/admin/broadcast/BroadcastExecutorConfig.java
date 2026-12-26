package com.yadony.api.admin.broadcast;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * Executeur dedie au broadcast, volontairement etroit.
 *
 * <p>⚠️ Les {@code @Async} sans qualifieur, dont les listeners de {@code NotificationDispatcher},
 * passent par le pool de {@code AsyncConfig}. Spring Boot ne cree pas ici son
 * {@code applicationTaskExecutor} : declarer cet executeur suffit a l'en empecher. Tout point
 * d'entree de broadcast DOIT donc porter le qualifieur explicite {@code @Async("broadcastExecutor")},
 * sans quoi un envoi de masse partagerait la file des notifications transactionnelles et les
 * retarderait.
 *
 * <p>Un seul thread : un broadcast doit rester une trainee de fond, jamais une rafale qui
 * concurrence le trafic applicatif. File courte + {@code CallerRunsPolicy} : au-dela de
 * 20 broadcasts en attente, l'appelant execute lui-meme — la requete admin ralentit,
 * ce qui est un signal visible, plutot qu'une file qui gonfle en silence.
 */
@Configuration
public class BroadcastExecutorConfig {

    @Bean("broadcastExecutor")
    public ThreadPoolTaskExecutor broadcastExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("broadcast-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }
}

package com.yadony.api.config;

import com.yadony.api.common.supervision.ExchangeTaskDecorator;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.annotation.AsyncConfigurer;

import java.util.concurrent.Executor;

/**
 * Exécuteur des {@code @Async} sans qualifieur : le même qu'avant, un fil par tâche, auquel on
 * ajoute la transmission de l'échange en cours (page « En direct »).
 *
 * <p>Spring Boot ne fournit pas ici son {@code applicationTaskExecutor} : il s'efface dès qu'un
 * autre {@code Executor} est déclaré ({@code broadcastExecutor}, {@code dac7Executor}), et Spring
 * se rabat alors sur un {@link SimpleAsyncTaskExecutor}. On garde volontairement ce comportement :
 * passer à un nombre de fils borné change le rythme des notifications et se décide à part.
 */
@Configuration
public class AsyncConfig implements AsyncConfigurer {

    private final SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor();

    public AsyncConfig() {
        executor.setTaskDecorator(new ExchangeTaskDecorator());
    }

    @Override
    public Executor getAsyncExecutor() {
        return executor;
    }
}

package com.yadony.api.config;

import com.yadony.api.admin.broadcast.BroadcastExecutorConfig;
import com.yadony.api.common.RequestCorrelationFilter;
import com.yadony.api.dac7.Dac7ExecutorConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.task.TaskExecutorMetricsAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableAsync;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("AsyncConfig : câblage du pool des @Async sans qualifieur")
@Timeout(60)
class AsyncConfigTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TaskExecutionAutoConfiguration.class,
                    MetricsAutoConfiguration.class, TaskExecutorMetricsAutoConfiguration.class))
            .withUserConfiguration(AsyncConfig.class, BroadcastExecutorConfig.class, Dac7ExecutorConfig.class,
                    Beans.class);

    @AfterEach
    void clear() {
        MDC.clear();
    }

    @Test
    @DisplayName("8 fils, file de 10 000, et un @Async sans qualifieur y passe avec son numéro de requête")
    void unqualifiedAsyncUsesTheBoundedPool() {
        context.run(ctx -> {
            BoundedAsyncExecutor pool = ctx.getBean(BoundedAsyncExecutor.class);
            assertThat(pool.getMaxPoolSize()).isEqualTo(8);
            assertThat(pool.getCorePoolSize()).isEqualTo(8);
            assertThat(pool.getQueueCapacity()).isEqualTo(10_000);

            MDC.put(RequestCorrelationFilter.MDC_KEY, "req-7");
            Worker worker = ctx.getBean(Worker.class);
            worker.record();
            assertThat(worker.awaitRecord()).isTrue();
            assertThat(worker.seen()).singleElement().asString().startsWith("async-").endsWith("|req-7");
        });
    }

    @Test
    @DisplayName("la file est mesurée")
    void queueIsMeasured() {
        context.run(ctx -> {
            MeterRegistry meters = ctx.getBean(MeterRegistry.class);
            assertThat(meters.get("executor.queued").tag("name", AsyncConfig.EXECUTOR).gauge().value()).isZero();
            assertThat(meters.get("executor.active").tag("name", AsyncConfig.EXECUTOR).gauge()).isNotNull();
        });
    }

    @Test
    @DisplayName("à la fermeture, les tâches en attente finissent avant que la base se ferme")
    void pendingTasksFinishBeforeOtherBeansClose() {
        Queue<String> journal = new ConcurrentLinkedQueue<>();
        context.run(ctx -> {
            Worker worker = ctx.getBean(Worker.class);
            ctx.getBean(FakeDatabase.class).journal = journal;
            for (int i = 0; i < 40; i++) {
                worker.slow(journal);
            }
        });

        assertThat(journal).hasSize(41);
        assertThat(journal.stream().skip(40)).containsExactly("base fermée");
    }

    @Test
    @DisplayName("Docker laisse au back le temps de finir : 30 s de requêtes, 30 s de tâches, une marge")
    void composeLeavesTimeToDrain() throws Exception {
        for (String file : new String[] {"docker-compose.prod.yml", "docker-compose.staging.yml"}) {
            String api = Files.readString(Path.of(file)).split("container_name: yadony_api\n")[1].split("\n\n")[0];
            assertThat(api).as(file).contains("stop_grace_period: 75s");
        }
    }

    @Configuration
    @EnableAsync
    static class Beans {

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        Worker worker() {
            return new Worker();
        }

        /** Déclaré en dernier, donc détruit en premier : le cas le plus défavorable pour une tâche en attente. */
        @Bean
        FakeDatabase fakeDatabase() {
            return new FakeDatabase();
        }
    }

    static class FakeDatabase implements DisposableBean {
        volatile Queue<String> journal = new ConcurrentLinkedQueue<>();

        @Override
        public void destroy() {
            journal.add("base fermée");
        }
    }

    /** Lu par des méthodes, pas par ses champs : le bean injecté est un proxy, dont les champs sont vides. */
    static class Worker {
        private final Queue<String> seen = new ConcurrentLinkedQueue<>();
        private final CountDownLatch recorded = new CountDownLatch(1);

        public boolean awaitRecord() throws InterruptedException {
            return recorded.await(5, TimeUnit.SECONDS);
        }

        public Queue<String> seen() {
            return seen;
        }

        @Async
        public void record() {
            seen.add(Thread.currentThread().getName() + "|" + MDC.get(RequestCorrelationFilter.MDC_KEY));
            recorded.countDown();
        }

        @Async
        public void slow(Queue<String> journal) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            journal.add("tâche");
        }
    }
}

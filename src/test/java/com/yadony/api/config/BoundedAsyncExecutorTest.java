package com.yadony.api.config;

import com.yadony.api.common.RequestCorrelationFilter;
import com.yadony.api.common.supervision.ExchangeTaskDecorator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.MDC;

import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("BoundedAsyncExecutor : pool borné des @Async sans qualifieur")
@Timeout(30)
class BoundedAsyncExecutorTest {

    private BoundedAsyncExecutor executor;

    @AfterEach
    void close() {
        MDC.clear();
        if (executor != null) {
            executor.shutdown();
        }
    }

    private BoundedAsyncExecutor pool(int threads, int queue, Duration drain) {
        executor = new BoundedAsyncExecutor(threads, queue, drain, new ExchangeTaskDecorator());
        executor.initialize();
        return executor;
    }

    @Test
    @DisplayName("jamais plus de tâches en même temps que de fils, et toutes passent")
    void neverRunsMoreThanTheLimit() throws Exception {
        pool(8, 1_000, Duration.ofSeconds(5));
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch eightStarted = new CountDownLatch(8);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(200);

        for (int i = 0; i < 200; i++) {
            executor.execute(() -> {
                peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                eightStarted.countDown();
                await(release);
                running.decrementAndGet();
                done.countDown();
            });
        }

        assertThat(eightStarted.await(5, TimeUnit.SECONDS)).as("les 8 fils servent").isTrue();
        assertThat(executor.getQueueSize()).isEqualTo(192);
        release.countDown();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(peak).hasValue(8);
    }

    @Test
    @DisplayName("file pleine : chaque tâche s'exécute une fois, jamais sur le fil appelant, décorateur actif")
    void fullQueueLosesNothing() throws Exception {
        pool(2, 3, Duration.ofSeconds(5));
        MDC.put(RequestCorrelationFilter.MDC_KEY, "req-42");
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(20);
        Queue<Integer> executed = new ConcurrentLinkedQueue<>();
        Queue<String> requestIds = new ConcurrentLinkedQueue<>();
        Queue<String> threads = new ConcurrentLinkedQueue<>();

        for (int i = 0; i < 20; i++) {
            int task = i;
            executor.execute(() -> {
                await(release);
                executed.add(task);
                requestIds.add(String.valueOf(MDC.get(RequestCorrelationFilter.MDC_KEY)));
                threads.add(Thread.currentThread().getName());
                done.countDown();
            });
        }
        release.countDown();

        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(executed).containsExactlyInAnyOrderElementsOf(IntStream.range(0, 20).boxed().toList());
        assertThat(requestIds).hasSize(20).containsOnly("req-42");
        assertThat(threads).doesNotContain(Thread.currentThread().getName());
        assertThat(threads.stream().filter(name -> name.startsWith("async-overflow-"))).hasSize(15);
    }

    @Test
    @DisplayName("un fil réutilisé ne garde pas le numéro de requête de la tâche précédente")
    void reusedThreadKeepsNothing() throws Exception {
        pool(1, 10, Duration.ofSeconds(5));
        MDC.put(RequestCorrelationFilter.MDC_KEY, "req-1");
        executor.submit(() -> { }).get(5, TimeUnit.SECONDS);
        MDC.clear();

        assertThat(executor.submit(() -> MDC.get(RequestCorrelationFilter.MDC_KEY)).get(5, TimeUnit.SECONDS)).isNull();
    }

    @Test
    @DisplayName("tous les fils occupés par des tâches qui en lancent d'autres : pas d'interblocage")
    void nestedTasksDoNotDeadlock() throws Exception {
        pool(8, 5, Duration.ofSeconds(5));
        CountDownLatch allBusy = new CountDownLatch(8);
        CountDownLatch children = new CountDownLatch(8 * 20);

        for (int i = 0; i < 8; i++) {
            executor.execute(() -> {
                allBusy.countDown();
                await(allBusy);
                for (int child = 0; child < 20; child++) {
                    executor.execute(children::countDown);
                }
            });
        }

        assertThat(children.await(10, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @DisplayName("arrêt : attend les tâches en file et celles qu'elles lancent")
    void stopDrainsQueuedAndNestedTasks() {
        pool(2, 100, Duration.ofSeconds(10));
        AtomicInteger finished = new AtomicInteger();
        for (int i = 0; i < 10; i++) {
            executor.execute(() -> {
                pause(30);
                executor.execute(() -> {
                    pause(30);
                    finished.incrementAndGet();
                });
                finished.incrementAndGet();
            });
        }
        AtomicBoolean called = new AtomicBoolean();

        executor.stop(() -> called.set(true));

        assertThat(finished).hasValue(20);
        assertThat(called).isTrue();
    }

    @Test
    @DisplayName("arrêt : une tâche bloquée ne retient pas le redéploiement au-delà du délai")
    void stopGivesUpAfterTheDelay() {
        pool(1, 10, Duration.ofMillis(200));
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> await(release));
        long start = System.nanoTime();

        executor.stop();

        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .isBetween(Duration.ofMillis(150), Duration.ofSeconds(5));
        release.countDown();
    }

    @Test
    @DisplayName("une tâche en erreur ne fausse pas le décompte de l'arrêt")
    void failingTaskIsStillCounted() {
        pool(1, 10, Duration.ofSeconds(20));
        for (int i : List.of(1, 2, 3)) {
            executor.submit(() -> {
                throw new IllegalStateException("tâche " + i);
            });
        }
        long start = System.nanoTime();

        executor.stop();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

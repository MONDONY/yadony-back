package com.yadony.api.common.supervision;

import com.yadony.api.common.RequestCorrelationFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ExchangeTraceTest {

    @BeforeEach
    @AfterEach
    void reset() {
        ExchangeTrace.reset();
        ServiceCalls.reset();
        MDC.clear();
    }

    private static ExchangeView last() {
        return ExchangeTrace.changedSince(0, true).get(0);
    }

    private static void run(Runnable task) throws InterruptedException {
        Thread thread = new Thread(task);
        thread.start();
        thread.join();
    }

    @Test
    @DisplayName("hors requête, observer est sans effet")
    void nothingOutsideARequest() {
        ExchangeTrace.actor(ExchangeOrigin.SERVER);
        ExchangeTrace.step(ObservedService.STRIPE, 5, null);
        ExchangeTrace.countSql();
        ExchangeTrace.finish("GET", "/x", 200, 5);
        assertThat(ExchangeTrace.changedSince(0, true)).isEmpty();
        Runnable task = () -> { };
        assertThat(ExchangeTrace.carry(task)).isSameAs(task);
        assertThat(new ExchangeTaskDecorator().decorate(task)).isSameAs(task);
    }

    @Test
    @DisplayName("le serveur et la fonction Firebase ne sont pas des étapes, les vérifications non plus")
    void whatIsNotAStep() {
        ExchangeTrace.begin("req", "Dart/3.9");
        ServiceCalls.success(ObservedService.SERVER, 5);
        ServiceCalls.success(ObservedService.MESSAGE_FUNCTION, 5);
        ServiceCalls.runProbe(new ServiceProbe() {
            @Override
            public ObservedService service() {
                return ObservedService.STRIPE;
            }

            @Override
            public void check() {
                ServiceCalls.success(ObservedService.STRIPE, 5);
            }
        });
        ServiceCalls.failure(ObservedService.EMAIL, 5, "a b");
        ExchangeTrace.finish("GET", "/x", 200, 5);
        assertThat(last().steps()).singleElement().satisfies(s -> assertThat(s.code()).isEqualTo("a_b"));
    }

    @Test
    @DisplayName("un traitement différé rejoint son échange, puis rend le fil propre")
    void deferredWorkJoinsItsExchange() throws Exception {
        MDC.put(RequestCorrelationFilter.MDC_KEY, "req-1");
        ExchangeTrace.begin("req-1", "Dart/3.9");
        AtomicReference<String> seen = new AtomicReference<>();
        Runnable deferred = new ExchangeTaskDecorator().decorate(() -> {
            seen.set(MDC.get(RequestCorrelationFilter.MDC_KEY));
            ServiceCalls.success(ObservedService.NOTIFICATIONS, 5);
        });
        ExchangeTrace.finish("POST", "/announcements", 201, 20);
        ExchangeTrace.clear();

        AtomicReference<String> after = new AtomicReference<>("?");
        run(() -> {
            deferred.run();
            after.set(MDC.get(RequestCorrelationFilter.MDC_KEY));
            ServiceCalls.success(ObservedService.EMAIL, 5);
        });
        assertThat(seen.get()).isEqualTo("req-1");
        assertThat(after.get()).isNull();
        assertThat(last().steps()).extracting(ExchangeView.Step::service)
                .containsExactly(ObservedService.NOTIFICATIONS);
    }

    @Test
    @DisplayName("exécuté par le fil appelant (file pleine), le contexte de l'appelant est rendu")
    void callerRuns() {
        ExchangeTrace.begin("first", "Dart/3.9");
        MDC.put(RequestCorrelationFilter.MDC_KEY, "first");
        Runnable deferred = new ExchangeTaskDecorator().decorate(() -> { });
        ExchangeTrace.begin("second", "Dart/3.9");
        MDC.put(RequestCorrelationFilter.MDC_KEY, "second");
        deferred.run();
        ExchangeTrace.finish("GET", "/x", 200, 5);
        assertThat(last().requestId()).isEqualTo("second");
        assertThat(MDC.get(RequestCorrelationFilter.MDC_KEY)).isEqualTo("second");
    }

    @Test
    void callerFamilies() {
        assertThat(ExchangeTrace.caller("Dart/3.9 (dart:io)")).isEqualTo(ExchangeOrigin.APP);
        assertThat(ExchangeTrace.caller("Mozilla/5.0")).isEqualTo(ExchangeOrigin.WEB);
        assertThat(ExchangeTrace.caller("Go-http-client/2.0")).isEqualTo(ExchangeOrigin.OTHER);
        assertThat(ExchangeTrace.caller(null)).isEqualTo(ExchangeOrigin.OTHER);
    }

    /** Le profil de test remplace ce réglage par le sien : le vérifier dans le fichier livré. */
    @Test
    void sqlCounterIsWired() throws Exception {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource("src/main/resources/application.yml"));
        Properties properties = yaml.getObject();
        String inspector = properties.getProperty(
                "spring.jpa.properties.hibernate.session_factory.statement_inspector");
        assertThat(Class.forName(inspector)).isEqualTo(ExchangeSqlCounter.class);

        ExchangeTrace.begin("req", null);
        assertThat(new ExchangeSqlCounter().inspect("select 1")).isEqualTo("select 1");
        ExchangeTrace.finish("GET", "/x", 200, 5);
        assertThat(last().sqlCount()).isEqualTo(1);
    }
}

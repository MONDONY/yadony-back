package com.yadony.api.supervision.history;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.supervision.ExchangeKind;
import com.yadony.api.common.supervision.ExchangeSqlCounter;
import com.yadony.api.common.supervision.ExchangeTrace;
import com.yadony.api.common.supervision.ExchangeView;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCalls;
import com.yadony.api.supervision.dto.HistoryResponse;
import com.yadony.api.supervision.dto.UsageResponse;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Historique sur un vrai PostgreSQL : migrations à part, écriture, comptages, pages et nettoyage. */
class SupervisionHistoryIT {

    private static EmbeddedPostgres postgres;
    private static DataSource dataSource;

    private final Clock clock = mock(Clock.class);
    private JdbcTemplate jdbc;
    private SupervisionHistory history;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
        dataSource = postgres.getPostgresDatabase();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        postgres.close();
    }

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("DROP SCHEMA IF EXISTS supervision CASCADE");
        ExchangeTrace.reset();
        ServiceCalls.reset();
        ServiceCalls.takeCounts();
        ExchangeTrace.record(true);
        ServiceCalls.record(true);
        when(clock.instant()).thenAnswer(i -> Instant.now());
        history = open(dataSource);
    }

    @AfterEach
    void tearDown() {
        ExchangeTrace.reset();
        ServiceCalls.reset();
    }

    private SupervisionHistory open(DataSource source) {
        return new SupervisionHistory(new HistoryStore(source, new ObjectMapper()), clock, true);
    }

    private static void exchange(String method, String route, int status, Runnable work) {
        ExchangeTrace.begin("req", "Dart/3.9");
        work.run();
        ExchangeTrace.finish(method, route, status, 12);
        ExchangeTrace.clear();
    }

    private static Instant from() {
        return Instant.now().minus(Duration.ofHours(1));
    }

    private static Instant to() {
        return Instant.now().plus(Duration.ofMinutes(2));
    }

    private List<ExchangeView> read(ObservedService service, boolean everything, boolean failed) {
        return history.exchanges(from(), to(), service, everything, failed, false, null).exchanges();
    }

    @Test
    @DisplayName("12 SMS envoyés : Twilio affiche 12 appels, échecs et durée moyenne compris")
    void countsCalls() {
        for (int i = 0; i < 12; i++) {
            ServiceCalls.response(ObservedService.SMS, 100, i == 0 ? 500 : 201);
        }
        ServiceCalls.success(ObservedService.STRIPE, 40);
        new ExchangeSqlCounter().inspect("select 1");
        history.flush(Duration.ZERO);
        // Deuxième écriture dans la même minute : elle s'ajoute.
        ServiceCalls.success(ObservedService.STRIPE, 60);
        history.flush(Duration.ZERO);

        UsageResponse usage = history.usage(from(), to());
        assertThat(usage.available()).isTrue();
        assertThat(usage.since()).isNotNull();
        assertThat(usage.services()).extracting(UsageResponse.ServiceUsage::service)
                .containsExactly(ObservedService.SMS, ObservedService.STRIPE, ObservedService.DATABASE);
        UsageResponse.ServiceUsage sms = usage.services().get(0);
        assertThat(sms.calls()).isEqualTo(12);
        assertThat(sms.failures()).isEqualTo(1);
        assertThat(sms.averageMs()).isEqualTo(100);
        assertThat(sms.series().stream().mapToLong(Long::longValue).sum()).isEqualTo(12);
        assertThat(sms.series()).hasSizeLessThanOrEqualTo(SupervisionHistory.MAX_BUCKETS);
        assertThat(usage.services().get(1).averageMs()).isEqualTo(50);
        assertThat(usage.services().get(2).averageMs()).isNull();
    }

    @Test
    @DisplayName("une vérification de la page n'est pas une sollicitation")
    void probesAreNotCounted() {
        ServiceCalls.probeTimedOut(ObservedService.STRIPE, 12_000);
        history.flush(Duration.ZERO);
        assertThat(history.usage(from(), to()).services()).isEmpty();
    }

    @Test
    @DisplayName("échanges : actions par défaut, filtre par service, échecs seuls")
    void filters() {
        exchange("POST", "/bids/checkout", 200, () -> ServiceCalls.success(ObservedService.STRIPE, 30));
        exchange("POST", "/kyc/webhook/didit", 200, () -> { });
        exchange("GET", "/bids/me", 200, () -> { });
        exchange("POST", "/auth/sms-otp/send", 503, () -> ServiceCalls.failure(ObservedService.SMS, 30, "401"));
        history.flush(Duration.ZERO);

        assertThat(read(null, false, false)).extracting(ExchangeView::kind)
                .containsExactly(ExchangeKind.CODE_SENT, ExchangeKind.IDENTITY_EVENT, ExchangeKind.CARD_PAYMENT);
        assertThat(read(null, true, false)).hasSize(4);
        assertThat(read(ObservedService.SERVER, true, false)).hasSize(4);
        assertThat(read(ObservedService.IDENTITY, false, false)).extracting(ExchangeView::kind)
                .containsExactly(ExchangeKind.IDENTITY_EVENT);
        assertThat(read(null, true, true)).singleElement().satisfies(e -> {
            assertThat(e.result()).isEqualTo(ExchangeView.Result.FAILED);
            assertThat(e.steps().get(0).code()).isEqualTo("401");
            assertThat(e.requestId()).isEqualTo("req");
        });
    }

    @Test
    @DisplayName("une notification partie après coup complète la ligne au lieu d'en créer une")
    void lateStepReplacesTheRow() {
        ExchangeTrace.begin("req", "Dart/3.9");
        ExchangeTrace.finish("POST", "/announcements", 201, 12);
        history.flush(Duration.ofMinutes(1));
        assertThat(read(null, true, false)).as("trop récent, attend sa suite").isEmpty();
        history.flush(Duration.ZERO);
        ServiceCalls.success(ObservedService.NOTIFICATIONS, 5);
        ExchangeTrace.clear();
        history.flush(Duration.ZERO);

        assertThat(read(ObservedService.NOTIFICATIONS, false, false)).singleElement()
                .satisfies(e -> assertThat(e.steps().get(0).deferred()).isTrue());
        assertThat(read(null, true, false)).hasSize(1);
    }

    @Test
    @DisplayName("pages : tout est lu une fois, dans les deux sens")
    void pages() {
        int count = SupervisionHistory.PAGE + 20;
        for (int i = 0; i < count; i++) {
            exchange("POST", "/announcements", 201, () -> { });
        }
        history.flush(Duration.ZERO);
        Instant from = from();
        Instant to = to();
        for (boolean oldestFirst : List.of(true, false)) {
            HistoryResponse first = history.exchanges(from, to, null, false, false, oldestFirst, null);
            HistoryResponse second = history.exchanges(from, to, null, false, false, oldestFirst, first.next());
            assertThat(first.exchanges()).hasSize(SupervisionHistory.PAGE);
            assertThat(second.exchanges()).hasSize(20);
            assertThat(second.next()).isNull();
            Set<Long> ids = new HashSet<>(first.exchanges().stream().map(ExchangeView::id).toList());
            second.exchanges().forEach(e -> ids.add(e.id()));
            assertThat(ids).hasSize(count);
        }
        assertThatThrownBy(() -> history.exchanges(from, to, null, false, false, true, "n'importe quoi"))
                .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    @DisplayName("nettoyage : lectures après 7 jours, actions et comptages après 30")
    void purges() {
        exchange("POST", "/announcements", 201, () -> { });
        exchange("GET", "/bids/me", 200, () -> { });
        ServiceCalls.success(ObservedService.STRIPE, 40);
        history.flush(Duration.ZERO);
        jdbc.update("UPDATE supervision.exchanges SET at = at - interval '8 days'");
        when(clock.instant()).thenReturn(Instant.now().plus(Duration.ofHours(7)));
        history.flush(Duration.ZERO);
        assertThat(jdbc.queryForList("SELECT route FROM supervision.exchanges", String.class))
                .containsExactly("/announcements");

        when(clock.instant()).thenReturn(Instant.now().plus(Duration.ofDays(31)));
        history.flush(Duration.ZERO);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervision.exchanges", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervision.service_minutes", Long.class)).isZero();
        assertThat(history.usage(from(), to()).since()).isNull();
    }

    @Test
    @DisplayName("redémarrage : l'historique d'avant est toujours là, et la migration ne rejoue pas")
    void survivesRestart() {
        exchange("POST", "/announcements", 201, () -> { });
        history.flush(Duration.ZERO);
        history = open(dataSource);
        assertThat(history.usage(from(), to()).available()).isFalse();
        assertThat(history.exchanges(from(), to(), null, true, false, false, null).available()).isFalse();
        exchange("POST", "/announcements", 201, () -> { });
        history.flush(Duration.ZERO);
        assertThat(read(null, false, false)).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervision.flyway_schema_history WHERE version = '1'",
                Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT to_regclass('public.flyway_schema_history') IS NULL", Boolean.class))
                .as("la suite principale n'est pas touchée").isTrue();
    }

    @Test
    @DisplayName("base coupée : rien ne casse, et les comptages sont écrits au retour")
    void survivesOutage() throws Exception {
        DataSource flaky = mock(DataSource.class);
        when(flaky.getConnection()).thenThrow(new SQLException("down"));
        SupervisionHistory down = open(flaky);
        ServiceCalls.success(ObservedService.STRIPE, 40);
        assertThatCode(() -> down.flush(Duration.ZERO)).doesNotThrowAnyException();
        assertThat(down.usage(from(), to()).available()).isFalse();

        history.flush(Duration.ZERO);
        jdbc.execute("ALTER TABLE supervision.service_minutes RENAME TO away");
        ServiceCalls.success(ObservedService.STRIPE, 40);
        history.flush(Duration.ZERO);
        history.flush(Duration.ZERO);
        jdbc.execute("ALTER TABLE supervision.away RENAME TO service_minutes");
        history.flush(Duration.ZERO);
        assertThat(history.usage(from(), to()).services()).singleElement()
                .satisfies(s -> assertThat(s.calls()).isEqualTo(2));
    }

    @Test
    void ignoresValuesRemovedFromTheCode() {
        exchange("POST", "/announcements", 201, () -> { });
        ServiceCalls.success(ObservedService.STRIPE, 40);
        history.flush(Duration.ZERO);
        jdbc.update("UPDATE supervision.exchanges SET kind = 'OLD', origin = 'OLD', steps = '{}'");
        jdbc.update("UPDATE supervision.service_minutes SET service = 'OLD'");
        assertThat(read(null, false, false)).singleElement().satisfies(e -> {
            assertThat(e.kind()).isNull();
            assertThat(e.steps()).isEmpty();
        });
        assertThat(history.usage(from(), to()).services()).isEmpty();
    }

    @Test
    void refusesAbsurdPeriods() {
        Instant now = Instant.now();
        assertThatThrownBy(() -> history.usage(now, now)).isInstanceOf(YadonyBusinessException.class);
        assertThatThrownBy(() -> history.usage(now.minus(Duration.ofDays(32)), now))
                .isInstanceOf(YadonyBusinessException.class);
        history.flush(Duration.ZERO);
        long buckets = LongStream.of(1, 24, 24 * 7, 24 * 30).map(hours -> {
            UsageResponse usage = history.usage(now.minus(Duration.ofHours(hours)), now);
            return hours * 3_600 / usage.bucketSeconds();
        }).max().orElseThrow();
        assertThat(buckets).isLessThanOrEqualTo(SupervisionHistory.MAX_BUCKETS + 1);
    }

    @Test
    @DisplayName("démarrage et arrêt : le fil écrit tout seul, et vide la file avant de s'arrêter")
    void lifecycle() {
        history.start();
        history.start();
        exchange("POST", "/announcements", 201, () -> { });
        history.stop();
        history.stop();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervision.exchanges", Long.class)).isEqualTo(1);

        SupervisionHistory off = new SupervisionHistory(new HistoryStore(dataSource, new ObjectMapper()), clock, false);
        off.start();
        off.stop();
        assertThat(off.usage(from(), to()).available()).isFalse();
    }
}

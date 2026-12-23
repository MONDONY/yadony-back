package com.yadony.api.rewards.wheel;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.AccountFinalizationService;
import com.yadony.api.auth.FinalizationReason;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.auth.events.UserFinalizedEvent;
import com.yadony.api.rewards.wheel.config.CountryConfig;
import com.yadony.api.rewards.wheel.config.GoldWheelConfig;
import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.PrizeType;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfig;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSection;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Export et suppression de compte sur un vrai PostgreSQL : tout ce que la roue garde, et rien d'un autre compte. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("e2e")
@DisplayName("Roue : export et suppression de compte (PostgreSQL)")
class WheelPersonalDataPostgresIT {

    /** 11 h à Paris. */
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 23, 10, 0);

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired WheelSpinService spins;
    @Autowired WheelSeriesService seriesService;
    @Autowired WheelAgeService ages;
    @Autowired WheelReminderService reminders;
    @Autowired WheelReminderRepository reminderRepository;
    @Autowired WheelDisplayService displays;
    @Autowired WheelConfigService config;
    @Autowired WheelAccountFinalizedListener listener;
    @Autowired AccountFinalizationService finalization;
    @Autowired UserRepository userRepository;
    @Autowired PlatformTransactionManager transactionManager;

    @MockitoBean WheelClock clock;
    @MockitoBean FirebaseContactService firebaseContact;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
    }

    @BeforeEach
    void openWheels() {
        when(clock.now()).thenReturn(NOW);
        when(firebaseContact.getContact(any()))
                .thenReturn(new FirebaseContactService.Contact("+33612345678", null, null));
        when(firebaseContact.readContactStrict(any())).thenReturn(Optional.of(FirebaseContactService.Contact.EMPTY));
        // Chaque tour gagne le premier lot.
        ReflectionTestUtils.setField(spins, "random", (RandomGenerator) () -> 0L);
        PrizeConfig code = new PrizeConfig(UUID.randomUUID(), PrizeType.FEE_CODE, 80, null, 14, 5000,
                WheelAudience.ALL, true);
        PrizeConfig wallet = new PrizeConfig(UUID.randomUUID(), PrizeType.WALLET, null, new BigDecimal("2.00"), null,
                5000, WheelAudience.TRAVELER, true);
        config.update(WheelSection.NORMAL, new WheelConfig(true, 2, 300, 5, 18, 30, List.of(code)), null);
        config.update(WheelSection.GOLD, new GoldWheelConfig(true, 2, 4, 4, 18, 30, List.of(wallet)), null);
        config.update(WheelSection.COUNTRIES, List.of(new CountryConfig("33", null, true, null)), null);
    }

    /** Un compte qui a tout fait ; {@code parcel} : le colis livré, {@code refereeParcel} : celui d'un filleul. */
    private record Player(UserEntity user, UUID parcel, UUID refereeParcel, UUID codeId, String code) {
        UUID id() {
            return user.getId();
        }
    }

    private UserEntity user(String firstName) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("wheel-rgpd-" + UUID.randomUUID());
        user.setFirstName(firstName);
        user.setLastName("Diallo");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.PENDING);
        user.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private Player player() {
        UserEntity user = user("Awa");
        String uid = user.getFirebaseUid();

        ages.confirm(uid, true);
        reminders.setEnabled(uid, true);
        String code = spins.spin(uid, WheelKind.NORMAL, UUID.randomUUID()).reward().code();
        UUID parcel = UUID.randomUUID();
        UUID refereeParcel = UUID.randomUUID();
        seriesService.grant(user.getId(), WheelKind.GOLD, WheelSeriesSource.PARCEL_DELIVERED, parcel.toString(),
                WheelAudience.TRAVELER, 2);
        spins.spin(uid, WheelKind.GOLD, UUID.randomUUID());
        seriesService.grant(user.getId(), WheelKind.GOLD, WheelSeriesSource.REFEREE_DELIVERED, refereeParcel.toString(),
                WheelAudience.TRAVELER, 2);
        displays.record(uid, "APP_OPEN", "SHOWN");
        displays.record(uid, "APP_OPEN", "SHOWN");
        displays.record(uid, "APP_OPEN", "LATER");
        UUID waiting = jdbc.queryForObject("select id from reward_wheel_series where user_id = ? and wheel = 'NORMAL' "
                + "and status = 'ACTIVE'", UUID.class, user.getId());
        new TransactionTemplate(transactionManager).executeWithoutResult(
                tx -> reminderRepository.claim(waiting, user.getId(), NOW));
        return new Player(user, parcel, refereeParcel,
                jdbc.queryForObject("select id from promo_codes where code = ?", UUID.class, code), code);
    }

    private String export(UserEntity user) throws Exception {
        return mockMvc.perform(get("/users/me/export").with(authentication(new UsernamePasswordAuthenticationToken(
                        user.getFirebaseUid(), null, List.of(new SimpleGrantedAuthority("ROLE_SENDER"))))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private void finalizeAccount(Player player) {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> finalization.finalize(
                userRepository.findById(player.id()).orElseThrow(), FinalizationReason.HARD_IMMEDIATE));
    }

    private long count(String from, UUID userId) {
        return jdbc.queryForObject("select count(*) from " + from, Long.class, userId);
    }

    private long open(Player player) {
        return count("reward_wheel_series where status in ('ACTIVE', 'SUSPENDED') and user_id = ?", player.id());
    }

    private long counters(Player player) {
        return count("reward_wheel_displays where user_id = ?", player.id())
                + count("reward_wheel_display_states where user_id = ?", player.id())
                + count("reward_wheel_reminders where user_id = ?", player.id());
    }

    private long audits(String action, Player player) {
        return count("audit_log where action = '" + action + "' and actor_id = ?", player.id());
    }

    private String codeStatus(Player player) {
        return jdbc.queryForObject("select status from promo_codes where id = ?", String.class, player.codeId());
    }

    private static void await(BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
    }

    // ── Export ───────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("export : séries, tours, gains, majorité, rappel, affichages ; rien d'un autre compte, filleul compris")
    void export_hasEverythingAndNothingElse() throws Exception {
        Player awa = player();
        Player other = player();

        String json = export(awa.user());
        JsonNode wheel = mapper.readTree(json).get("rewardWheel");

        String now = mapper.valueToTree(NOW).asText();
        assertThat(wheel.get("adultConfirmedAt").asText()).isEqualTo(now);
        assertThat(wheel.get("reminderChosenAt").asText()).isEqualTo(now);
        assertThat(wheel.get("series").findValuesAsText("source")).containsExactlyInAnyOrder("COOLDOWN", "COOLDOWN",
                "PARCEL_DELIVERED", "REFEREE_DELIVERED");
        assertThat(wheel.get("series").findValuesAsText("createdAt")).containsOnly(now);
        assertThat(wheel.get("spins")).hasSize(2).allSatisfy(s -> {
            assertThat(s.get("won").asBoolean()).isTrue();
            assertThat(s.get("playedAt").asText()).isEqualTo(now);
        });
        assertThat(wheel.get("gains").findValuesAsText("origin")).containsExactlyInAnyOrder("WHEEL", "WHEEL_GOLD");
        assertThat(wheel.get("gains")).anySatisfy(g -> {
            assertThat(g.path("code").asText()).isEqualTo(awa.code());
            assertThat(g.path("feePercent").asInt()).isEqualTo(80);
            assertThat(g.path("expiresAt").asText()).isEqualTo(mapper.valueToTree(NOW.plusDays(14)).asText());
        }).anySatisfy(g -> {
            assertThat(g.path("amount").decimalValue()).isEqualByComparingTo("2.00");
            assertThat(g.path("currency").asText()).isEqualTo("EUR");
        });
        assertThat(wheel.get("gains").findValuesAsText("spinId"))
                .containsExactlyInAnyOrderElementsOf(wheel.get("spins").findValuesAsText("id"));
        assertThat(wheel.get("reminders")).singleElement()
                .satisfies(r -> assertThat(r.get("sentAt").asText()).isEqualTo(now));
        assertThat(wheel.get("displays")).hasSize(2).anySatisfy(d -> {
            assertThat(d.get("day").asText()).isEqualTo("2026-12-23");
            assertThat(d.get("action").asText()).isEqualTo("SHOWN");
            assertThat(d.get("times").asInt()).isEqualTo(2);
        });
        assertThat(wheel.get("laterStreak").asInt()).isEqualTo(1);

        assertThat(json).contains(awa.parcel().toString()).doesNotContain(awa.refereeParcel().toString())
                .doesNotContain(other.id().toString()).doesNotContain(other.code())
                .doesNotContain(other.parcel().toString());
    }

    @Test
    @DisplayName("export d'un compte qui n'a jamais vu la roue : section vide, rien n'est créé ; pause des fenêtres comprise")
    void export_neverPlayed() throws Exception {
        UserEntity user = user("Binta");

        JsonNode wheel = mapper.readTree(export(user)).get("rewardWheel");
        assertThat(wheel.get("series")).isEmpty();
        assertThat(wheel.get("gains")).isEmpty();
        assertThat(wheel.hasNonNull("adultConfirmedAt")).isFalse();
        assertThat(wheel.hasNonNull("reminderChosenAt")).isFalse();
        assertThat(count("reward_wheel_series where user_id = ?", user.getId())).isZero();

        for (int i = 0; i < config.display().laterBeforePause(); i++) {
            displays.record(user.getFirebaseUid(), "APP_OPEN", "LATER");
        }
        assertThat(mapper.readTree(export(user)).at("/rewardWheel/displayPausedUntil").asText())
                .isEqualTo(mapper.valueToTree(NOW.plusDays(config.display().pauseDays())).asText());
    }

    // ── Suppression ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("suppression : séries annulées, code désactivé, rappel et compteurs effacés ; historique gardé, autre "
            + "compte intact ; rejouée : aucun effet")
    void finalization_clearsTheWheel() throws Exception {
        Player awa = player();
        Player other = player();
        assertThat(open(awa)).isEqualTo(2);
        assertThat(counters(awa)).isEqualTo(4);

        finalizeAccount(awa);
        await(() -> open(awa) == 0 && counters(awa) == 0);

        assertThat(open(awa)).isZero();
        assertThat(count("reward_wheel_series where status = 'CANCELLED' and ended_at is not null and user_id = ?",
                awa.id())).isEqualTo(2);
        assertThat(codeStatus(awa)).isEqualTo("DISABLED");
        assertThat(counters(awa)).isZero();
        assertThat(count("user_notification_preferences where wheel_reminder_since is not null and user_id = ?",
                awa.id())).isZero();
        // Écritures comptables et tours : gardés, rattachés à un compte pseudonymisé.
        assertThat(count("reward_grants where user_id = ?", awa.id())).isEqualTo(2);
        assertThat(count("reward_wheel_spins where user_id = ?", awa.id())).isEqualTo(2);
        assertThat(audits("WHEEL_GDPR_CLEARED", awa)).isEqualTo(1);
        assertThat(audits("PROMO_CODE_DISABLED", awa)).isEqualTo(1);

        listener.onUserFinalized(new UserFinalizedEvent(awa.id(), FinalizationReason.HARD_IMMEDIATE));
        // L'écouteur est asynchrone : la suppression d'un autre compte, lancée après, sert de repère.
        assertThat(open(other)).isEqualTo(2);
        assertThat(counters(other)).isEqualTo(4);
        assertThat(codeStatus(other)).isEqualTo("ACTIVE");
        finalizeAccount(other);
        await(() -> open(other) == 0 && counters(other) == 0);
        assertThat(audits("WHEEL_GDPR_CLEARED", awa)).isEqualTo(1);
        assertThat(audits("PROMO_CODE_DISABLED", awa)).isEqualTo(1);
    }

    @Test
    @DisplayName("la roue échoue : le compte est supprimé quand même, la roue n'est pas à moitié effacée ; rejouée, elle "
            + "se termine")
    void finalization_survivesAWheelFailure() throws Exception {
        Player awa = player();
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        Logger logger = (Logger) LoggerFactory.getLogger(WheelAccountFinalizedListener.class);
        logger.addAppender(logs);
        jdbc.execute("alter table promo_codes add constraint it_down check (status <> 'DISABLED') not valid");
        try {
            finalizeAccount(awa);
            await(() -> !logs.list.isEmpty());
        } finally {
            jdbc.execute("alter table promo_codes drop constraint it_down");
            logger.detachAppender(logs);
        }
        assertThat(logs.list).singleElement().satisfies(e -> assertThat(e.getLevel()).isEqualTo(Level.ERROR));
        assertThat(count("users where deleted_at is not null and first_name = 'Utilisateur' and id = ?", awa.id()))
                .isEqualTo(1);
        assertThat(open(awa)).isEqualTo(2);
        assertThat(counters(awa)).isEqualTo(4);
        assertThat(codeStatus(awa)).isEqualTo("ACTIVE");

        listener.onUserFinalized(new UserFinalizedEvent(awa.id(), FinalizationReason.HARD_IMMEDIATE));
        await(() -> open(awa) == 0 && counters(awa) == 0);
        assertThat(open(awa)).isZero();
        assertThat(codeStatus(awa)).isEqualTo("DISABLED");
    }
}

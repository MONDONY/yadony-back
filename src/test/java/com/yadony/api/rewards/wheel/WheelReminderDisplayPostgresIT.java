package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.rewards.WheelReminderPreference;
import com.yadony.api.notifications.FcmService;
import com.yadony.api.notifications.NotificationPrefsDto;
import com.yadony.api.notifications.NotificationPrefsJpaRepository;
import com.yadony.api.notifications.NotificationPrefsService;
import com.yadony.api.rewards.wheel.config.CountryConfig;
import com.yadony.api.rewards.wheel.config.DisplayConfig;
import com.yadony.api.rewards.wheel.config.GoldWheelConfig;
import com.yadony.api.rewards.wheel.config.ObjectiveConfig;
import com.yadony.api.rewards.wheel.config.ObjectiveType;
import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.PrizeType;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfig;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSection;
import com.yadony.api.rewards.wheel.dto.MyWheelsResponse;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Rappel « roue prête » et fenêtres de la roue sur un vrai PostgreSQL (V446) : unicité du rappel, droits relus,
 * compteurs, limites par jour et pause. L'heure est fixée par le test ; chaque test a ses propres comptes.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@DisplayName("Roue : rappel et fenêtres (PostgreSQL)")
class WheelReminderDisplayPostgresIT {

    /** 11 h à Paris ; l'attente de 5 h finit à 16 h. */
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 23, 10, 0);
    private static final LocalDateTime READY = T0.plusHours(5);

    private static EmbeddedPostgres postgres;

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

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired WheelSpinService spins;
    @Autowired WheelStateService states;
    @Autowired WheelSeriesService series;
    @Autowired WheelReminderService reminders;
    @Autowired WheelReminderPreference preference;
    @Autowired WheelDisplayPurgeScheduler purge;
    @Autowired NotificationPrefsJpaRepository prefsRepository;
    @Autowired NotificationPrefsService prefs;
    @Autowired WheelConfigService config;
    @Autowired UserRepository userRepository;
    @Autowired PlatformTransactionManager transactionManager;

    @MockitoBean WheelClock clock;
    @MockitoBean FirebaseContactService firebaseContact;
    @MockitoBean FcmService fcm;

    private volatile LocalDateTime now;
    private volatile int roll;

    @BeforeEach
    void openWheels() {
        now = T0;
        roll = 9_999;
        when(clock.now()).thenAnswer(i -> now);
        phone("+33612345678");
        when(firebaseContact.readContactStrict(any())).thenReturn(Optional.of(FirebaseContactService.Contact.EMPTY));
        ReflectionTestUtils.setField(spins, "random", (RandomGenerator) new RandomGenerator() {
            @Override
            public long nextLong() {
                return 0;
            }

            @Override
            public int nextInt(int bound) {
                return bound == 10_000 ? roll : 0;
            }
        });
        // Les comptes des tests précédents ne sont plus à prévenir.
        jdbc.update("update user_notification_preferences set wheel_reminder_since = null");
        normal(true, 2);
        config.update(WheelSection.GOLD, new GoldWheelConfig(true, 3, 4, 2, 18, 30, List.of(code(100))), null);
        config.update(WheelSection.OBJECTIVES, objectives(true), null);
        france(true);
        display(2, 3, 7);
    }

    private static PrizeConfig code(int percent) {
        return new PrizeConfig(UUID.nameUUIDFromBytes(("rd-" + percent).getBytes()), PrizeType.FEE_CODE, percent, null,
                14, 600, WheelAudience.ALL, true);
    }

    private static List<ObjectiveConfig> objectives(boolean tripActive) {
        return List.of(new ObjectiveConfig(ObjectiveType.ACCOUNT_COMPLETED, 3, true),
                new ObjectiveConfig(ObjectiveType.PARCEL_SENT, 3, true),
                new ObjectiveConfig(ObjectiveType.TRIP_FIRST_PARCEL, 3, tripActive),
                new ObjectiveConfig(ObjectiveType.PAYMENT_METHOD_ADDED, 1, false));
    }

    private void normal(boolean active, int cap) {
        config.update(WheelSection.NORMAL, new WheelConfig(active, 2, 300, cap, 18, 30, List.of(code(80))), null);
    }

    private void france(boolean open) {
        config.update(WheelSection.COUNTRIES, List.of(new CountryConfig("33", null, open, null),
                new CountryConfig("221", null, true, null)), null);
    }

    private void display(int maxPerDay, int laterBeforePause, int pauseDays) {
        config.update(WheelSection.DISPLAY, new DisplayConfig(maxPerDay, laterBeforePause, pauseDays, List.of(
                moment(DisplayConfig.Moment.APP_OPEN, DisplayConfig.Content.NORMAL, true),
                moment(DisplayConfig.Moment.DELIVERY_CONFIRMED, DisplayConfig.Content.GOLD, true),
                moment(DisplayConfig.Moment.TRIP_PUBLISHED, DisplayConfig.Content.OBJECTIVE, true),
                moment(DisplayConfig.Moment.REQUEST_PUBLISHED, DisplayConfig.Content.OBJECTIVE, true),
                moment(DisplayConfig.Moment.SEARCH_NO_TRIP_RESULTS, DisplayConfig.Content.OBJECTIVE, false))), null);
    }

    private static DisplayConfig.MomentConfig moment(DisplayConfig.Moment m, DisplayConfig.Content c, boolean active) {
        return new DisplayConfig.MomentConfig(m, c, 3, DisplayConfig.Frequency.DAILY, active);
    }

    private void phone(String number) {
        FirebaseContactService.Contact contact = number == null ? FirebaseContactService.Contact.EMPTY
                : new FirebaseContactService.Contact(number, null, null);
        when(firebaseContact.getContact(any())).thenReturn(contact);
        doAnswer(i -> contacts(i.getArgument(0), contact)).when(firebaseContact).getContacts(any());
    }

    private static Map<String, FirebaseContactService.Contact> contacts(Collection<String> uids,
                                                                        FirebaseContactService.Contact contact) {
        return uids.stream().collect(Collectors.toMap(uid -> uid, uid -> contact));
    }

    private UserEntity user(LocalDate birthDate) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("wheel-rd-" + UUID.randomUUID());
        user.setFirstName("Aïssatou");
        user.setLastName("Test");
        user.setBirthDate(birthDate);
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.PENDING);
        user.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private UserEntity adult() {
        return user(LocalDate.of(1990, 1, 1));
    }

    private MyWheelsResponse mine(UserEntity user) {
        return states.mine(user.getFirebaseUid());
    }

    private void spin(UserEntity user) {
        spins.spin(user.getFirebaseUid(), WheelKind.NORMAL, UUID.randomUUID());
    }

    private MockHttpServletRequestBuilder as(UserEntity user, MockHttpServletRequestBuilder request) {
        return request.with(authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER")))));
    }

    // ── Rappel ───────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("rappel")
    class Reminder {

        /** Rappel choisi, deux chances perdues à T0 : la roue rouvre à {@link #READY}. */
        private UserEntity waiting() {
            UserEntity user = adult();
            reminders.setEnabled(user.getFirebaseUid(), true);
            spin(user);
            spin(user);
            return user;
        }

        private long claimed(UserEntity user) {
            return jdbc.queryForObject("select count(*) from reward_wheel_reminders where user_id = ?", Long.class,
                    user.getId());
        }

        private void assertNothing(UserEntity user) {
            assertThat(reminders.remindDue()).isZero();
            assertThat(claimed(user)).isZero();
        }

        @Test
        @DisplayName("éteint par défaut ; PUT allume et éteint, 204, idempotent ; la date du premier choix reste")
        void preference() throws Exception {
            UserEntity user = adult();
            assertThat(mine(user).reminderEnabled()).isFalse();

            for (int i = 0; i < 2; i++) {
                now = T0.plusHours(i);
                mockMvc.perform(as(user, put("/me/wheels/reminder")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}")).andExpect(status().isNoContent());
            }
            assertThat(mine(user).reminderEnabled()).isTrue();
            assertThat(prefsRepository.findById(user.getId()).orElseThrow()).extracting("wheelReminderSince").isEqualTo(T0);
            // Les autres réglages naissent avec leurs valeurs par défaut.
            assertThat(jdbc.queryForObject("select push_messages and not push_promo from user_notification_preferences "
                    + "where user_id = ?", Boolean.class, user.getId())).isTrue();

            mockMvc.perform(as(user, put("/me/wheels/reminder")).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"enabled\":false}")).andExpect(status().isNoContent());
            assertThat(mine(user).reminderEnabled()).isFalse();
            mockMvc.perform(as(user, put("/me/wheels/reminder")).contentType(MediaType.APPLICATION_JSON)
                    .content("{}")).andExpect(status().isUnprocessableEntity());
        }

        @Test
        @DisplayName("PUT sans jeton : refusé")
        void anonymous() throws Exception {
            mockMvc.perform(put("/me/wheels/reminder").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"enabled\":true}"))
                    .andExpect(r -> assertThat(r.getResponse().getStatus()).isIn(401, 403));
        }

        /** Un enregistrement des réglages qui ne dit rien du rappel et coupe les messages. */
        private void saveSettings(UserEntity user) {
            prefs.upsert(user.getFirebaseUid(), new NotificationPrefsDto(true, true, false, true, false, true));
        }

        /** {@code first} écrit sans valider ; {@code second} part, attend ou finit, puis {@code first} est validé. */
        private void overlapping(Runnable first, Runnable second) throws Exception {
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<?> other = new TransactionTemplate(transactionManager).execute(tx -> {
                    first.run();
                    Future<?> started = pool.submit(second);
                    awaitDoneOrBlocked(started);
                    return started;
                });
                other.get(20, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }

        private void awaitDoneOrBlocked(Future<?> call) {
            JdbcTemplate outside = new JdbcTemplate(postgres.getPostgresDatabase());
            for (int i = 0; i < 1_000; i++) {
                if (call.isDone() || outside.queryForObject("select count(*) from pg_stat_activity "
                        + "where wait_event_type = 'Lock'", Integer.class) > 0) {
                    return;
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            throw new AssertionError("Le second appel n'a ni fini ni attendu");
        }

        private Map<String, Object> stored(UserEntity user) {
            return jdbc.queryForMap("select push_messages, wheel_reminder_since is not null as reminded "
                    + "from user_notification_preferences where user_id = ?", user.getId());
        }

        @Test
        @DisplayName("rappel coupé pendant un enregistrement des réglages : les deux choix restent")
        void reminderCutDuringSave() throws Exception {
            UserEntity user = adult();
            reminders.setEnabled(user.getFirebaseUid(), true);

            overlapping(() -> saveSettings(user), () -> reminders.setEnabled(user.getFirebaseUid(), false));

            assertThat(stored(user)).containsEntry("push_messages", false).containsEntry("reminded", false);
        }

        @Test
        @DisplayName("ligne écrite sans le verrou du compte : seules les colonnes changées sont enregistrées")
        void onlyChangedColumns() throws Exception {
            UserEntity user = adult();
            reminders.setEnabled(user.getFirebaseUid(), true);

            overlapping(() -> prefsRepository.findById(user.getId()).orElseThrow().setPushMessages(false),
                    () -> jdbc.update("update user_notification_preferences set wheel_reminder_since = null "
                            + "where user_id = ?", user.getId()));

            assertThat(stored(user)).containsEntry("push_messages", false).containsEntry("reminded", false);
        }

        @ParameterizedTest(name = "réglages d'abord : {0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("première ligne créée par les deux à la fois : aucun échec, les deux choix restent")
        void bothCreateTheRow(boolean settingsFirst) throws Exception {
            UserEntity user = adult();
            Runnable settings = () -> saveSettings(user);
            Runnable reminder = () -> reminders.setEnabled(user.getFirebaseUid(), true);

            overlapping(settingsFirst ? settings : reminder, settingsFirst ? reminder : settings);

            assertThat(stored(user)).containsEntry("push_messages", false).containsEntry("reminded", true);
        }

        @Test
        @DisplayName("un seul push par attente, vers la roue, même si le job repasse ; un autre après l'attente suivante")
        void oncePerWait() {
            UserEntity user = waiting();
            now = READY.minusSeconds(1);
            assertNothing(user);

            now = READY;
            assertThat(reminders.remindDue()).isEqualTo(1);
            assertThat(reminders.remindDue()).isZero();
            now = READY.plusDays(2);
            assertThat(reminders.remindDue()).isZero();
            verify(fcm, timeout(5_000).times(1)).sendToUser(eq(user.getId()), eq("La roue est prête"), any(),
                    eq(Map.of("type", "WHEEL_READY", "route", "/profile/wheel?kind=normal")));
            assertThat(jdbc.queryForObject("select count(*) from notifications where user_id = ?", Long.class,
                    user.getId())).isZero();

            spin(user);
            spin(user);
            now = now.plusHours(18);
            assertThat(reminders.remindDue()).isEqualTo(1);
            assertThat(claimed(user)).isEqualTo(2);
        }

        @Test
        @DisplayName("deux instances en même temps : un seul rappel")
        void twoInstances() throws Exception {
            UserEntity user = waiting();
            now = READY;
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<Integer>> runs = new ArrayList<>();
                // Le compte est tenu : les deux instances ont lu la même attente avant de se disputer sa réservation.
                new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                    userRepository.lockForUpdate(user.getId());
                    runs.add(pool.submit(() -> reminders.remindDue()));
                    runs.add(pool.submit(() -> reminders.remindDue()));
                    awaitBlocked(2);
                });
                assertThat(runs.get(0).get(20, TimeUnit.SECONDS) + runs.get(1).get(20, TimeUnit.SECONDS)).isEqualTo(1);
            } finally {
                pool.shutdownNow();
            }
            assertThat(claimed(user)).isEqualTo(1);
            verify(fcm, after(1_000).times(1)).sendToUser(eq(user.getId()), any(), any(), any());
        }

        private void awaitBlocked(int expected) {
            for (int i = 0; i < 200; i++) {
                Integer blocked = new JdbcTemplate(postgres.getPostgresDatabase()).queryForObject(
                        "select count(*) from pg_stat_activity where wait_event_type = 'Lock'", Integer.class);
                if (blocked != null && blocked >= expected) {
                    return;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            throw new AssertionError("Les deux instances n'attendent pas le même compte");
        }

        @Test
        @DisplayName("push en échec : jamais repris")
        void failedPushIsNotRetried() {
            when(fcm.sendToUser(any(), any(), any(), any())).thenThrow(new IllegalStateException("FCM en panne"));
            UserEntity user = waiting();
            now = READY;

            assertThat(reminders.remindDue()).isEqualTo(1);
            verify(fcm, timeout(5_000)).sendToUser(eq(user.getId()), any(), any(), any());
            now = READY.plusHours(1);
            assertThat(reminders.remindDue()).isZero();
            verify(fcm, after(500).times(1)).sendToUser(eq(user.getId()), any(), any(), any());
        }

        @ParameterizedTest(name = "{0} UTC : {1}")
        @CsvSource({"2026-12-24T07:59:59, 0", "2026-12-24T08:00:00, 1", "2026-12-23T19:59:59, 1",
                "2026-12-23T20:00:00, 0"})
        @DisplayName("attente finie la nuit : rappel à 9 h de Paris, plus rien après 21 h")
        void parisHours(LocalDateTime at, int expected) {
            UserEntity user = waiting();
            now = at;
            assertThat(reminders.remindDue()).isEqualTo(expected);
            assertThat(claimed(user)).isEqualTo(expected);
        }

        @Test
        @DisplayName("l'heure est celle de l'indicatif, pas du pays de résidence")
        void hoursOfTheCallingCode() {
            phone("+221770000000");
            UserEntity user = waiting();
            // 9 h 30 à Paris, 8 h 30 à Dakar.
            now = LocalDateTime.of(2026, 12, 24, 8, 30);
            assertNothing(user);
            now = now.plusMinutes(30);
            assertThat(reminders.remindDue()).isEqualTo(1);
        }

        @Test
        @DisplayName("rappel jamais choisi, retiré, ou choisi une fois la roue déjà prête : rien")
        void notAsked() {
            UserEntity never = adult();
            spin(never);
            spin(never);
            UserEntity removed = waiting();
            reminders.setEnabled(removed.getFirebaseUid(), false);
            now = READY.plusMinutes(1);
            reminders.setEnabled(never.getFirebaseUid(), true);

            assertNothing(never);
            assertThat(claimed(removed)).isZero();
            // L'attente suivante, elle, est rappelée.
            spin(never);
            spin(never);
            now = now.plusHours(18);
            assertThat(reminders.remindDue()).isEqualTo(1);
        }

        @Test
        @DisplayName("première série, jamais attendue, ou chance déjà jouée depuis la fin de l'attente : rien")
        void nothingToAnnounce() {
            UserEntity fresh = adult();
            reminders.setEnabled(fresh.getFirebaseUid(), true);
            mine(fresh);
            UserEntity back = waiting();
            now = READY;
            spin(back);

            assertNothing(fresh);
            assertThat(claimed(back)).isZero();
        }

        @Test
        @DisplayName("préférence retirée pendant le passage du job : relue avant de réserver")
        void preferenceReadAgain() {
            UserEntity user = waiting();
            now = READY;
            doAnswer(i -> {
                preference.setWheelReminder(user.getId(), false, now);
                return contacts(i.getArgument(0), new FirebaseContactService.Contact("+33612345678", null, null));
            }).when(firebaseContact).getContacts(any());
            assertNothing(user);
            verify(fcm, after(300).never()).sendToUser(eq(user.getId()), any(), any(), any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"roue éteinte", "pays fermé", "numéro illisible", "compte bloqué", "mineur",
                "majorité non confirmée"})
        @DisplayName("sans droit de jouer : rien, et le rappel n'est pas consommé")
        void notAllowed(String cause) {
            UserEntity user = waiting();
            now = READY;
            switch (cause) {
                case "roue éteinte" -> normal(false, 2);
                case "pays fermé" -> france(false);
                case "numéro illisible" -> phone(null);
                case "compte bloqué" -> jdbc.update("update users set status = 'SUSPENDED' where id = ?", user.getId());
                case "mineur" -> jdbc.update("update users set birth_date = '2010-01-01' where id = ?", user.getId());
                default -> jdbc.update("update users set birth_date = null where id = ?", user.getId());
            }
            assertNothing(user);

            normal(true, 2);
            france(true);
            phone("+33612345678");
            jdbc.update("update users set status = 'ACTIVE', birth_date = '1990-01-01' where id = ?", user.getId());
            assertThat(reminders.remindDue()).isEqualTo(1);
        }

        @Test
        @DisplayName("compte supprimé : rien")
        void deleted() {
            UserEntity user = waiting();
            jdbc.update("update users set deleted_at = now() where id = ?", user.getId());
            now = READY;
            assertNothing(user);
        }

        @Test
        @DisplayName("plafond du mois : rien avant le 1er, puis un rappel à 9 h, même choisi pendant le plafond")
        void monthlyCap() {
            normal(true, 1);
            UserEntity user = adult();
            roll = 0;
            spin(user);
            now = READY.plusHours(1);
            reminders.setEnabled(user.getFirebaseUid(), true);
            assertThat(mine(user).normal().status()).isEqualTo(WheelStatus.MONTHLY_CAP);
            assertNothing(user);

            now = LocalDateTime.of(2027, 1, 1, 7, 59);
            assertNothing(user);
            now = now.plusMinutes(1);
            assertThat(reminders.remindDue()).isEqualTo(1);
            now = now.plusDays(3);
            assertThat(reminders.remindDue()).isZero();
        }

        @Test
        @DisplayName("choisi une fois la roue prête, sans plafond : le mois suivant ne crée pas de rappel")
        void newMonthIsNotAWait() {
            UserEntity user = adult();
            spin(user);
            spin(user);
            now = READY.plusHours(1);
            reminders.setEnabled(user.getFirebaseUid(), true);
            now = LocalDateTime.of(2027, 1, 2, 10, 0);
            assertNothing(user);
        }

        @Test
        @DisplayName("plus d'une page à prévenir : tous le sont, un compte en erreur n'arrête pas les autres")
        void everyPage() {
            List<UserEntity> users = List.of(waiting(), waiting(), waiting());
            now = READY;
            // La base refuse la réservation de ce seul compte.
            jdbc.execute("alter table reward_wheel_reminders add constraint it_down check (user_id <> '"
                    + users.get(1).getId() + "') not valid");
            try {
                assertThat(reminders.remindDue(2)).isEqualTo(2);
            } finally {
                jdbc.execute("alter table reward_wheel_reminders drop constraint it_down");
            }
            assertThat(claimed(users.get(1))).isZero();
        }

        @Test
        @DisplayName("Firebase : une lecture groupée par page, sans qui est mineur, au plafond ou n'attendait pas")
        void contactsReadOncePerPage() {
            normal(true, 1);
            UserEntity first = waiting();
            UserEntity second = waiting();
            UserEntity minor = waiting();
            jdbc.update("update users set birth_date = '2010-01-01' where id = ?", minor.getId());
            UserEntity capped = waiting();
            jdbc.update("update reward_wheel_spins set won = true, prize = '{}' where id = (select id from "
                    + "reward_wheel_spins where user_id = ? limit 1)", capped.getId());
            UserEntity late = adult();
            spin(late);
            spin(late);
            now = READY.plusMinutes(1);
            reminders.setEnabled(late.getFirebaseUid(), true);
            clearInvocations(firebaseContact);

            assertThat(reminders.remindDue()).isEqualTo(2);

            verify(firebaseContact).getContacts(argThat(uids -> uids.size() == 2
                    && uids.containsAll(List.of(first.getFirebaseUid(), second.getFirebaseUid()))));
            verifyNoMoreInteractions(firebaseContact);
        }

        @Test
        @DisplayName("personne à prévenir après les contrôles en base : Firebase n'est pas appelé")
        void noContactForNobody() {
            UserEntity minor = waiting();
            jdbc.update("update users set birth_date = '2010-01-01' where id = ?", minor.getId());
            now = READY;
            clearInvocations(firebaseContact);
            assertNothing(minor);
            verifyNoInteractions(firebaseContact);
        }
    }

    // ── Fenêtres ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("fenêtres")
    class Displays {

        private ResultActions send(UserEntity user, String body) throws Exception {
            return mockMvc.perform(as(user, post("/me/wheels/displays")).contentType(MediaType.APPLICATION_JSON)
                    .content(body));
        }

        private void send(UserEntity user, String moment, String action) throws Exception {
            send(user, "{\"moment\":\"" + moment + "\",\"action\":\"" + action + "\"}").andExpect(status().isNoContent())
                    .andExpect(content().string(""));
        }

        private int times(UserEntity user, String action) {
            return jdbc.queryForObject("select coalesce(sum(times), 0) from reward_wheel_displays where user_id = ? "
                    + "and action = ?", Integer.class, user.getId(), action);
        }

        private long rows(UserEntity user) {
            return jdbc.queryForObject("select count(*) from reward_wheel_displays where user_id = ?", Long.class,
                    user.getId());
        }

        @Test
        @DisplayName("un compteur par jour, moment et action, jamais une ligne par appel ; appels simultanés tous comptés")
        void counted() throws Exception {
            UserEntity user = adult();
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Future<?>> calls = new ArrayList<>();
                for (int i = 0; i < 20; i++) {
                    calls.add(pool.submit(() -> {
                        send(user, "APP_OPEN", "SHOWN");
                        return null;
                    }));
                }
                for (Future<?> call : calls) {
                    call.get(20, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(times(user, "SHOWN")).isEqualTo(20);
            assertThat(rows(user)).isEqualTo(1);
            send(user, "APP_OPEN", "CLOSED");
            send(user, "TRIP_PUBLISHED", "SHOWN");
            assertThat(rows(user)).isEqualTo(3);
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
                "{\"moment\":\"NOPE\",\"action\":\"SHOWN\"}|moment", "{\"action\":\"SHOWN\"}|moment",
                "{\"moment\":\"app_open\",\"action\":\"SHOWN\"}|moment", "{\"moment\":3,\"action\":\"SHOWN\"}|moment",
                "{\"moment\":\"APP_OPEN\",\"action\":\"WON\"}|action", "{\"moment\":\"APP_OPEN\"}|action"})
        @DisplayName("valeur inconnue ou absente : 422 avec le champ, rien d'écrit")
        void unknownValues(String body, String field) throws Exception {
            UserEntity user = adult();
            send(user, body).andExpect(status().isUnprocessableEntity())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("wheel-display-invalid"))
                    .andExpect(jsonPath("$.field").value(field));
            assertThat(rows(user)).isZero();
        }

        @Test
        @DisplayName("sans jeton : refusé")
        void anonymous() throws Exception {
            mockMvc.perform(post("/me/wheels/displays").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"moment\":\"APP_OPEN\",\"action\":\"SHOWN\"}"))
                    .andExpect(r -> assertThat(r.getResponse().getStatus()).isIn(401, 403));
        }

        @Test
        @DisplayName("purge : le mois le plus ancien gardé reste entier, tout ce qui précède part ; rejouable")
        void purgedAfterRetention() {
            UserEntity user = adult();
            LocalDate firstKept = LocalDate.of(2026, 12, 1).minusMonths(WheelDisplayPurgeScheduler.RETENTION_MONTHS);
            for (LocalDate day : List.of(firstKept.minusDays(1), firstKept, LocalDate.of(2026, 12, 23))) {
                jdbc.update("insert into reward_wheel_displays (user_id, paris_day, moment, action, times) "
                        + "values (?, ?, 'APP_OPEN', 'SHOWN', 1)", user.getId(), day);
            }
            purge.purgeOldDays();
            purge.purgeOldDays();
            assertThat(jdbc.queryForList("select paris_day from reward_wheel_displays where user_id = ? order by 1",
                    LocalDate.class, user.getId())).containsExactly(firstKept, LocalDate.of(2026, 12, 23));
        }

        @Test
        @DisplayName("maximum par jour de Paris : rouvre à minuit de Paris, pas de Londres")
        void perParisDay() throws Exception {
            UserEntity user = adult();
            assertThat(mine(user).modalAllowed()).isTrue();
            send(user, "APP_OPEN", "SHOWN");
            assertThat(mine(user).modalAllowed()).isTrue();
            send(user, "TRIP_PUBLISHED", "SHOWN");
            assertThat(mine(user).modalAllowed()).isFalse();
            assertThat(mine(user).moments()).isNotEmpty();

            now = LocalDateTime.of(2026, 12, 23, 22, 59, 59);
            assertThat(mine(user).modalAllowed()).isFalse();
            now = LocalDateTime.of(2026, 12, 23, 23, 0);
            assertThat(mine(user).modalAllowed()).isTrue();
        }

        @Test
        @DisplayName("jour du changement d'heure : 25 h, un seul jour")
        void dstDay() throws Exception {
            UserEntity user = adult();
            // 25/10/2026 : minuit à Paris = 22:00Z la veille ; minuit suivant = 23:00Z.
            now = LocalDateTime.of(2026, 10, 24, 22, 0);
            send(user, "APP_OPEN", "SHOWN");
            now = LocalDateTime.of(2026, 10, 25, 22, 59);
            send(user, "APP_OPEN", "SHOWN");
            assertThat(mine(user).modalAllowed()).isFalse();
            now = LocalDateTime.of(2026, 10, 25, 23, 0);
            assertThat(mine(user).modalAllowed()).isTrue();
        }

        @Test
        @DisplayName("trois « Plus tard » de suite : pause de 7 jours, jamais prolongée, puis tout repart de zéro")
        void pause() throws Exception {
            display(20, 3, 7);
            UserEntity user = adult();
            send(user, "APP_OPEN", "LATER");
            send(user, "APP_OPEN", "CLOSED");
            send(user, "TRIP_PUBLISHED", "LATER");
            assertThat(mine(user).modalAllowed()).isTrue();
            send(user, "APP_OPEN", "LATER");
            assertThat(mine(user).modalAllowed()).isFalse();

            // Fenêtre déjà ouverte sur un autre téléphone : ni levée, ni prolongation.
            now = T0.plusDays(1);
            send(user, "APP_OPEN", "LATER");
            now = T0.plusDays(7).minusSeconds(1);
            assertThat(mine(user).modalAllowed()).isFalse();
            now = T0.plusDays(7);
            assertThat(mine(user).modalAllowed()).isTrue();
            send(user, "APP_OPEN", "LATER");
            send(user, "APP_OPEN", "LATER");
            assertThat(mine(user).modalAllowed()).isTrue();
            send(user, "APP_OPEN", "LATER");
            assertThat(mine(user).modalAllowed()).isFalse();
        }

        @Test
        @DisplayName("jouer remet les « Plus tard » à zéro ; une pause dès le premier est possible")
        void playedResets() throws Exception {
            display(20, 2, 7);
            UserEntity user = adult();
            send(user, "APP_OPEN", "LATER");
            send(user, "APP_OPEN", "PLAYED");
            send(user, "APP_OPEN", "LATER");
            assertThat(mine(user).modalAllowed()).isTrue();

            display(20, 1, 1);
            UserEntity other = adult();
            send(other, "APP_OPEN", "LATER");
            assertThat(mine(other).modalAllowed()).isFalse();
        }
    }

    // ── Moments ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("moments")
    class Moments {

        private List<String> moments(UserEntity user) {
            return mine(user).moments().stream().map(m -> m.moment() + "/" + m.content()).toList();
        }

        @Test
        @DisplayName("GET /me/wheels : moments du contrat, l'or seulement avec une série or")
        void json() throws Exception {
            UserEntity user = adult();
            mockMvc.perform(as(user, get("/me/wheels"))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.modalAllowed").value(true))
                    .andExpect(jsonPath("$.moments.length()").value(3))
                    .andExpect(jsonPath("$.moments[0].length()").value(4))
                    .andExpect(jsonPath("$.moments[0].moment").value("APP_OPEN"))
                    .andExpect(jsonPath("$.moments[0].content").value("NORMAL"))
                    .andExpect(jsonPath("$.moments[0].delaySeconds").value(3))
                    .andExpect(jsonPath("$.moments[0].frequency").value("DAILY"));

            series.grant(user.getId(), WheelKind.GOLD, WheelSeriesSource.PARCEL_DELIVERED, UUID.randomUUID().toString(),
                    WheelAudience.SENDER, 3);
            assertThat(moments(user)).containsExactly("APP_OPEN/NORMAL", "DELIVERY_CONFIRMED/GOLD",
                    "TRIP_PUBLISHED/OBJECTIVE", "REQUEST_PUBLISHED/OBJECTIVE");
        }

        @Test
        @DisplayName("en attente : plus de moment pour jouer, les objectifs restent ; au plafond : rien")
        void waitingThenCapped() {
            UserEntity user = adult();
            spin(user);
            spin(user);
            assertThat(moments(user)).containsExactly("TRIP_PUBLISHED/OBJECTIVE", "REQUEST_PUBLISHED/OBJECTIVE");

            normal(true, 1);
            now = READY;
            roll = 0;
            spin(user);
            assertThat(mine(user).normal().status()).isEqualTo(WheelStatus.MONTHLY_CAP);
            assertThat(moments(user)).isEmpty();
            assertThat(mine(user).modalAllowed()).isFalse();
        }

        @Test
        @DisplayName("objectif éteint : son moment disparaît, pas celui de l'autre")
        void inactiveObjective() {
            config.update(WheelSection.OBJECTIVES, objectives(false), null);
            assertThat(moments(adult())).containsExactly("APP_OPEN/NORMAL", "REQUEST_PUBLISHED/OBJECTIVE");
        }

        @Test
        @DisplayName("roues fermées ou majorité à confirmer : aucun moment, aucune fenêtre")
        void closed() {
            assertThat(moments(user(null))).isEmpty();
            france(false);
            UserEntity user = adult();
            assertThat(moments(user)).isEmpty();
            assertThat(mine(user).modalAllowed()).isFalse();
        }
    }
}

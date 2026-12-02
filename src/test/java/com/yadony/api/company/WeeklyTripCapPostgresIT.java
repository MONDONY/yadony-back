package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.travelerstatus.WeeklyTripCapService;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Plafond hebdomadaire du porteur sur une vraie base (Postgres embarqué : H2 ne connaît pas le verrou
 * {@code FOR NO KEY UPDATE} de {@code UserRepository#findByIdForUpdate}, et chaque thread commite pour de vrai).
 *
 * <p>Course : deux sociétés associent en même temps le même voyageur, déjà à 2 trajets dans la semaine, à deux
 * trajets de cette semaine. Sans verrou de la ligne du porteur avant le comptage, les deux voient « 2 » et le
 * portent à 4. Avec le verrou, la seconde attend la validation de la première, recompte 3 et est refusée.
 * Déterministe, sans {@code sleep} : la première passe le contrôle puis attend dans sa transaction ; on attend
 * que la seconde ait fini (sans verrou) ou soit bloquée sur un verrou de ligne (avec), puis on libère la première.
 */
@SpringBootTest
@ActiveProfiles("e2e")
class WeeklyTripCapPostgresIT {

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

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
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("yadony.weekly-cap.enabled", () -> true);
        registry.add("yadony.weekly-cap.limit", () -> 3);
        registry.add("yadony.weekly-cap.starts-on", () -> "2000-01-01");
    }

    @Autowired CarrierAssignmentService carriers;
    @Autowired WeeklyTripCapService weeklyCap;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;
    /** Aucune notification réelle : seuls le comptage et les verrous sont testés ici. */
    @MockitoBean CarrierNotifications notifications;

    /** Une semaine à venir, du lundi au dimanche (Europe/Paris), loin de tout départ déjà passé. */
    private final LocalDate monday = LocalDate.now(PARIS).plusWeeks(3)
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    private final LocalDate wednesday = monday.plusDays(2);

    private UserEntity persistUser(String prefix, boolean company) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-" + prefix + "-" + suffix);
        u.setUsername(prefix + "_" + suffix);
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        if (company) {
            u.setGpPro(true);
            u.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.PROFESSIONAL);
            u.setBusinessName("Societe " + suffix);
            u.setBusinessCountry("SN");
        }
        return userRepository.saveAndFlush(u);
    }

    private void acceptedMember(UserEntity company, UserEntity member) {
        CompanyMemberEntity link = new CompanyMemberEntity(company.getId(), member.getId(), OffsetDateTime.now(ZoneOffset.UTC));
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        memberRepository.saveAndFlush(link);
    }

    private AnnouncementEntity trip(UUID travelerId, LocalDate departure, AnnouncementStatus status) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(travelerId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setArrivalCountryCode("SN");
        a.setDepartureDate(departure);
        a.setDepartureTime(LocalTime.of(10, 0));
        a.setTimezone("Europe/Paris");
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Paris");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Dakar");
        a.setDeliveryLat(new BigDecimal("14.693000"));
        a.setDeliveryLng(new BigDecimal("-17.447000"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("5.00"));
        a.setStatus(status);
        return announcementRepository.saveAndFlush(a);
    }

    private AnnouncementEntity published(UUID travelerId, LocalDate departure) {
        return trip(travelerId, departure, AnnouncementStatus.ACTIVE);
    }

    /** Ce que fait une affectation : contrôle, verrous et écriture dans une transaction validée pour de vrai. */
    private boolean assignInOwnTransaction(UUID tripId, UUID companyId, UUID carrierId, Runnable afterAssign) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            tx.executeWithoutResult(status -> {
                carriers.assign(tripId, companyId, carrierId);
                afterAssign.run();
            });
            return true;
        } catch (YadonyBusinessException e) {
            assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached");
            return false;
        }
    }

    @Test
    void concurrent_assignments_cannot_exceed_three() throws Exception {
        UserEntity carrier = persistUser("porteur", false);
        UserEntity companyA = persistUser("societe-a", true);
        UserEntity companyB = persistUser("societe-b", true);
        acceptedMember(companyA, carrier);
        acceptedMember(companyB, carrier);
        published(carrier.getId(), monday);
        published(carrier.getId(), monday.plusDays(1));
        AnnouncementEntity tripA = published(companyA.getId(), wednesday);
        AnnouncementEntity tripB = published(companyB.getId(), wednesday.plusDays(1));
        assertThat(weeklyCap.usedInWeekOf(carrier.getId(), wednesday)).isEqualTo(2);

        CountDownLatch firstPassed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = pool.submit(() -> assignInOwnTransaction(tripA.getId(), companyA.getId(),
                    carrier.getId(), () -> {
                        firstPassed.countDown();
                        await(release);
                    }));
            assertThat(firstPassed.await(60, TimeUnit.SECONDS)).isTrue();
            Future<Boolean> second = pool.submit(() -> assignInOwnTransaction(tripB.getId(), companyB.getId(),
                    carrier.getId(), () -> { }));
            awaitDoneOrBlockedOnLock(second);
            release.countDown();
            assertThat(first.get(60, TimeUnit.SECONDS)).as("la première affectation, à 3 dans la semaine").isTrue();
            assertThat(second.get(60, TimeUnit.SECONDS)).as("la seconde, refusée une fois la première validée")
                    .isFalse();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertThat(weeklyCap.usedInWeekOf(carrier.getId(), wednesday)).isEqualTo(3);
        assertThat(carrierOf(tripA.getId())).isEqualTo(carrier.getId());
        assertThat(carrierOf(tripB.getId())).isNull();
    }

    @Test
    void removed_carrier_frees_a_slot() {
        UserEntity carrier = persistUser("porteur", false);
        UserEntity company = persistUser("societe", true);
        acceptedMember(company, carrier);
        published(carrier.getId(), monday);
        published(carrier.getId(), monday.plusDays(6));
        AnnouncementEntity tripA = published(company.getId(), wednesday);
        AnnouncementEntity tripB = published(company.getId(), wednesday.plusDays(1));
        carriers.assign(tripA.getId(), company.getId(), carrier.getId());

        assertThatThrownBy(() -> carriers.assign(tripB.getId(), company.getId(), carrier.getId()))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached"));

        // Retiré du premier trajet : sa place de la semaine se libère, le second peut lui être confié.
        carriers.assign(tripA.getId(), company.getId(), null);
        assertThat(weeklyCap.usedInWeekOf(carrier.getId(), wednesday)).isEqualTo(2);
        carriers.assign(tripB.getId(), company.getId(), carrier.getId());

        assertThat(carrierOf(tripB.getId())).isEqualTo(carrier.getId());
        assertThat(weeklyCap.usedInWeekOf(carrier.getId(), wednesday)).isEqualTo(3);
    }

    @Test
    void carried_trips_count_for_the_carrier() {
        UserEntity carrier = persistUser("porteur", false);
        UserEntity company = persistUser("societe", true);
        UserEntity someoneElse = persistUser("autre", false);
        acceptedMember(company, carrier);
        published(carrier.getId(), monday);                               // créé, compte
        published(carrier.getId(), monday.plusDays(6));                   // créé, dimanche : compte
        trip(carrier.getId(), wednesday, AnnouncementStatus.DRAFT);       // brouillon jamais publié : ne compte pas
        published(carrier.getId(), monday.plusWeeks(1));                  // lundi suivant : autre semaine
        published(carrier.getId(), monday.minusDays(1));                  // dimanche précédent : autre semaine
        published(someoneElse.getId(), wednesday);                        // trajet d'un autre
        AnnouncementEntity carried = published(company.getId(), wednesday);
        carriers.assign(carried.getId(), company.getId(), carrier.getId()); // porté pour la société : compte

        assertThat(weeklyCap.usedInWeekOf(carrier.getId(), wednesday)).isEqualTo(3);
        assertThat(weeklyCap.usedInWeekOf(carrier.getId(), monday.plusWeeks(1))).isEqualTo(1);

        // Dépublié (repassé en brouillon) après une première publication : garde sa place, comme pour la limite
        // mensuelle ; le republier ne la reprend pas une seconde fois.
        jdbc.update("UPDATE announcements SET status = 'DRAFT' WHERE id = ?", carried.getId());
        assertThat(weeklyCap.usedInWeekOf(carrier.getId(), wednesday)).isEqualTo(3);
    }

    private UUID carrierOf(UUID tripId) {
        return jdbc.queryForObject("SELECT carrier_id FROM announcements WHERE id = ?", UUID.class, tripId);
    }

    private void awaitDoneOrBlockedOnLock(Future<Boolean> second) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            if (second.isDone()) {
                return;
            }
            Integer waiting = jdbc.queryForObject(
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                            + "AND datname = current_database()", Integer.class);
            if (waiting != null && waiting >= 1) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("La seconde affectation n'a ni fini ni attendu un verrou");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(120, TimeUnit.SECONDS)) {
                throw new IllegalStateException("verrou jamais libéré par le test");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

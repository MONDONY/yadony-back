package com.yadony.api.externalparcels;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.city.GeoNamesDataLoader;
import com.yadony.api.common.CompanyTestData;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.externalparcels.dto.CreateExternalParcelRequest;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.CapacityUnit;
import com.yadony.api.matching.TransportMode;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deux créations sur les derniers kilos d'un trajet, sur une vraie base (PostgreSQL embarqué, verrou de ligne réel,
 * chaque thread commite) : une seule passe, les kilos restants ne deviennent jamais négatifs, et le second refus est
 * {@code weight-exceeds-capacity} avec les kilos réellement restants.
 */
@SpringBootTest(properties = "yadony.external-parcels.enabled=true")
@ActiveProfiles("e2e")
class ExternalParcelCreationConcurrencyIT {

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
        registry.add("yadony.company.stores.enabled", () -> true);
    }

    @Autowired ExternalParcelService service;
    @Autowired TripPort trips;
    @Autowired ExternalParcelRepository parcels;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean StorageService storage;
    // Import de dizaines de milliers de villes au démarrage, inutile ici.
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private UserEntity owner;
    private AnnouncementEntity trip;

    @BeforeEach
    void setUp() {
        CompanyTestData.wipe(jdbc);
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-extparcel-conc-" + UUID.randomUUID());
        u.setUsername("conc" + UUID.randomUUID().toString().substring(0, 8));
        u.setFirstName("Kone");
        u.setLastName("Transports");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        owner = userRepository.saveAndFlush(u);
        trip = persistTrip("3.00");
    }

    @AfterEach
    void wipe() {
        CompanyTestData.wipe(jdbc);
    }

    /**
     * Chevauchement prouvé : la première création garde sa transaction ouverte (verrou du trajet tenu), la seconde
     * part alors dans un autre thread et doit attendre ce verrou. À la libération, elle lit les kilos restants
     * après le commit de la première, pas l'état qu'elle avait vu avant d'attendre.
     */
    @Test
    void twoCreationsOnLastKilos_onlyOneSucceeds_availableKgNeverNegative() throws Exception {
        CountDownLatch created = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> {
                TransactionTemplate tx = new TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tx.executeWithoutResult(status -> {
                    service.create(trip.getId(), owner.getId(), request("2.00"));
                    created.countDown();
                    await(release);
                });
            });
            assertThat(created.await(60, TimeUnit.SECONDS)).isTrue();
            Future<Object> second = pool.submit(() -> attempt("2.00"));
            awaitBlockedOnLock(second);
            assertThat(second.isDone()).as("la seconde création attend le verrou du trajet").isFalse();
            release.countDown();
            first.get(60, TimeUnit.SECONDS);

            assertThat(second.get(60, TimeUnit.SECONDS)).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                assertThat(e.getErrorCode()).isEqualTo("weight-exceeds-capacity");
                assertThat(e.getProperties().get("remainingKg")).isNotNull();
                assertThat(new BigDecimal(e.getProperties().get("remainingKg").toString())).isEqualByComparingTo("1");
            });
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertOneParcelAndKilosLeft("1.00");
    }

    /**
     * Le trajet est déjà dans la session de la seconde transaction (droits lus avant la création) : après l'attente
     * du verrou, le port doit relire les kilos, pas rendre l'instance d'avant. Sans cela, 2 kg + 2 kg sur 3 kg passent.
     */
    @Test
    void creationAfterAssertCanAct_stillSeesTheKilosTakenWhileWaiting() throws Exception {
        CountDownLatch created = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> {
                TransactionTemplate tx = new TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tx.executeWithoutResult(status -> {
                    service.create(trip.getId(), owner.getId(), request("2.00"));
                    created.countDown();
                    await(release);
                });
            });
            assertThat(created.await(60, TimeUnit.SECONDS)).isTrue();
            Future<Object> second = pool.submit(() -> {
                TransactionTemplate tx = new TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                try {
                    tx.executeWithoutResult(status -> {
                        // Charge le trajet dans la session AVANT le verrou, comme le ferait n'importe quel appelant du port.
                        trips.assertCanAct(trip.getId(), owner.getId(), TripPort.Side.DEPARTURE);
                        service.create(trip.getId(), owner.getId(), request("2.00"));
                    });
                    return "OK";
                } catch (YadonyBusinessException e) {
                    return e;
                }
            });
            awaitBlockedOnLock(second);
            assertThat(second.isDone()).as("la seconde création attend le verrou du trajet").isFalse();
            release.countDown();
            first.get(60, TimeUnit.SECONDS);

            assertThat(second.get(60, TimeUnit.SECONDS)).isInstanceOfSatisfying(YadonyBusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo("weight-exceeds-capacity"));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertOneParcelAndKilosLeft("1.00");
    }

    /** Deux threads lancés ensemble : quel que soit l'ordre, un colis passe et l'autre est refusé. */
    @Test
    void twoSimultaneousCreations_neverOversellTheLastKilos() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Object>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> {
                    await(go);
                    return attempt("2.00");
                }));
            }
            go.countDown();
            long created = 0;
            long refused = 0;
            for (Future<Object> result : results) {
                Object outcome = result.get(60, TimeUnit.SECONDS);
                if (outcome instanceof YadonyBusinessException e) {
                    assertThat(e.getErrorCode()).isEqualTo("weight-exceeds-capacity");
                    refused++;
                } else {
                    created++;
                }
            }
            assertThat(created).isEqualTo(1);
            assertThat(refused).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertOneParcelAndKilosLeft("1.00");
    }

    private void assertOneParcelAndKilosLeft(String expected) {
        assertThat(parcels.findByAnnouncementIdOrderByCreatedAtDesc(trip.getId())).hasSize(1);
        BigDecimal left = announcementRepository.findById(trip.getId()).orElseThrow().getAvailableKg();
        assertThat(left).isEqualByComparingTo(expected);
        assertThat(left.signum()).isGreaterThanOrEqualTo(0);
    }

    /** Création complète (sa propre transaction) : « OK », ou le refus métier. */
    private Object attempt(String kg) {
        try {
            service.create(trip.getId(), owner.getId(), request(kg));
            return "OK";
        } catch (YadonyBusinessException e) {
            return e;
        }
    }

    private CreateExternalParcelRequest request(String kg) {
        return new CreateExternalParcelRequest("external_parcels/" + trip.getId() + "/1_abc.jpg", new BigDecimal(kg),
                "Vêtements & tissus", "Awa Diallo", "+33612345678", "Moussa Traore", "+221771234567");
    }

    private AnnouncementEntity persistTrip(String kg) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(owner.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureCountryCode("FR");
        a.setArrivalCountryCode("SN");
        a.setDepartureDate(LocalDate.now().plusDays(7));
        a.setTransportMode(TransportMode.PLANE);
        a.setCapacityUnit(CapacityUnit.KG_EXACT);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Dakar Centre");
        a.setDeliveryLat(new BigDecimal("14.693000"));
        a.setDeliveryLng(new BigDecimal("-17.447000"));
        a.setAvailableKg(new BigDecimal(kg));
        a.setTotalKg(new BigDecimal(kg));
        a.setPricePerKg(new BigDecimal("5.00"));
        a.setStatus(AnnouncementStatus.ACTIVE);
        return announcementRepository.saveAndFlush(a);
    }

    private void awaitBlockedOnLock(Future<Object> second) throws InterruptedException {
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
        throw new AssertionError("La seconde création n'a ni fini ni attendu un verrou");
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

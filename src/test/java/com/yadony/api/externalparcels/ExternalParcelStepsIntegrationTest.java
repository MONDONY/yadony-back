package com.yadony.api.externalparcels;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.city.GeoNamesDataLoader;
import com.yadony.api.common.AuditLogEntity;
import com.yadony.api.common.AuditLogRepository;
import com.yadony.api.common.CompanyTestData;
import com.yadony.api.common.StorageService;
import com.yadony.api.company.CompanyMemberEntity;
import com.yadony.api.company.CompanyMemberRepository;
import com.yadony.api.company.CompanyMemberRole;
import com.yadony.api.company.CompanyMemberStatus;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Étapes d'un colis hors Yadony par HTTP (remise, arrivée, livraison, retour, annulation), arrivée du trajet
 * (« mark-arrived », « Je suis arrivé » au magasin d'arrivée, lot « Remettre les colis ») et garde-fous d'annulation
 * et de suppression du trajet. Sur PostgreSQL embarqué : verrous du colis et du trajet réels.
 */
@SpringBootTest(properties = "yadony.external-parcels.enabled=true")
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class ExternalParcelStepsIntegrationTest {

    private static final String OWNER_UID = "uid-extsteps-owner";
    private static final String DEPARTURE_KEEPER_UID = "uid-extsteps-dep-keeper";
    private static final String ARRIVAL_KEEPER_UID = "uid-extsteps-arr-keeper";
    private static final String STRANGER_UID = "uid-extsteps-stranger";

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
        registry.add("yadony.company.stores.enabled", () -> true);
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired com.yadony.api.matching.AnnouncementService announcementService;
    @Autowired com.yadony.api.matching.TripCompletionSweepJob completionSweep;
    @Autowired com.yadony.api.matching.AnnouncementCompletionListener completionListener;
    @Autowired StoreRepository storeRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired ExternalParcelRepository parcels;
    @Autowired ExternalParcelEventRepository events;
    @Autowired AuditLogRepository auditLogs;
    @Autowired ExternalParcelsProperties properties;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean StorageService storage;
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private UserEntity owner;
    private UserEntity departureKeeper;
    private UserEntity arrivalKeeper;
    private StoreEntity departureStore;
    private StoreEntity arrivalStore;
    private AnnouncementEntity trip;

    @BeforeEach
    void setUp() {
        cleanUp();
        owner = persistUser(OWNER_UID, "owner");
        departureKeeper = persistUser(DEPARTURE_KEEPER_UID, "depkeeper");
        arrivalKeeper = persistUser(ARRIVAL_KEEPER_UID, "arrkeeper");
        persistUser(STRANGER_UID, "stranger");
        departureStore = storeRepository.saveAndFlush(new StoreEntity(owner.getId(), "Paris 18e", "12 rue Marcadet",
                "Paris", "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"), "+33612345600",
                "Europe/Paris", "{}"));
        arrivalStore = storeRepository.saveAndFlush(new StoreEntity(owner.getId(), "Dakar Plateau", "1 avenue Senghor",
                "Dakar", "SN", new BigDecimal("14.693000"), new BigDecimal("-17.447000"), "+221771234500",
                "Africa/Dakar", "{}"));
        attachKeeper(departureKeeper, departureStore);
        attachKeeper(arrivalKeeper, arrivalStore);
        trip = persistTrip("10.00");
        when(storage.generatePresignedUrl(anyString(), any())).thenAnswer(i -> "https://signed.test/" + i.getArgument(0));
    }

    @AfterEach
    void wipe() {
        cleanUp();
    }

    private void cleanUp() {
        jdbc.update("DELETE FROM rematch_suggestions");
        jdbc.update("DELETE FROM cancellations");
        CompanyTestData.wipe(jdbc);
    }

    // ── Livraison ───────────────────────────────────────────────────────────

    @Test
    void deliver_fromArrived_setsDeliveredAndClearsQuestion() throws Exception {
        UUID id = createAs(OWNER_UID);
        step(OWNER_UID, id, "arrive").andExpect(status().isOk());

        step(OWNER_UID, id, "deliver")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"))
                .andExpect(jsonPath("$.deliveredAt").isNotEmpty());

        ExternalParcelEntity parcel = parcels.findById(id).orElseThrow();
        assertThat(parcel.getStatus()).isEqualTo(ExternalParcelStatus.DELIVERED);
        assertThat(parcel.getDeliveredAt()).isNotNull();
        assertThat(parcel.getDeliveryQuestionDueAt()).isNull();
        assertThat(stepTypes(id)).containsExactly(ExternalParcelEventType.CREATED, ExternalParcelEventType.ARRIVED,
                ExternalParcelEventType.DELIVERED);
        assertThat(auditActions(id)).contains("DELIVERED");
        // Kilos gardés : un colis livré a voyagé sur ce trajet.
        assertThat(availableKg()).isEqualByComparingTo("8.00");
    }

    @Test
    void deliver_fromWithTraveler_returns409() throws Exception {
        UUID id = createAs(OWNER_UID);

        step(OWNER_UID, id, "deliver")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("external-parcel-invalid-transition"))
                .andExpect(jsonPath("$.parcelStatus").value("WITH_TRAVELER"))
                .andExpect(jsonPath("$.detail").value(
                        "Cette étape n'est pas possible : le colis est encore chez le voyageur."));
        mockMvc.perform(post("/external-parcels/{id}/deliver", id).with(as(OWNER_UID))
                        .header("Accept-Language", "en"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(
                        "This step is not possible: the parcel is still with the traveler."));

        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.WITH_TRAVELER);
        assertThat(stepTypes(id)).containsExactly(ExternalParcelEventType.CREATED);
    }

    @Test
    void arrivalStorekeeper_canDeliver_departureStorekeeper_cannot() throws Exception {
        trip.setDepartureStoreId(departureStore.getId());
        trip.setArrivalStoreId(arrivalStore.getId());
        announcementRepository.saveAndFlush(trip);
        UUID id = createAs(OWNER_UID);
        step(ARRIVAL_KEEPER_UID, id, "arrive").andExpect(status().isOk());

        step(DEPARTURE_KEEPER_UID, id, "deliver").andExpect(status().isForbidden());
        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.ARRIVED);

        step(ARRIVAL_KEEPER_UID, id, "deliver").andExpect(status().isOk());
        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.DELIVERED);
        assertThat(events.findByExternalParcelIdOrderByOccurredAtAsc(id)).last().satisfies(e -> {
            assertThat(e.getActorId()).isEqualTo(arrivalKeeper.getId());
            assertThat(e.getStoreId()).isEqualTo(arrivalStore.getId());
        });
    }

    @Test
    void stranger_cannotActOnAParcel() throws Exception {
        UUID id = createAs(OWNER_UID);

        step(STRANGER_UID, id, "arrive").andExpect(status().isForbidden());
        step(STRANGER_UID, id, "return").andExpect(status().isForbidden());
        step(STRANGER_UID, id, "cancel").andExpect(status().isForbidden());

        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.WITH_TRAVELER);
    }

    @Test
    void unknownParcel_returns404() throws Exception {
        step(OWNER_UID, UUID.randomUUID(), "deliver")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("external-parcel-not-found"));
    }

    // ── Arrivée ─────────────────────────────────────────────────────────────

    @Test
    void arrive_setsQuestionDueAt24hLater() throws Exception {
        UUID id = createAs(OWNER_UID);

        step(OWNER_UID, id, "arrive")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ARRIVED"));

        ExternalParcelEntity parcel = parcels.findById(id).orElseThrow();
        assertThat(parcel.getArrivedAt()).isNotNull();
        assertThat(Duration.between(parcel.getArrivedAt(), parcel.getDeliveryQuestionDueAt()))
                .isEqualTo(properties.deliveryQuestionDelay()).isEqualTo(Duration.ofHours(24));
    }

    @Test
    void arrive_fromAtDepartureStore_returns409() throws Exception {
        UUID id = createAtDepartureStore();

        step(OWNER_UID, id, "arrive")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("external-parcel-invalid-transition"));
    }

    @Test
    void markArrived_onTripWithOnlyExternalParcels_succeedsAndArrivesThem() throws Exception {
        UUID first = createAs(OWNER_UID);
        UUID second = createAs(OWNER_UID);

        mockMvc.perform(post("/announcements/{id}/mark-arrived", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isOk());
        awaitParcel(first, ExternalParcelStatus.ARRIVED);
        awaitParcel(second, ExternalParcelStatus.ARRIVED);

        for (UUID id : List.of(first, second)) {
            ExternalParcelEntity parcel = parcels.findById(id).orElseThrow();
            assertThat(parcel.getStatus()).isEqualTo(ExternalParcelStatus.ARRIVED);
            assertThat(parcel.getDeliveryQuestionDueAt()).isEqualTo(parcel.getArrivedAt().plusHours(24));
            assertThat(events.findByExternalParcelIdOrderByOccurredAtAsc(id)).last()
                    .satisfies(e -> assertThat(e.getType()).isEqualTo(ExternalParcelEventType.ARRIVED));
        }
        // Même horodatage pour tout le trajet.
        assertThat(parcels.findById(first).orElseThrow().getArrivedAt())
                .isEqualTo(parcels.findById(second).orElseThrow().getArrivedAt());
        // Fermé aux nouveaux colis mais pas terminé : les colis hors Yadony arrivés restent à livrer, le trajet reste
        // « En cours » (l'app y propose leur livraison), jamais rangé dans l'historique avant eux.
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.IN_PROGRESS);
        step(OWNER_UID, first, "deliver").andExpect(status().isOk());
        // Le contrôle de fin du trajet est asynchrone : on laisse passer sa fenêtre avant de constater qu'il n'a rien fait.
        Thread.sleep(500);
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.IN_PROGRESS);
        // Le dernier colis clos (livré ou rendu) termine le trajet.
        step(OWNER_UID, second, "return").andExpect(status().isOk());
        awaitTrip(AnnouncementStatus.COMPLETED);
        assertThat(auditLogs.findAll()).anySatisfy(a -> {
            assertThat(a.getAction()).isEqualTo("ANNOUNCEMENT_COMPLETED");
            assertThat(a.getActorId()).isEqualTo(trip.getId());
        });
    }

    @Test
    void departureTime_onTripWithOnlyExternalParcelsOnBoard_keepsTripInProgressUntilTheyAreDelivered()
            throws Exception {
        UUID id = createAs(OWNER_UID);
        // Départ passé : la tâche horaire du départ bascule le trajet.
        trip = announcementRepository.findById(trip.getId()).orElseThrow();
        trip.setDepartureDate(LocalDate.now().minusDays(1));
        announcementRepository.saveAndFlush(trip);

        announcementService.triggerInProgressTransitions();

        // Avant : COMPLETED (DEPARTURE_NO_ACCEPTED_BIDS), trajet dans l'historique et plus de « Je suis arrivé ».
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.IN_PROGRESS);
        mockMvc.perform(post("/announcements/{id}/mark-arrived", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isOk());
        awaitParcel(id, ExternalParcelStatus.ARRIVED);
        step(OWNER_UID, id, "deliver").andExpect(status().isOk());
        awaitTrip(AnnouncementStatus.COMPLETED);
    }

    // ── Rattrapage de la fin des trajets ────────────────────────────────────

    /** Trajet parti il y a {@code departedDaysAgo} jours, « En cours », colis arrivé il y a {@code arrivedDaysAgo} jours. */
    private UUID arrivedOnDepartedTrip(int departedDaysAgo, int arrivedDaysAgo) throws Exception {
        UUID id = createAs(OWNER_UID);
        step(OWNER_UID, id, "arrive").andExpect(status().isOk());
        jdbc.update("UPDATE announcements SET status = 'IN_PROGRESS', departure_date = ? WHERE id = ?",
                LocalDate.now().minusDays(departedDaysAgo), trip.getId());
        jdbc.update("UPDATE external_parcels SET arrived_at = ? WHERE id = ?",
                java.time.LocalDateTime.now(ZoneOffset.UTC).minusDays(arrivedDaysAgo), id);
        return id;
    }

    @Test
    void sweep_completesATripWhoseLastExternalParcelClosedWithoutItsEvent_andLeavesOtherTripsAlone()
            throws Exception {
        UUID id = arrivedOnDepartedTrip(2, 1);
        // Fin asynchrone perdue (arrêt de l'appli) : le colis est livré, aucun événement n'a terminé le trajet.
        jdbc.update("UPDATE external_parcels SET status = 'DELIVERED', delivered_at = now() WHERE id = ?", id);
        AnnouncementEntity other = persistTrip("10.00");
        jdbc.update("UPDATE announcements SET status = 'IN_PROGRESS' WHERE id = ?", other.getId());

        completionSweep.run();

        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.COMPLETED);
        // Un trajet sans colis hors Yadony n'est jamais touché par ce rattrapage.
        assertThat(announcementRepository.findById(other.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.IN_PROGRESS);
        assertThat(auditLogs.findAll()).filteredOn(a -> "ANNOUNCEMENT_COMPLETED".equals(a.getAction()) && trip.getId().equals(a.getActorId()))
                .singleElement().satisfies(a -> assertThat(a.getPayload()).containsEntry("trigger",
                        "COMPLETION_SWEEP"));
    }

    @Test
    void sweep_parcelArrivedLongAgoAndNeverAnswered_noLongerHoldsTheTrip_butKeepsItsQuestion() throws Exception {
        UUID stale = arrivedOnDepartedTrip(40, 35);

        completionSweep.run();

        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.COMPLETED);
        ExternalParcelEntity parcel = parcels.findById(stale).orElseThrow();
        assertThat(parcel.getStatus()).isEqualTo(ExternalParcelStatus.ARRIVED);
        assertThat(parcel.getDeliveryQuestionDueAt()).isNotNull();
        // La question reste posée et sa réponse reste acceptée sur le trajet terminé.
        step(OWNER_UID, stale, "deliver").andExpect(status().isOk());
    }

    @Test
    void sweep_parcelArrivedRecently_stillHoldsAnOldTrip() throws Exception {
        arrivedOnDepartedTrip(40, 10);

        completionSweep.run();

        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.IN_PROGRESS);
    }

    @Test
    void concurrentCompletions_completeTheTripOnce_withASingleAudit() throws Exception {
        UUID id = arrivedOnDepartedTrip(2, 1);
        jdbc.update("UPDATE external_parcels SET status = 'DELIVERED', delivered_at = now() WHERE id = ?", id);

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        try {
            List<java.util.concurrent.Future<Boolean>> results = new java.util.ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return completionListener.completeIfDone(trip.getId());
                }));
            }
            start.countDown();
            int completed = 0;
            for (java.util.concurrent.Future<Boolean> r : results) {
                completed += r.get(30, java.util.concurrent.TimeUnit.SECONDS) ? 1 : 0;
            }
            assertThat(completed).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(auditLogs.findAll()).filteredOn(a -> "ANNOUNCEMENT_COMPLETED".equals(a.getAction()) && trip.getId().equals(a.getActorId())).hasSize(1);
    }

    @Test
    void markArrived_twice_isIdempotentForExternalParcels() throws Exception {
        UUID id = createAs(OWNER_UID);
        mockMvc.perform(post("/announcements/{id}/mark-arrived", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isOk());
        awaitParcel(id, ExternalParcelStatus.ARRIVED);
        var firstArrival = parcels.findById(id).orElseThrow().getArrivedAt();

        // Le colis est arrivé : plus rien d'« en route », le second appel est refusé comme sans colis.
        mockMvc.perform(post("/announcements/{id}/mark-arrived", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isUnprocessableEntity());

        assertThat(parcels.findById(id).orElseThrow().getArrivedAt()).isEqualTo(firstArrival);
        assertThat(stepTypes(id)).containsExactly(ExternalParcelEventType.CREATED, ExternalParcelEventType.ARRIVED);
    }

    @Test
    void markArrived_withOnlyParcelsStillAtDepartureStore_returns422NoParcelDeparted() throws Exception {
        UUID id = createAtDepartureStore();

        mockMvc.perform(post("/announcements/{id}/mark-arrived", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("trip/no-parcel-departed"));

        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.AT_DEPARTURE_STORE);
    }

    @Test
    void markArrived_withoutAnyParcel_stillReturns422NoActiveParcel() throws Exception {
        mockMvc.perform(post("/announcements/{id}/mark-arrived", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("trip/no-active-parcel"));
    }

    @Test
    void arrivedBatch_withArrivalStoreAndOnlyExternalParcels_arrivesThem() throws Exception {
        trip.setArrivalStoreId(arrivalStore.getId());
        announcementRepository.saveAndFlush(trip);
        UUID id = createAs(OWNER_UID);

        mockMvc.perform(post("/tracking/announcements/{id}/arrived", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isOk());

        awaitParcel(id, ExternalParcelStatus.ARRIVED);
    }

    // ── Remise au voyageur ──────────────────────────────────────────────────

    @Test
    void handover_fromAtDepartureStore_movesToWithTraveler() throws Exception {
        UUID id = createAtDepartureStore();

        step(DEPARTURE_KEEPER_UID, id, "handover")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("WITH_TRAVELER"));

        assertThat(events.findByExternalParcelIdOrderByOccurredAtAsc(id)).last().satisfies(e -> {
            assertThat(e.getType()).isEqualTo(ExternalParcelEventType.HANDED_TO_TRAVELER);
            assertThat(e.getStoreId()).isEqualTo(departureStore.getId());
        });
        step(DEPARTURE_KEEPER_UID, id, "handover").andExpect(status().isConflict());
    }

    @Test
    void handoverBatch_movesAtDepartureStoreParcelsToWithTraveler_once() throws Exception {
        UUID id = createAtDepartureStore();

        mockMvc.perform(post("/tracking/announcements/{id}/handover-to-carrier", trip.getId())
                        .with(as(DEPARTURE_KEEPER_UID)))
                .andExpect(status().isOk());
        awaitParcel(id, ExternalParcelStatus.WITH_TRAVELER);
        mockMvc.perform(post("/tracking/announcements/{id}/handover-to-carrier", trip.getId())
                        .with(as(DEPARTURE_KEEPER_UID)))
                .andExpect(status().isOk());
        Thread.sleep(500);

        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.WITH_TRAVELER);
        assertThat(events.findByExternalParcelIdOrderByOccurredAtAsc(id))
                .extracting(ExternalParcelEventEntity::getType)
                .containsExactly(ExternalParcelEventType.CREATED, ExternalParcelEventType.HANDED_TO_TRAVELER);
        assertThat(events.findByExternalParcelIdOrderByOccurredAtAsc(id)).last().satisfies(e -> {
            assertThat(e.getActorId()).isEqualTo(departureKeeper.getId());
            assertThat(e.getStoreId()).isEqualTo(departureStore.getId());
        });
    }

    // ── Retour et annulation ────────────────────────────────────────────────

    @Test
    void return_beforeArrival_releasesKg() throws Exception {
        UUID id = createAs(OWNER_UID);
        assertThat(availableKg()).isEqualByComparingTo("8.00");

        step(OWNER_UID, id, "return")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RETURNED"));

        assertThat(availableKg()).isEqualByComparingTo("10.00");
        assertThat(auditActions(id)).contains("RETURNED");
    }

    @Test
    void return_afterArrival_keepsKg() throws Exception {
        UUID id = createAs(OWNER_UID);
        step(OWNER_UID, id, "arrive").andExpect(status().isOk());

        step(ARRIVAL_KEEPER_UID, id, "return").andExpect(status().isForbidden());
        step(OWNER_UID, id, "return").andExpect(status().isOk());

        ExternalParcelEntity parcel = parcels.findById(id).orElseThrow();
        assertThat(parcel.getStatus()).isEqualTo(ExternalParcelStatus.RETURNED);
        assertThat(parcel.getDeliveryQuestionDueAt()).isNull();
        assertThat(availableKg()).isEqualByComparingTo("8.00");
    }

    @Test
    void return_beforeArrival_byArrivalStorekeeper_returns403() throws Exception {
        trip.setArrivalStoreId(arrivalStore.getId());
        announcementRepository.saveAndFlush(trip);
        UUID id = createAs(OWNER_UID);

        step(ARRIVAL_KEEPER_UID, id, "return").andExpect(status().isForbidden());

        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.WITH_TRAVELER);
        assertThat(availableKg()).isEqualByComparingTo("8.00");
    }

    @Test
    void cancel_beforeDeparture_releasesKg() throws Exception {
        UUID id = createAs(OWNER_UID);

        step(OWNER_UID, id, "cancel")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        assertThat(availableKg()).isEqualByComparingTo("10.00");
        assertThat(stepTypes(id)).containsExactly(ExternalParcelEventType.CREATED, ExternalParcelEventType.CANCELLED);
        step(OWNER_UID, id, "cancel").andExpect(status().isConflict());
    }

    @Test
    void cancel_onceTheTripIsUnderWay_returns409AndKeepsKg() throws Exception {
        UUID id = createAs(OWNER_UID);
        jdbc.update("UPDATE announcements SET status = 'IN_PROGRESS' WHERE id = ?", trip.getId());

        step(OWNER_UID, id, "cancel")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("external-parcel-invalid-transition"));

        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.WITH_TRAVELER);
        assertThat(availableKg()).isEqualByComparingTo("8.00");
    }

    @Test
    void cancel_afterTheDepartureDay_returns409() throws Exception {
        UUID id = createAs(OWNER_UID);
        jdbc.update("UPDATE announcements SET departure_date = ? WHERE id = ?", LocalDate.now().minusDays(2),
                trip.getId());

        step(OWNER_UID, id, "cancel").andExpect(status().isConflict());
    }

    @Test
    void cancel_byArrivalStorekeeper_returns403() throws Exception {
        trip.setArrivalStoreId(arrivalStore.getId());
        announcementRepository.saveAndFlush(trip);
        UUID id = createAs(OWNER_UID);

        step(ARRIVAL_KEEPER_UID, id, "cancel").andExpect(status().isForbidden());
    }

    // ── Garde-fous du trajet ────────────────────────────────────────────────

    @Test
    void cancelTrip_withLiveExternalParcel_returns409TripHasParcels() throws Exception {
        createAs(OWNER_UID);

        mockMvc.perform(post("/cancellations").with(as(OWNER_UID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("announcementId", trip.getId().toString(),
                                "reason", "PERSONAL"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("trip-has-parcels"));

        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.ACTIVE);
    }

    @Test
    void cancelTrip_withOnlyReturnedOrCancelledExternalParcels_isNotBlockedByThem() throws Exception {
        UUID returned = createAs(OWNER_UID);
        step(OWNER_UID, returned, "return").andExpect(status().isOk());
        UUID cancelled = createAs(OWNER_UID);
        step(OWNER_UID, cancelled, "cancel").andExpect(status().isOk());

        mockMvc.perform(post("/cancellations").with(as(OWNER_UID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("announcementId", trip.getId().toString(),
                                "reason", "PERSONAL"))))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain("trip-has-parcels"));
    }

    @Test
    void deleteDraft_withLiveExternalParcel_returns409() throws Exception {
        createAs(OWNER_UID);
        jdbc.update("UPDATE announcements SET status = 'DRAFT' WHERE id = ?", trip.getId());

        mockMvc.perform(delete("/announcements/{id}", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("deletion-impossible"));

        assertThat(announcementRepository.findById(trip.getId())).isPresent();
    }

    @Test
    void deleteActiveTrip_withArrivedExternalParcel_returns409() throws Exception {
        UUID id = createAs(OWNER_UID);
        step(OWNER_UID, id, "arrive").andExpect(status().isOk());

        mockMvc.perform(delete("/announcements/{id}", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("deletion-impossible"));
    }

    @Test
    void deleteActiveTrip_withOnlyDeliveredExternalParcel_succeeds() throws Exception {
        UUID id = createAs(OWNER_UID);
        step(OWNER_UID, id, "arrive").andExpect(status().isOk());
        step(OWNER_UID, id, "deliver").andExpect(status().isOk());

        mockMvc.perform(delete("/announcements/{id}", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isNoContent());
    }

    // ── Aides ───────────────────────────────────────────────────────────────

    private UUID createAs(String uid) throws Exception {
        String json = mockMvc.perform(post("/announcements/{id}/external-parcels", trip.getId()).with(as(uid))
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body())))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(objectMapper.readTree(json).get("id").asText());
    }

    private UUID createAtDepartureStore() throws Exception {
        trip.setDepartureStoreId(departureStore.getId());
        announcementRepository.saveAndFlush(trip);
        UUID id = createAs(DEPARTURE_KEEPER_UID);
        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.AT_DEPARTURE_STORE);
        return id;
    }

    /** Les lots du trajet (arrivée, remise) passent aux colis hors Yadony après le commit, en asynchrone. */
    private void awaitParcel(UUID parcelId, ExternalParcelStatus status) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(parcels.findById(parcelId).orElseThrow().getStatus()).isEqualTo(status));
    }

    /** La fin du trajet suit la clôture du dernier colis, en asynchrone. */
    private void awaitTrip(AnnouncementStatus status) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus()).isEqualTo(status));
    }

    private ResultActions step(String uid, UUID parcelId, String step) throws Exception {
        return mockMvc.perform(post("/external-parcels/{id}/" + step, parcelId).with(as(uid)));
    }

    private List<ExternalParcelEventType> stepTypes(UUID parcelId) {
        return events.findByExternalParcelIdOrderByOccurredAtAsc(parcelId).stream()
                .map(ExternalParcelEventEntity::getType).toList();
    }

    private List<String> auditActions(UUID parcelId) {
        return auditLogs.findAll().stream()
                .filter(a -> "EXTERNAL_PARCEL".equals(a.getEntityType()) && parcelId.equals(a.getEntityId()))
                .map(AuditLogEntity::getAction).toList();
    }

    private BigDecimal availableKg() {
        return announcementRepository.findById(trip.getId()).orElseThrow().getAvailableKg();
    }

    private Map<String, Object> body() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("photoKey", "external_parcels/" + trip.getId() + "/1_abc.jpg");
        body.put("weightKg", new BigDecimal("2"));
        body.put("contentCategory", "Vêtements & tissus");
        body.put("senderName", "Awa Diallo");
        body.put("senderPhone", "+33612345678");
        body.put("recipientName", "Moussa Traore");
        body.put("recipientPhone", "+221771234567");
        return body;
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private void attachKeeper(UserEntity keeper, StoreEntity store) {
        CompanyMemberEntity link = new CompanyMemberEntity(owner.getId(), keeper.getId(),
                OffsetDateTime.now(ZoneOffset.UTC), CompanyMemberRole.STOREKEEPER, store.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        memberRepository.saveAndFlush(link);
    }

    private UserEntity persistUser(String uid, String username) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setFirstName(username);
        u.setLastName("Test");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        return userRepository.saveAndFlush(u);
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
}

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
import com.yadony.api.externalparcels.events.ExternalDeliveryQuestionEvent;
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
import org.junit.jupiter.api.Nested;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Question bloquante « Avez-vous livré le colis de X ? » d'un colis hors Yadony arrivé : liste « à confirmer »
 * ({@code GET /me/pending-confirmations}, kind {@code ASK_EXTERNAL_DELIVERY}), réponse
 * ({@code POST /external-parcels/{id}/delivery-answer}) et relance push de la tâche planifiée. Sur PostgreSQL
 * embarqué : verrous du colis réels.
 */
@SpringBootTest(properties = {"yadony.external-parcels.enabled=true", "yadony.external-parcels.cron=-"})
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@RecordApplicationEvents
// Pause de nuit neutralisée (début = fin) : la relance part à toute heure, le test ne dépend pas de l'heure à
// laquelle il tourne. La pause elle-même est couverte par ExternalDeliveryQuestionSchedulerTest.
@TestPropertySource(properties = {"yadony.handover-declarations.enabled=true",
        "yadony.handover-declarations.quiet-start=00:00", "yadony.handover-declarations.quiet-end=00:00"})
class ExternalDeliveryQuestionIT {

    private static final String OWNER_UID = "uid-extq-owner";
    private static final String CARRIER_UID = "uid-extq-carrier";
    private static final String ARRIVAL_KEEPER_UID = "uid-extq-arr-keeper";
    private static final String STRANGER_UID = "uid-extq-stranger";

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
    @Autowired StoreRepository storeRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired ExternalParcelRepository parcels;
    @Autowired AuditLogRepository auditLogs;
    @Autowired ExternalParcelsProperties properties;
    @Autowired ExternalDeliveryQuestionScheduler scheduler;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationEvents applicationEvents;
    @MockitoBean StorageService storage;
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private UserEntity owner;
    private UserEntity carrier;
    private UserEntity arrivalKeeper;
    private AnnouncementEntity trip;

    @BeforeEach
    void setUp() {
        cleanUp();
        owner = persistUser(OWNER_UID, "owner");
        carrier = persistUser(CARRIER_UID, "carrier");
        arrivalKeeper = persistUser(ARRIVAL_KEEPER_UID, "arrkeeper");
        persistUser(STRANGER_UID, "stranger");
        StoreEntity arrivalStore = storeRepository.saveAndFlush(new StoreEntity(owner.getId(), "Dakar Plateau",
                "1 avenue Senghor", "Dakar", "SN", new BigDecimal("14.693000"), new BigDecimal("-17.447000"),
                "+221771234500", "Africa/Dakar", "{}"));
        CompanyMemberEntity link = new CompanyMemberEntity(owner.getId(), arrivalKeeper.getId(),
                OffsetDateTime.now(ZoneOffset.UTC), CompanyMemberRole.STOREKEEPER, arrivalStore.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        memberRepository.saveAndFlush(link);
        trip = persistTrip("10.00");
        trip.setArrivalStoreId(arrivalStore.getId());
        trip = announcementRepository.saveAndFlush(trip);
        jdbc.update("UPDATE announcements SET carrier_id = ? WHERE id = ?", carrier.getId(), trip.getId());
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

    // ── Liste « à confirmer » ───────────────────────────────────────────────

    @Test
    void pending_listsExternalQuestionAfter24h_notBefore() throws Exception {
        UUID id = arrivedParcel();

        // Arrivé à l'instant : la question n'est due que dans 24 h.
        pending(OWNER_UID).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));

        makeDue(id);

        pending(OWNER_UID)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].kind").value("ASK_EXTERNAL_DELIVERY"))
                .andExpect(jsonPath("$[0].externalParcelId").value(id.toString()))
                .andExpect(jsonPath("$[0].announcementId").value(trip.getId().toString()))
                .andExpect(jsonPath("$[0].bidId").doesNotExist())
                .andExpect(jsonPath("$[0].declarationId").doesNotExist())
                .andExpect(jsonPath("$[0].trackingNumber").value(parcels.findById(id).orElseThrow().getTrackingNumber()))
                .andExpect(jsonPath("$[0].counterpartName").value("Awa D."))
                .andExpect(jsonPath("$[0].counterpartInitials").value("AD"))
                .andExpect(jsonPath("$[0].recipientName").value("Moussa T."))
                .andExpect(jsonPath("$[0].arrivalCity").value("Dakar"))
                .andExpect(jsonPath("$[0].deliveryPlace").value("Dakar Centre"))
                .andExpect(jsonPath("$[0].parcelSummary").value("Vêtements & tissus · 2 kg"));
    }

    @Test
    void pending_isAskedOfTheCreatorAndTheCarrier_notOfStorekeepersNorStrangers() throws Exception {
        UUID id = arrivedParcel();
        makeDue(id);

        pending(OWNER_UID).andExpect(jsonPath("$.length()").value(1));
        pending(CARRIER_UID).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].kind").value("ASK_EXTERNAL_DELIVERY"));
        pending(ARRIVAL_KEEPER_UID).andExpect(jsonPath("$.length()").value(0));
        pending(STRANGER_UID).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void pending_isSortedByDueDate_oldestFirst() throws Exception {
        UUID recent = arrivedParcel();
        UUID oldest = arrivedParcel();
        jdbc.update("UPDATE external_parcels SET delivery_question_due_at = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusHours(1), recent);
        jdbc.update("UPDATE external_parcels SET delivery_question_due_at = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusHours(30), oldest);

        pending(OWNER_UID)
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].externalParcelId").value(oldest.toString()))
                .andExpect(jsonPath("$[1].externalParcelId").value(recent.toString()));
    }

    @Nested
    @TestPropertySource(properties = {"yadony.handover-declarations.enabled=false",
            "yadony.external-parcels.enabled=true"})
    class DeclarationsOff {

        @Autowired MockMvc offMvc;

        @Test
        void pending_flagDeclarationsOff_stillListsExternalQuestions() throws Exception {
            UUID id = arrivedParcel();
            makeDue(id);

            offMvc.perform(get("/me/pending-confirmations").with(as(OWNER_UID)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].kind").value("ASK_EXTERNAL_DELIVERY"))
                    .andExpect(jsonPath("$[0].externalParcelId").value(id.toString()));
        }
    }

    @Nested
    @TestPropertySource(properties = {"yadony.handover-declarations.enabled=false",
            "yadony.external-parcels.enabled=false"})
    class BothOff {

        @Autowired MockMvc offMvc;

        @Test
        void pending_bothFlagsOff_keepsTheFeatureDisabled404() throws Exception {
            offMvc.perform(get("/me/pending-confirmations").with(as(OWNER_UID)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("feature-disabled"));
        }
    }

    /**
     * Une seule connexion libre dans le pool : un appel qui en tient deux à la fois (lecture {@code REQUIRES_NEW}
     * ouverte dans une transaction qui garde la sienne) attend une connexion qui ne se libère pas, jusqu'au délai
     * d'Hikari, et la liste revient sans les questions hors Yadony. Avec le pool de production (20), 20 appels
     * simultanés se trouvent dans le même cas. Le pool de ce contexte a deux connexions (Flyway en demande deux au
     * démarrage) ; le test en tient une pendant l'appel.
     */
    @Nested
    @TestPropertySource(properties = {"yadony.handover-declarations.enabled=true",
            "yadony.external-parcels.enabled=true", "spring.datasource.hikari.maximum-pool-size=2",
            "spring.datasource.hikari.minimum-idle=0", "spring.datasource.hikari.connection-timeout=2000"})
    class OneFreeConnection {

        @Autowired MockMvc oneConnectionMvc;
        @Autowired javax.sql.DataSource oneConnectionDataSource;

        @Test
        void pending_withADueExternalQuestion_needsOneConnectionOnly() throws Exception {
            UUID id = arrivedParcel();
            makeDue(id);

            try (java.sql.Connection held = oneConnectionDataSource.getConnection()) {
                assertThat(held.isValid(1)).isTrue();
                oneConnectionMvc.perform(get("/me/pending-confirmations").with(as(OWNER_UID)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.length()").value(1))
                        .andExpect(jsonPath("$[0].externalParcelId").value(id.toString()));
                oneConnectionMvc.perform(get("/me/pending-confirmations").with(as(CARRIER_UID)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.length()").value(1));
            }
        }

        /**
         * « Je suis arrivé » : les colis hors Yadony passent arrivés après le commit. Écouteur synchrone, la requête
         * tenait encore sa connexion et la transaction des colis en attendait une seconde : délai expiré, colis restés
         * chez le voyageur, sans question de livraison. Asynchrone, l'écouteur attend que la requête rende la sienne.
         */
        @Test
        void tripArrival_withOneFreeConnection_stillArrivesTheExternalParcels() throws Exception {
            UUID id = createParcel();
            try (java.sql.Connection held = oneConnectionDataSource.getConnection()) {
                assertThat(held.isValid(1)).isTrue();
                oneConnectionMvc.perform(post("/announcements/{id}/mark-arrived", trip.getId()).with(as(OWNER_UID)))
                        .andExpect(status().isOk());
            }
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.ARRIVED));
        }
    }

    /**
     * Isolement en vraie transaction : le port des trajets échoue pendant la lecture des questions hors Yadony. Cette
     * lecture se fait après le commit de la transaction des déclarations ({@code listAndMarkSeen}, en deux temps) :
     * l'exception ne peut ni la marquer rollback-only (500 {@code UnexpectedRollbackException}) ni annuler la
     * consultation, et l'appel ne tient jamais deux connexions du pool à la fois.
     */
    @Nested
    @TestPropertySource(properties = {"yadony.handover-declarations.enabled=true",
            "yadony.external-parcels.enabled=true"})
    class PortFailure {

        @Autowired MockMvc failingMvc;
        @MockitoBean TripPort failingTrips;

        @Test
        void pending_externalPortFailing_stillReturns200_andMarksTheListAsSeen() throws Exception {
            // Un colis arrivé et à échéance, posé en SQL ; le port des trajets (qui lève) est interrogé pour les
            // trajets portés par le lecteur.
            jdbc.update("INSERT INTO external_parcels (id, announcement_id, created_by, trip_creator_id, tracking_number, "
                    + "public_token_hash, photo_key, weight_kg, content_category, status, delivery_question_due_at, "
                    + "created_at, updated_at) VALUES (gen_random_uuid(), ?, ?, ?, 'DON-PORTFAL1', ?, 'external_parcels/x.jpg', "
                    + "1, 'Vêtements', 'ARRIVED', ?, ?, ?)",
                    trip.getId(), owner.getId(), owner.getId(), "a".repeat(64), LocalDateTime.now(ZoneOffset.UTC).minusHours(1),
                    LocalDateTime.now(ZoneOffset.UTC), LocalDateTime.now(ZoneOffset.UTC));
            when(failingTrips.announcementIdsCarriedBy(any()))
                    .thenThrow(new IllegalStateException("port des trajets indisponible"));
            assertThat(jdbc.queryForObject("SELECT pending_confirmations_seen_at FROM users WHERE id = ?",
                    LocalDateTime.class, owner.getId())).isNull();

            failingMvc.perform(get("/me/pending-confirmations").with(as(OWNER_UID)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(0));

            // La consultation n'est pas annulée : la validation d'office des déclarations s'appuie sur elle.
            assertThat(jdbc.queryForObject("SELECT pending_confirmations_seen_at FROM users WHERE id = ?",
                    LocalDateTime.class, owner.getId())).isNotNull();
        }
    }

    // ── Réponse ─────────────────────────────────────────────────────────────

    @Test
    void answerNotYet_postponesBy24h() throws Exception {
        UUID id = arrivedParcel();
        makeDue(id);

        answer(OWNER_UID, id, "NOT_YET")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ARRIVED"));

        ExternalParcelEntity parcel = parcels.findById(id).orElseThrow();
        assertThat(parcel.getStatus()).isEqualTo(ExternalParcelStatus.ARRIVED);
        assertThat(Duration.between(LocalDateTime.now(ZoneOffset.UTC), parcel.getDeliveryQuestionDueAt()))
                .isBetween(properties.deliveryQuestionDelay().minusMinutes(5), properties.deliveryQuestionDelay());
        assertThat(auditActions(id)).contains("DELIVERY_QUESTION_POSTPONED");
        pending(OWNER_UID).andExpect(jsonPath("$.length()").value(0));
        pending(CARRIER_UID).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void answerDelivered_closesQuestion() throws Exception {
        UUID id = arrivedParcel();
        makeDue(id);

        answer(CARRIER_UID, id, "DELIVERED")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        ExternalParcelEntity parcel = parcels.findById(id).orElseThrow();
        assertThat(parcel.getStatus()).isEqualTo(ExternalParcelStatus.DELIVERED);
        assertThat(parcel.getDeliveredAt()).isNotNull();
        assertThat(parcel.getDeliveryQuestionDueAt()).isNull();
        // Celui qui répond ferme la question pour l'autre aussi.
        pending(OWNER_UID).andExpect(jsonPath("$.length()").value(0));
        pending(CARRIER_UID).andExpect(jsonPath("$.length()").value(0));
        // L'autre ne peut plus répondre : le colis n'est plus à l'état « arrivé ».
        answer(OWNER_UID, id, "DELIVERED").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("external-parcel-invalid-transition"));
    }

    @Test
    void answerReturned_returnsTheParcelToTheSender_andKeepsKg() throws Exception {
        UUID id = arrivedParcel();
        makeDue(id);

        answer(OWNER_UID, id, "RETURNED")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RETURNED"));

        ExternalParcelEntity parcel = parcels.findById(id).orElseThrow();
        assertThat(parcel.getStatus()).isEqualTo(ExternalParcelStatus.RETURNED);
        assertThat(parcel.getDeliveryQuestionDueAt()).isNull();
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getAvailableKg())
                .isEqualByComparingTo("8.00");
        pending(OWNER_UID).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void answer_onAParcelNotYetArrived_returns409() throws Exception {
        UUID id = createParcel();

        answer(OWNER_UID, id, "DELIVERED").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("external-parcel-invalid-transition"));
        answer(OWNER_UID, id, "NOT_YET").andExpect(status().isConflict());
        answer(OWNER_UID, id, "RETURNED").andExpect(status().isConflict());

        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.WITH_TRAVELER);
    }

    @Test
    void answer_byAStorekeeperOrAStranger_returns403() throws Exception {
        UUID id = arrivedParcel();
        makeDue(id);

        answer(ARRIVAL_KEEPER_UID, id, "DELIVERED").andExpect(status().isForbidden());
        answer(STRANGER_UID, id, "DELIVERED").andExpect(status().isForbidden());

        assertThat(parcels.findById(id).orElseThrow().getStatus()).isEqualTo(ExternalParcelStatus.ARRIVED);
    }

    @Test
    void answer_unknownParcelOrInvalidBody_isRejected() throws Exception {
        answer(OWNER_UID, UUID.randomUUID(), "DELIVERED").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("external-parcel-not-found"));

        UUID id = arrivedParcel();
        mockMvc.perform(post("/external-parcels/{id}/delivery-answer", id).with(as(OWNER_UID))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mockMvc.perform(post("/external-parcels/{id}/delivery-answer", id).with(as(OWNER_UID))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"answer\":\"MAYBE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    // ── Relance push ────────────────────────────────────────────────────────

    @Test
    void scheduler_sendsOnePushPerTrip_forAllItsDueParcels_idempotent() throws Exception {
        UUID due1 = arrivedParcel();
        UUID due2 = arrivedParcel();
        UUID notDue = arrivedParcel();
        makeDue(due1);
        makeDue(due2);

        scheduler.runAt(Instant.now());

        // Un seul événement pour le trajet, qui compte les deux colis dus.
        assertThat(questionEvents()).singleElement().satisfies(e -> {
            assertThat(e.announcementId()).isEqualTo(trip.getId());
            assertThat(e.arrivalCity()).isEqualTo("Dakar");
            assertThat(e.parcelIds()).containsExactlyInAnyOrder(due1, due2);
            // Le créateur et le porteur sont prévenus, jamais le magasinier.
            assertThat(e.recipientUserIds()).containsExactlyInAnyOrder(owner.getId(), carrier.getId());
        });
        // Chaque colis compté est marqué : il ne sera plus poussé pour cette échéance.
        assertThat(parcels.findById(due1).orElseThrow().getDeliveryQuestionNotifiedAt()).isNotNull();
        assertThat(parcels.findById(due2).orElseThrow().getDeliveryQuestionNotifiedAt()).isNotNull();
        assertThat(parcels.findById(notDue).orElseThrow().getDeliveryQuestionNotifiedAt()).isNull();

        // Second passage : rien de plus.
        scheduler.runAt(Instant.now().plusSeconds(60));
        assertThat(questionEvents()).hasSize(1);
    }

    @Test
    void scheduler_askingAgainAfterNotYet_onceTheNewDueDateIsPassed() throws Exception {
        UUID id = arrivedParcel();
        makeDue(id);
        scheduler.runAt(Instant.now());
        assertThat(questionEvents()).hasSize(1);

        answer(OWNER_UID, id, "NOT_YET").andExpect(status().isOk());
        // Reporté de 24 h : pas encore due une heure plus tard.
        scheduler.runAt(Instant.now().plus(Duration.ofHours(1)));
        assertThat(questionEvents()).hasSize(1);

        scheduler.runAt(Instant.now().plus(Duration.ofHours(25)));
        assertThat(questionEvents()).hasSize(2);
        scheduler.runAt(Instant.now().plus(Duration.ofHours(26)));
        assertThat(questionEvents()).hasSize(2);
    }

    @Test
    void scheduler_skipsAnsweredParcels_andParcelsStillWithTheTraveler() throws Exception {
        UUID delivered = arrivedParcel();
        makeDue(delivered);
        answer(OWNER_UID, delivered, "DELIVERED").andExpect(status().isOk());
        UUID withTraveler = createParcel();
        // Une échéance périmée ne suffit pas : seul un colis arrivé est interrogé.
        jdbc.update("UPDATE external_parcels SET delivery_question_due_at = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusHours(5), withTraveler);

        scheduler.runAt(Instant.now());

        assertThat(questionEvents()).isEmpty();
    }

    // ── Aides ───────────────────────────────────────────────────────────────

    private List<ExternalDeliveryQuestionEvent> questionEvents() {
        return applicationEvents.stream(ExternalDeliveryQuestionEvent.class).toList();
    }

    private ResultActions pending(String uid) throws Exception {
        return mockMvc.perform(get("/me/pending-confirmations").with(as(uid)));
    }

    private ResultActions answer(String uid, UUID parcelId, String answer) throws Exception {
        return mockMvc.perform(post("/external-parcels/{id}/delivery-answer", parcelId).with(as(uid))
                .contentType(MediaType.APPLICATION_JSON).content("{\"answer\":\"" + answer + "\"}"));
    }

    /** Colis créé puis arrivé : la question est due dans 24 h. */
    private UUID arrivedParcel() throws Exception {
        UUID id = createParcel();
        mockMvc.perform(post("/external-parcels/{id}/arrive", id).with(as(OWNER_UID))).andExpect(status().isOk());
        return id;
    }

    private UUID createParcel() throws Exception {
        String json = mockMvc.perform(post("/announcements/{id}/external-parcels", trip.getId()).with(as(OWNER_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body())))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(objectMapper.readTree(json).get("id").asText());
    }

    /** La question est due depuis une heure. */
    private void makeDue(UUID parcelId) {
        jdbc.update("UPDATE external_parcels SET delivery_question_due_at = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusHours(1), parcelId);
    }

    private List<String> auditActions(UUID parcelId) {
        return auditLogs.findAll().stream()
                .filter(a -> "EXTERNAL_PARCEL".equals(a.getEntityType()) && parcelId.equals(a.getEntityId()))
                .map(AuditLogEntity::getAction).toList();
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

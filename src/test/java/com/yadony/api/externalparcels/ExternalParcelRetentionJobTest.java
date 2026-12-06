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
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Anonymisation à 12 mois des colis hors Yadony ({@link ExternalParcelRetentionJob}) sur PostgreSQL embarqué : verrous
 * réels, schéma validé par Hibernate (V424), page publique et partage après effacement.
 */
@SpringBootTest(properties = {"yadony.external-parcels.enabled=true", "yadony.external-parcels.cron=-",
        "yadony.external-parcels.retention-cron=-"})
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class ExternalParcelRetentionJobTest {

    private static final String OWNER_UID = "uid-extret-owner";
    private static final String CARRIER_UID = "uid-extret-carrier";
    private static final String ARRIVAL_KEEPER_UID = "uid-extret-arr-keeper";
    private static final String STRANGER_UID = "uid-extret-stranger";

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
    @Autowired ExternalParcelRetentionJob job;
    @Autowired ExternalParcelEventRepository events;
    @Autowired JdbcTemplate jdbc;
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

    // ── Anonymisation ───────────────────────────────────────────────────────

    @Test
    void retention_anonymizesAfter365Days_keepsTrackingNumberAndEvents() throws Exception {
        UUID id = deliveredParcel();
        ExternalParcelEntity before = parcels.findById(id).orElseThrow();
        String token = before.getPublicToken();
        String photoKey = before.getPhotoKey();
        int stepsBefore = events.findByExternalParcelIdOrderByOccurredAtAsc(id).size();
        closedDaysAgo(id, 366);

        int anonymized = job.runAt(Instant.now());

        assertThat(anonymized).isEqualTo(1);
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM external_parcels WHERE id = ?", id);
        assertThat(row.get("sender_name_enc")).isNull();
        assertThat(row.get("sender_phone_enc")).isNull();
        assertThat(row.get("sender_phone_key")).isNull();
        assertThat(row.get("recipient_name_enc")).isNull();
        assertThat(row.get("recipient_phone_enc")).isNull();
        assertThat(row.get("recipient_phone_key")).isNull();
        assertThat(row.get("sender_user_id")).isNull();
        assertThat(row.get("recipient_user_id")).isNull();
        assertThat(row.get("photo_key")).isNull();
        assertThat(row.get("public_token_enc")).isNull();
        assertThat(row.get("anonymized_at")).isNotNull();
        // Ce qui reste : numéro de suivi, empreinte du jeton, poids, catégorie, étapes.
        assertThat(row.get("tracking_number")).isEqualTo(before.getTrackingNumber());
        assertThat(row.get("public_token_hash")).isEqualTo(before.getPublicTokenHash());
        assertThat(row.get("weight_kg")).isNotNull();
        assertThat(row.get("content_category")).isEqualTo("Vêtements & tissus");
        assertThat(events.findByExternalParcelIdOrderByOccurredAtAsc(id)).hasSize(stepsBefore);
        verify(storage).deleteFile(photoKey);
        AuditLogEntity audit = auditLogs.findAll().stream()
                .filter(a -> id.equals(a.getEntityId()) && "ANONYMIZED".equals(a.getAction())).findFirst().orElseThrow();
        assertThat(audit.getActorId()).isNull();
        assertThat(audit.getPayload().toString()).doesNotContain("Awa", "Diallo", "Moussa", "+33", "+221", token);

        // La page publique répond 410 ; le partage aussi, jamais un lien « /c/null ».
        mockMvc.perform(get("/c/{token}", token)).andExpect(status().isGone());
        mockMvc.perform(get("/external-parcels/{id}/share", id).with(as(OWNER_UID)))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("external-parcel-anonymized"))
                .andExpect(content().string(not(containsString("/c/"))));
        // L'équipe voit toujours le colis, sans photo ni coordonnées.
        mockMvc.perform(get("/announcements/{id}/external-parcels", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].trackingNumber").value(before.getTrackingNumber()))
                .andExpect(jsonPath("$[0].senderName").doesNotExist())
                .andExpect(jsonPath("$[0].photoUrl").doesNotExist());
    }

    @Test
    void retention_leavesRecentParcelsUntouched() throws Exception {
        UUID delivered = deliveredParcel();
        closedDaysAgo(delivered, 364);
        UUID cancelled = createParcel();
        mockMvc.perform(post("/external-parcels/{id}/cancel", cancelled).with(as(OWNER_UID))).andExpect(status().isOk());

        assertThat(job.runAt(Instant.now())).isZero();

        for (UUID id : List.of(delivered, cancelled)) {
            assertThat(parcels.findById(id).orElseThrow().getAnonymizedAt()).isNull();
            assertThat(parcels.findById(id).orElseThrow().getSenderName()).isEqualTo("Awa Diallo");
        }
        verify(storage, never()).deleteFile(anyString());
    }

    @Test
    void retention_countsFromTheClosingStep_notFromUpdatedAtNorCreatedAt() throws Exception {
        // Clos il y a 400 jours mais modifié hier (un rattachement fait avancer updated_at) : anonymisé.
        UUID closedLongAgo = deliveredParcel();
        closedDaysAgo(closedLongAgo, 400);
        jdbc.update("UPDATE external_parcels SET updated_at = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusDays(1), closedLongAgo);
        // Créé il y a 390 jours (plus de 12 mois, moins de 13) mais clos hier : conservé.
        UUID closedYesterday = deliveredParcel();
        jdbc.update("UPDATE external_parcels SET created_at = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusDays(390), closedYesterday);

        assertThat(job.runAt(Instant.now())).isEqualTo(1);

        assertThat(parcels.findById(closedLongAgo).orElseThrow().getAnonymizedAt()).isNotNull();
        assertThat(parcels.findById(closedYesterday).orElseThrow().getAnonymizedAt()).isNull();
    }

    @Test
    void retention_anonymizesNeverClosedParcels_createdMoreThanThirteenMonthsAgo() throws Exception {
        // Arrivé, jamais clos, créé il y a 396 jours (> 365 + 30) : anonymisé quel que soit son statut.
        UUID arrivedLongAgo = arrivedParcel();
        // Arrivé il y a 300 jours, ou chez le voyageur depuis 390 jours : en deçà de 13 mois, conservés.
        UUID arrivedRecently = arrivedParcel();
        UUID withTraveler = createParcel();
        createdDaysAgo(arrivedLongAgo, 396);
        createdDaysAgo(arrivedRecently, 300);
        createdDaysAgo(withTraveler, 390);

        assertThat(job.runAt(Instant.now())).isEqualTo(1);

        ExternalParcelEntity anonymized = parcels.findById(arrivedLongAgo).orElseThrow();
        assertThat(anonymized.getAnonymizedAt()).isNotNull();
        assertThat(anonymized.getStatus()).isEqualTo(ExternalParcelStatus.ARRIVED);
        assertThat(anonymized.getSenderPhoneKey()).isNull();
        assertThat(anonymized.getRecipientPhoneKey()).isNull();
        assertThat(auditActions(arrivedLongAgo)).contains("ANONYMIZED");
        assertThat(parcels.findById(arrivedRecently).orElseThrow().getAnonymizedAt()).isNull();
        assertThat(parcels.findById(withTraveler).orElseThrow().getAnonymizedAt()).isNull();
        // Idempotent : rien de plus au passage suivant.
        assertThat(job.runAt(Instant.now())).isZero();
    }

    @Test
    void retention_anonymizesReturnedAndCancelledParcels_andFallsBackWithoutStepRows() throws Exception {
        UUID returned = arrivedParcel();
        mockMvc.perform(post("/external-parcels/{id}/return", returned).with(as(OWNER_UID))).andExpect(status().isOk());
        closedDaysAgo(returned, 400);
        UUID cancelled = createParcel();
        mockMvc.perform(post("/external-parcels/{id}/cancel", cancelled).with(as(OWNER_UID))).andExpect(status().isOk());
        closedDaysAgo(cancelled, 400);
        // Sans ligne d'étape : delivered_at pour un colis livré, updated_at sinon.
        UUID noStepDelivered = deliveredParcel();
        jdbc.update("DELETE FROM external_parcel_events WHERE external_parcel_id = ?", noStepDelivered);
        jdbc.update("UPDATE external_parcels SET created_at = ?, delivered_at = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusDays(500), LocalDateTime.now(ZoneOffset.UTC).minusDays(400),
                noStepDelivered);
        UUID noStepReturned = arrivedParcel();
        mockMvc.perform(post("/external-parcels/{id}/return", noStepReturned).with(as(OWNER_UID)))
                .andExpect(status().isOk());
        jdbc.update("DELETE FROM external_parcel_events WHERE external_parcel_id = ?", noStepReturned);
        jdbc.update("UPDATE external_parcels SET created_at = ?, updated_at = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusDays(500), LocalDateTime.now(ZoneOffset.UTC).minusDays(400),
                noStepReturned);

        assertThat(job.runAt(Instant.now())).isEqualTo(4);

        for (UUID id : List.of(returned, cancelled, noStepDelivered, noStepReturned)) {
            assertThat(parcels.findById(id).orElseThrow().getAnonymizedAt()).as(id.toString()).isNotNull();
        }
    }

    @Test
    void retention_isIdempotent_anAnonymizedParcelIsNotProcessedTwice() throws Exception {
        UUID id = deliveredParcel();
        closedDaysAgo(id, 400);

        assertThat(job.runAt(Instant.now())).isEqualTo(1);
        assertThat(job.runAt(Instant.now())).isZero();

        assertThat(auditActions(id).stream().filter("ANONYMIZED"::equals)).hasSize(1);
        verify(storage, times(1)).deleteFile(anyString());
    }

    @Test
    void retention_storageFailure_leavesTheParcelIntactAndTheOthersAnonymized_thenRetries() throws Exception {
        UUID failing = deliveredParcel();
        UUID healthy = deliveredParcel();
        closedDaysAgo(failing, 400);
        closedDaysAgo(healthy, 400);
        String failingKey = "external_parcels/" + trip.getId() + "/failing.jpg";
        jdbc.update("UPDATE external_parcels SET photo_key = ? WHERE id = ?", failingKey, failing);
        doThrow(new IllegalStateException("R2 indisponible")).when(storage).deleteFile(failingKey);

        assertThat(job.runAt(Instant.now())).isEqualTo(1);

        ExternalParcelEntity intact = parcels.findById(failing).orElseThrow();
        assertThat(intact.getAnonymizedAt()).isNull();
        assertThat(intact.getSenderName()).isEqualTo("Awa Diallo");
        assertThat(intact.getPhotoKey()).isEqualTo(failingKey);
        assertThat(auditActions(failing)).doesNotContain("ANONYMIZED");
        assertThat(parcels.findById(healthy).orElseThrow().getAnonymizedAt()).isNotNull();

        // Le stockage revient : le passage suivant reprend le colis.
        doNothing().when(storage).deleteFile(failingKey);
        assertThat(job.runAt(Instant.now())).isEqualTo(1);
        assertThat(parcels.findById(failing).orElseThrow().getAnonymizedAt()).isNotNull();
    }

    @Test
    void retention_readsCandidatesByPages_untilExhausted() throws Exception {
        UUID template = deliveredParcel();
        closedDaysAgo(template, 400);
        // Un colis créé il y a plus de 12 mois (moins de 13) mais clos hier : écarté sans bloquer la lecture par pages
        // (créé avant les lignes en masse : le plafond de 50 colis par trajet ne vaut que pour l'API).
        UUID recent = deliveredParcel();
        jdbc.update("UPDATE external_parcels SET created_at = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusDays(390), recent);
        int extra = ExternalParcelRetentionJob.BATCH_SIZE + 5;
        // Colis livrés il y a 400 jours, sans ligne d'étape (repli sur delivered_at), clés uniques, sans jeton chiffré.
        jdbc.update("INSERT INTO external_parcels (id, announcement_id, created_by, trip_creator_id, tracking_number, "
                + "public_token_hash, photo_key, weight_kg, content_category, status, delivered_at, created_at, updated_at) "
                + "SELECT gen_random_uuid(), announcement_id, created_by, trip_creator_id, 'DON-' || substr(md5(g::text), 1, 8), "
                + "md5(g::text) || md5(g::text || 'h'), 'external_parcels/bulk/' || g || '.jpg', 1, 'Vêtements', "
                + "'DELIVERED', now() - interval '400 days', now() - interval '500 days', now() - interval '400 days' "
                + "FROM external_parcels CROSS JOIN generate_series(1, ?) g WHERE id = ?", extra, template);

        assertThat(job.runAt(Instant.now())).isEqualTo(extra + 1);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM external_parcels WHERE anonymized_at IS NULL",
                Integer.class)).isEqualTo(1);
        assertThat(parcels.findById(recent).orElseThrow().getAnonymizedAt()).isNull();
    }

    // ── Aides ───────────────────────────────────────────────────────────────

    /** Étape de clôture et colis reculés de {@code days} jours (le colis a été créé dix jours plus tôt). */
    private void closedDaysAgo(UUID parcelId, int days) {
        LocalDateTime at = LocalDateTime.now(ZoneOffset.UTC).minusDays(days);
        jdbc.update("UPDATE external_parcel_events SET occurred_at = ? WHERE external_parcel_id = ? "
                + "AND type IN ('DELIVERED', 'RETURNED', 'CANCELLED')", at, parcelId);
        jdbc.update("UPDATE external_parcels SET created_at = ?, updated_at = ? WHERE id = ?",
                at.minusDays(10), at, parcelId);
    }

    /** Colis (création et dernière modification) reculé de {@code days} jours, sans toucher à son statut. */
    private void createdDaysAgo(UUID parcelId, int days) {
        LocalDateTime at = LocalDateTime.now(ZoneOffset.UTC).minusDays(days);
        jdbc.update("UPDATE external_parcels SET created_at = ?, updated_at = ? WHERE id = ?", at, at, parcelId);
    }

    /** Colis créé, arrivé puis livré (étape DELIVERED). */
    private UUID deliveredParcel() throws Exception {
        UUID id = arrivedParcel();
        mockMvc.perform(post("/external-parcels/{id}/deliver", id).with(as(OWNER_UID))).andExpect(status().isOk());
        return id;
    }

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

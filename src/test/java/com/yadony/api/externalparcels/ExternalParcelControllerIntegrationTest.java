package com.yadony.api.externalparcels;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.AuditLogEntity;
import com.yadony.api.common.AuditLogRepository;
import com.yadony.api.common.CompanyTestData;
import com.yadony.api.city.GeoNamesDataLoader;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.externalparcels.dto.CreateExternalParcelRequest;
import org.springframework.http.HttpStatus;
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
import org.springframework.mock.web.MockMultipartFile;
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
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Colis hors Yadony côté transport par HTTP : création (statut initial, kilos, éligibilité, plafond, droits,
 * téléphones, photo), liste de l'équipe, liens de partage localisés, téléversement de la photo. Sur PostgreSQL
 * embarqué : le verrou du trajet ({@code SELECT … FOR NO KEY UPDATE}) n'existe pas sous H2.
 */
@SpringBootTest(properties = "yadony.external-parcels.enabled=true")
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class ExternalParcelControllerIntegrationTest {

    private static final String OWNER_UID = "uid-extparcel-owner";
    private static final String KEEPER_UID = "uid-extparcel-keeper";
    private static final String STRANGER_UID = "uid-extparcel-stranger";
    private static final String SENDER_PHONE = "+33612345678";
    private static final String RECIPIENT_PHONE = "+221771234567";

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
    @Autowired ExternalParcelService service;
    @Autowired ExternalParcelRepository parcels;
    @Autowired ExternalParcelEventRepository events;
    @Autowired AuditLogRepository auditLogs;
    @Autowired ExternalParcelsProperties properties;
    @Autowired JdbcTemplate jdbc;
    /** Aucun appel au stockage : seuls la clé rendue et l'URL signée comptent ici. */
    @MockitoBean StorageService storage;
    // Import de dizaines de milliers de villes au démarrage, inutile ici.
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private UserEntity owner;
    private UserEntity keeper;
    private StoreEntity store;
    private AnnouncementEntity trip;

    @BeforeEach
    void setUp() {
        cleanUp();
        owner = persistUser(OWNER_UID, "owner");
        keeper = persistUser(KEEPER_UID, "keeper");
        persistUser(STRANGER_UID, "stranger");
        store = storeRepository.saveAndFlush(new StoreEntity(owner.getId(), "Paris 18e", "12 rue Marcadet", "Paris",
                "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"), "+33612345600", "Europe/Paris", "{}"));
        CompanyMemberEntity link = new CompanyMemberEntity(owner.getId(), keeper.getId(),
                OffsetDateTime.now(ZoneOffset.UTC), CompanyMemberRole.STOREKEEPER, store.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        memberRepository.saveAndFlush(link);
        trip = persistTrip("10.00", TransportMode.PLANE, CapacityUnit.KG_EXACT);
        when(storage.generatePresignedUrl(anyString(), any())).thenAnswer(i -> "https://signed.test/" + i.getArgument(0));
    }

    @AfterEach
    void wipe() {
        cleanUp();
    }

    private void cleanUp() {
        // La demande liée du trajet dédié tient une clé étrangère vers l'expéditeur.
        jdbc.update("UPDATE announcements SET linked_package_request_id = NULL");
        jdbc.update("DELETE FROM package_requests");
        CompanyTestData.wipe(jdbc);
    }

    // ── Création ────────────────────────────────────────────────────────────

    @Test
    void create_byTripCreator_returns201WithDonNumberAndWithTravelerStatus() throws Exception {
        String json = create(OWNER_UID, trip.getId(), body("2.5"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.trackingNumber").value(org.hamcrest.Matchers.matchesPattern("DON-[A-Z0-9]{8}")))
                .andExpect(jsonPath("$.status").value("WITH_TRAVELER"))
                .andExpect(jsonPath("$.weightKg").value(2.5))
                .andExpect(jsonPath("$.contentCategory").value("Vêtements & tissus"))
                .andExpect(jsonPath("$.photoUrl").value("https://signed.test/" + photoKey()))
                .andExpect(jsonPath("$.senderName").value("Awa Diallo"))
                .andExpect(jsonPath("$.senderPhone").value(SENDER_PHONE))
                .andExpect(jsonPath("$.recipientName").value("Moussa Traore"))
                .andExpect(jsonPath("$.recipientPhone").value(RECIPIENT_PHONE))
                .andExpect(jsonPath("$.announcementId").value(trip.getId().toString()))
                .andReturn().getResponse().getContentAsString();

        ExternalParcelEntity saved = parcels.findById(UUID.fromString(objectMapper.readTree(json).get("id").asText()))
                .orElseThrow();
        assertThat(saved.getCreatedBy()).isEqualTo(owner.getId());
        // Clés de rattachement : empreintes HMAC, jamais les chiffres du numéro en clair.
        assertThat(saved.getSenderPhoneKey()).matches("[0-9a-f]{64}").doesNotContain("33612345678")
                .doesNotContain("612345678");
        assertThat(saved.getRecipientPhoneKey()).matches("[0-9a-f]{64}").doesNotContain("221771234567")
                .doesNotContain("771234567").isNotEqualTo(saved.getSenderPhoneKey());
        // Jeton : 43 caractères, seule son empreinte sert à chercher, jamais renvoyé par la création.
        assertThat(saved.getPublicToken()).matches("[A-Za-z0-9_-]{43}");
        assertThat(saved.getPublicTokenHash()).isEqualTo(ExternalParcelTokens.hash(saved.getPublicToken()));
        assertThat(json).doesNotContain(saved.getPublicToken());
        // Étape CREATED tracée, sans magasin pour le créateur.
        List<ExternalParcelEventEntity> steps = events.findByExternalParcelIdOrderByOccurredAtAsc(saved.getId());
        assertThat(steps).singleElement().satisfies(e -> {
            assertThat(e.getType()).isEqualTo(ExternalParcelEventType.CREATED);
            assertThat(e.getActorId()).isEqualTo(owner.getId());
            assertThat(e.getStoreId()).isNull();
        });
    }

    @Test
    void create_byDepartureStorekeeper_startsAtDepartureStoreWithItsStore() throws Exception {
        trip.setDepartureStoreId(store.getId());
        announcementRepository.saveAndFlush(trip);

        String json = create(KEEPER_UID, trip.getId(), body("1"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("AT_DEPARTURE_STORE"))
                .andReturn().getResponse().getContentAsString();

        UUID id = UUID.fromString(objectMapper.readTree(json).get("id").asText());
        assertThat(events.findByExternalParcelIdOrderByOccurredAtAsc(id)).singleElement()
                .satisfies(e -> assertThat(e.getStoreId()).isEqualTo(store.getId()));
    }

    @Test
    void create_decrementsTripAvailableKg() throws Exception {
        create(OWNER_UID, trip.getId(), body("2.5")).andExpect(status().isCreated());

        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getAvailableKg())
                .isEqualByComparingTo("7.50");
    }

    @Test
    void create_lastKilos_fillsTheTripThenRefusesMore() throws Exception {
        create(OWNER_UID, trip.getId(), body("10")).andExpect(status().isCreated());

        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.FULL);
        create(OWNER_UID, trip.getId(), body("1")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("weight-exceeds-capacity"));
    }

    @Test
    void create_overCapacity_returns422WithRemainingKgAndTakesNothing() throws Exception {
        create(OWNER_UID, trip.getId(), body("10.5")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("weight-exceeds-capacity"))
                .andExpect(jsonPath("$.remainingKg").value(10.0));

        assertThat(parcels.findAll()).isEmpty();
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getAvailableKg())
                .isEqualByComparingTo("10.00");
    }

    @Test
    void create_withoutRecipientName_returns422() throws Exception {
        Map<String, Object> body = body("2");
        body.remove("recipientName");

        create(OWNER_UID, trip.getId(), body).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations.recipientName").exists());
        assertThat(parcels.findAll()).isEmpty();
    }

    @Test
    void create_legacyCategories_areNormalizedLikeEveryOtherWritePoint() throws Exception {
        Map<String, Object> legacy = body("1");
        legacy.put("contentCategory", "VETEMENTS");
        create(OWNER_UID, trip.getId(), legacy).andExpect(status().isCreated())
                .andExpect(jsonPath("$.contentCategory").value("Vêtements & tissus"));

        legacy.put("contentCategory", " hi-fi ");
        create(OWNER_UID, trip.getId(), legacy).andExpect(status().isCreated())
                .andExpect(jsonPath("$.contentCategory").value("Téléphone & électronique"));

        // Saisie libre inconnue : gardée telle quelle (comme les offres et les trajets), jamais rejetée.
        legacy.put("contentCategory", "Poissons");
        create(OWNER_UID, trip.getId(), legacy).andExpect(status().isCreated())
                .andExpect(jsonPath("$.contentCategory").value("Poissons"));
    }

    @Test
    void create_blankCategoryReachingTheService_isRefusedWith422() {
        CreateExternalParcelRequest blank = new CreateExternalParcelRequest(photoKey(), new BigDecimal("1"), "  ",
                "Awa Diallo", SENDER_PHONE, "Moussa Traore", RECIPIENT_PHONE);

        assertThatThrownBy(() -> service.create(trip.getId(), owner.getId(), blank))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo("invalid-content-category");
                });
        assertThat(parcels.findAll()).isEmpty();
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getAvailableKg())
                .isEqualByComparingTo("10.00");
    }

    @Test
    void create_withTooLightOrNegativeWeight_returns422() throws Exception {
        create(OWNER_UID, trip.getId(), body("0.05")).andExpect(status().isUnprocessableEntity());
        create(OWNER_UID, trip.getId(), body("-2")).andExpect(status().isUnprocessableEntity());
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getAvailableKg())
                .isEqualByComparingTo("10.00");
    }

    @Test
    void create_onDedicatedTrip_returns422NotEligible() throws Exception {
        UUID requestId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO package_requests (id, sender_id, departure_city, arrival_city, desired_date,
                    weight_kg, parcel_size, content_category, transport_mode, status)
                VALUES (?, ?, 'Paris', 'Dakar', CURRENT_DATE + 10, 5, 'SMALL', 'CLOTHES', 'PLANE', 'OPEN')
                """, requestId, owner.getId());
        trip.setLinkedPackageRequestId(requestId);
        announcementRepository.saveAndFlush(trip);

        create(OWNER_UID, trip.getId(), body("2")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("external-parcel-trip-not-eligible"));
    }

    @Test
    void create_onM3Trip_returns422NotEligible() throws Exception {
        AnnouncementEntity boat = persistTrip("10.00", TransportMode.PLANE, CapacityUnit.KG_EXACT);
        boat.setTransportMode(TransportMode.BOAT);
        boat.setAvailableKg(null);
        boat.setTotalKg(null);
        boat.setPricePerKg(null);
        boat.setPricePerM3(new BigDecimal("600"));
        boat.setVolumeCapacityM3(new BigDecimal("5.000"));
        boat.setAvailableVolumeM3(new BigDecimal("5.000"));
        announcementRepository.saveAndFlush(boat);

        create(OWNER_UID, boat.getId(), body("2")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("external-parcel-trip-not-eligible"));
    }

    @Test
    void create_onCompletedOrCancelledTrip_returns422NotEligible() throws Exception {
        for (AnnouncementStatus closed : List.of(AnnouncementStatus.COMPLETED, AnnouncementStatus.CANCELLED,
                AnnouncementStatus.DRAFT)) {
            trip.setStatus(closed);
            announcementRepository.saveAndFlush(trip);
            create(OWNER_UID, trip.getId(), body("2")).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("external-parcel-trip-not-eligible"));
        }
    }

    @Test
    void create_onInProgressTrip_isAllowed() throws Exception {
        trip.setStatus(AnnouncementStatus.IN_PROGRESS);
        announcementRepository.saveAndFlush(trip);

        create(OWNER_UID, trip.getId(), body("2")).andExpect(status().isCreated());
    }

    @Test
    void create_51stParcel_returns422TripLimit() throws Exception {
        for (int i = 0; i < properties.maxPerTrip(); i++) {
            String token = UUID.randomUUID().toString();
            ExternalParcelEntity p = new ExternalParcelEntity(trip.getId(), owner.getId(), owner.getId(),
                    String.format("DON-LIM%05d", i), token, ExternalParcelTokens.hash(token),
                    "external_parcels/" + trip.getId() + "/x.jpg", new BigDecimal("0.50"), "Vêtements & tissus");
            parcels.save(p);
        }

        create(OWNER_UID, trip.getId(), body("1")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("external-parcel-trip-limit"));
        assertThat(parcels.count()).isEqualTo(properties.maxPerTrip());
    }

    @Test
    void create_cancelledParcelsDoNotCountForTheLimit() throws Exception {
        for (int i = 0; i < properties.maxPerTrip(); i++) {
            String token = UUID.randomUUID().toString();
            ExternalParcelEntity p = new ExternalParcelEntity(trip.getId(), owner.getId(), owner.getId(),
                    String.format("DON-CAN%05d", i), token, ExternalParcelTokens.hash(token),
                    "external_parcels/" + trip.getId() + "/x.jpg", new BigDecimal("0.50"), "Vêtements & tissus");
            p.setStatus(ExternalParcelStatus.CANCELLED);
            parcels.save(p);
        }

        create(OWNER_UID, trip.getId(), body("1")).andExpect(status().isCreated());
    }

    @Test
    void create_byStranger_returns403AndTakesNothing() throws Exception {
        create(STRANGER_UID, trip.getId(), body("2")).andExpect(status().isForbidden());

        assertThat(parcels.findAll()).isEmpty();
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getAvailableKg())
                .isEqualByComparingTo("10.00");
    }

    @Test
    void create_unknownTrip_returns404() throws Exception {
        create(OWNER_UID, UUID.randomUUID(), body("2")).andExpect(status().isNotFound());
    }

    @Test
    void create_withAnotherTripsPhoto_returns422() throws Exception {
        Map<String, Object> body = body("2");
        body.put("photoKey", "external_parcels/" + UUID.randomUUID() + "/1_a.jpg");

        create(OWNER_UID, trip.getId(), body).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-photo-key"));
        body.put("photoKey", "external_parcels/" + trip.getId() + "/../../kyc/x/1.jpg");
        create(OWNER_UID, trip.getId(), body).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-photo-key"));
    }

    @Test
    void create_localNumbers_takeTheCountryOfEachEndOfTheTrip() throws Exception {
        Map<String, Object> body = body("2");
        body.put("senderPhone", "06 12 34 56 78");
        body.put("recipientPhone", "77 123 45 67");

        create(OWNER_UID, trip.getId(), body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.senderPhone").value("+33612345678"))
                .andExpect(jsonPath("$.recipientPhone").value("+221771234567"));
    }

    @Test
    void create_localNumberOfTheOtherCountry_returns422_neverAWrongNumber() throws Exception {
        // Expéditeur côté départ (France) saisi avec un numéro sénégalais sans « + » : avant, « +33771234567 ».
        Map<String, Object> body = body("2");
        body.put("senderPhone", "77 123 45 67");
        create(OWNER_UID, trip.getId(), body).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-phone"));
        // Destinataire côté arrivée (Sénégal) avec un « 0 » de tête : avant, « +2210771234567 ».
        Map<String, Object> withTrunk = body("2");
        withTrunk.put("recipientPhone", "0771234567");
        create(OWNER_UID, trip.getId(), withTrunk).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-phone"));
        assertThat(parcels.findAll()).isEmpty();
    }

    @Test
    void create_unreadableOrCountrylessNumber_returns422InvalidPhone() throws Exception {
        Map<String, Object> garbage = body("2");
        garbage.put("senderPhone", "abc");
        create(OWNER_UID, trip.getId(), garbage).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-phone"));

        trip.setArrivalCountryCode(null);
        announcementRepository.saveAndFlush(trip);
        Map<String, Object> local = body("2");
        local.put("recipientPhone", "77 123 45 67");
        create(OWNER_UID, trip.getId(), local).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-phone"));
        assertThat(parcels.findAll()).isEmpty();
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getAvailableKg())
                .isEqualByComparingTo("10.00");
    }

    @Test
    void create_auditsWithoutNamesNorPhones() throws Exception {
        String json = create(OWNER_UID, trip.getId(), body("2")).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(objectMapper.readTree(json).get("id").asText());

        List<AuditLogEntity> entries = auditLogs.findAll().stream()
                .filter(a -> id.equals(a.getEntityId())).toList();
        assertThat(entries).singleElement().satisfies(a -> {
            assertThat(a.getEntityType()).isEqualTo("EXTERNAL_PARCEL");
            assertThat(a.getAction()).isEqualTo("CREATED");
            assertThat(a.getActorId()).isEqualTo(owner.getId());
            String payload = a.getPayload().toString();
            assertThat(payload).doesNotContain("Awa", "Moussa", "33612345678", "221771234567");
            assertThat(a.getPayload()).containsEntry("announcementId", trip.getId().toString())
                    .containsEntry("status", "WITH_TRAVELER");
        });
    }

    // ── Liste ───────────────────────────────────────────────────────────────

    @Test
    void list_hidesPhonesFromNobodyOutsideTripTeam() throws Exception {
        create(OWNER_UID, trip.getId(), body("2")).andExpect(status().isCreated());
        trip.setDepartureStoreId(store.getId());
        announcementRepository.saveAndFlush(trip);

        // L'équipe (créateur, magasinier de départ) voit les colis et les numéros.
        for (String uid : List.of(OWNER_UID, KEEPER_UID)) {
            mockMvc.perform(get("/announcements/{id}/external-parcels", trip.getId()).with(as(uid)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].senderPhone").value(SENDER_PHONE))
                    .andExpect(jsonPath("$[0].recipientPhone").value(RECIPIENT_PHONE))
                    .andExpect(jsonPath("$[0].recipientName").value("Moussa Traore"));
        }
        // Tout autre compte : refus, rien de lu.
        mockMvc.perform(get("/announcements/{id}/external-parcels", trip.getId()).with(as(STRANGER_UID)))
                .andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("33612345678"))))
                .andExpect(content().string(not(containsString("221771234567"))));
    }

    @Test
    void list_arrivalStorekeeperSeesTheParcelsHeWillReceive() throws Exception {
        create(OWNER_UID, trip.getId(), body("2")).andExpect(status().isCreated());
        trip.setArrivalStoreId(store.getId());
        announcementRepository.saveAndFlush(trip);

        mockMvc.perform(get("/announcements/{id}/external-parcels", trip.getId()).with(as(KEEPER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void list_newestFirst() throws Exception {
        create(OWNER_UID, trip.getId(), body("1")).andExpect(status().isCreated());
        Thread.sleep(5);
        create(OWNER_UID, trip.getId(), body("2")).andExpect(status().isCreated());

        mockMvc.perform(get("/announcements/{id}/external-parcels", trip.getId()).with(as(OWNER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].weightKg").value(2.0))
                .andExpect(jsonPath("$[1].weightKg").value(1.0));
    }

    // ── Partage ─────────────────────────────────────────────────────────────

    @Test
    void share_returnsLocalizedMessagesWithTrackingAndAppUrls() throws Exception {
        String json = create(OWNER_UID, trip.getId(), body("2")).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        JsonNode created = objectMapper.readTree(json);
        UUID id = UUID.fromString(created.get("id").asText());
        String number = created.get("trackingNumber").asText();
        String token = parcels.findById(id).orElseThrow().getPublicToken();
        String trackingUrl = "https://yadony.com/c/" + token;

        mockMvc.perform(get("/external-parcels/{id}/share", id).with(as(OWNER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trackingUrl").value(trackingUrl))
                .andExpect(jsonPath("$.appUrl").value("https://yadony.com/app"))
                .andExpect(jsonPath("$.senderPhone").value(SENDER_PHONE))
                .andExpect(jsonPath("$.recipientPhone").value(RECIPIENT_PHONE))
                .andExpect(jsonPath("$.senderMessage").value(
                        "Bonjour Awa Diallo, votre colis " + number + " est pris en charge par un voyageur. "
                                + "Suivez-le ici :\n" + trackingUrl + "\nApplication Yadony :\nhttps://yadony.com/app"))
                .andExpect(jsonPath("$.recipientArrivalMessage").value(
                        "Bonjour Moussa Traore, le colis " + number + " est arrivé. "
                                + "Retrouvez ici comment le récupérer :\n" + trackingUrl
                                + "\nApplication Yadony :\nhttps://yadony.com/app"));

        mockMvc.perform(get("/external-parcels/{id}/share", id).with(as(OWNER_UID))
                        .header("Accept-Language", "en"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.senderMessage").value(
                        "Hello Awa Diallo, your parcel " + number + " is with a traveler. Track it here:\n"
                                + trackingUrl + "\nYadony app:\nhttps://yadony.com/app"))
                .andExpect(jsonPath("$.recipientArrivalMessage").value(
                        "Hello Moussa Traore, parcel " + number + " has arrived. See here how to collect it:\n"
                                + trackingUrl + "\nYadony app:\nhttps://yadony.com/app"));
    }

    @Test
    void share_strangerGets403_unknownParcelGets404() throws Exception {
        String json = create(OWNER_UID, trip.getId(), body("2")).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(objectMapper.readTree(json).get("id").asText());

        mockMvc.perform(get("/external-parcels/{id}/share", id).with(as(STRANGER_UID)))
                .andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("/c/"))));
        mockMvc.perform(get("/external-parcels/{id}/share", UUID.randomUUID()).with(as(OWNER_UID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("external-parcel-not-found"));
    }

    // ── Photo ───────────────────────────────────────────────────────────────

    @Test
    void uploadPhoto_byTeam_storesUnderTheTripPrefix() throws Exception {
        String key = "external_parcels/" + trip.getId() + "/1_abc.jpg";
        when(storage.storeImage(any(), any())).thenReturn(key);
        MockMultipartFile file = new MockMultipartFile("file", "colis.jpg", "image/jpeg", new byte[] {1, 2, 3});

        mockMvc.perform(multipart("/external-parcels/photos").file(file)
                        .param("announcementId", trip.getId().toString()).with(as(OWNER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.key").value(key))
                .andExpect(jsonPath("$.url").value("https://signed.test/" + key));

        org.mockito.ArgumentCaptor<StorageService.MediaUpload> upload =
                org.mockito.ArgumentCaptor.forClass(StorageService.MediaUpload.class);
        org.mockito.Mockito.verify(storage).storeImage(any(), upload.capture());
        assertThat(upload.getValue().prefix()).isEqualTo("external_parcels/" + trip.getId() + "/");
        assertThat(upload.getValue().ownerId()).isEqualTo(owner.getId());
        assertThat(upload.getValue().purpose()).isEqualTo(com.yadony.api.common.media.MediaPurpose.EXTERNAL_PARCEL);
    }

    @Test
    void uploadPhoto_byStranger_returns403AndStoresNothing() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "colis.jpg", "image/jpeg", new byte[] {1, 2, 3});

        mockMvc.perform(multipart("/external-parcels/photos").file(file)
                        .param("announcementId", trip.getId().toString()).with(as(STRANGER_UID)))
                .andExpect(status().isForbidden());
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).storeImage(any(), any());
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private ResultActions create(String uid, UUID announcementId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/announcements/{id}/external-parcels", announcementId).with(as(uid))
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private Map<String, Object> body(String weightKg) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("photoKey", photoKey());
        body.put("weightKg", new BigDecimal(weightKg));
        body.put("contentCategory", "Vêtements & tissus");
        body.put("senderName", "Awa Diallo");
        body.put("senderPhone", SENDER_PHONE);
        body.put("recipientName", "Moussa Traore");
        body.put("recipientPhone", RECIPIENT_PHONE);
        return body;
    }

    private String photoKey() {
        return "external_parcels/" + trip.getId() + "/1_abc.jpg";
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

    private AnnouncementEntity persistTrip(String kg, TransportMode mode, CapacityUnit unit) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(owner.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureCountryCode("FR");
        a.setArrivalCountryCode("SN");
        a.setDepartureDate(LocalDate.now().plusDays(7));
        a.setTransportMode(mode);
        a.setCapacityUnit(unit);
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

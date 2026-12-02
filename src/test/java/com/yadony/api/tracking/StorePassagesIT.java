package com.yadony.api.tracking;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.city.GeoNamesDataLoader;
import com.yadony.api.common.media.MediaPurpose;
import com.yadony.api.common.media.MediaUploadEntity;
import com.yadony.api.common.media.MediaUploadRepository;
import com.yadony.api.company.CompanyMemberEntity;
import com.yadony.api.company.CompanyMemberRepository;
import com.yadony.api.company.CompanyMemberRole;
import com.yadony.api.company.CompanyMemberStatus;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.PayoutTrigger;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.notifications.NotificationDispatcher;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Passages 1 et 2 (spec §6, points tranchés 2 et 5), de bout en bout (MockMvc, vrai Postgres, migrations Flyway) :
 * le colis reçu au magasin de départ (DEPART du magasinier, libellé « Au magasin · … »), puis remis au voyageur
 * (TRANSIT, seul ou en lot), idempotent seulement sur un trajet avec magasin de départ.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class StorePassagesIT {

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
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired StoreRepository storeRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired MediaUploadRepository mediaUploads;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.yadony.api.common.i18n.MessagesResolver messagesResolver;
    @MockitoBean NotificationDispatcher notificationDispatcher;
    // Import de dizaines de milliers de villes au démarrage, inutile ici.
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private UserEntity company;
    private StoreEntity paris;
    private StoreEntity abidjan;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.when(notificationDispatcher.messagesFor(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> messagesResolver.forUser(inv.getArgument(0)));
        company = persistUser(Set.of(Role.SENDER, Role.TRAVELER));
        paris = storeRepository.saveAndFlush(store(company.getId(), "Paris 18e"));
        abidjan = storeRepository.saveAndFlush(store(company.getId(), "Abidjan Cocody"));
    }

    // ── Passage 1 ─────────────────────────────────────────────────────────────

    @Test
    void storekeeper_depart_moves_to_handed_over_generates_code_and_labels_au_magasin() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.ACCEPTED);

        mockMvc.perform(post("/tracking/events").with(senderOnly(keeper)).header(HttpHeaders.ACCEPT_LANGUAGE, "fr")
                        .contentType(MediaType.APPLICATION_JSON).content(scanBody(bid.getId(), "DEPART", null)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.eventType").value("DEPART"))
                .andExpect(jsonPath("$.step").value("DEPART"))
                .andExpect(jsonPath("$.stepLabel").value("Au magasin · Paris 18e"));

        BidEntity after = bidRepository.findById(bid.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        assertThat(after.getConfirmationCode()).isNotBlank();

        // L'expéditeur lit la même étape, en français et en anglais.
        UserEntity sender = userRepository.findById(bid.getSenderId()).orElseThrow();
        mockMvc.perform(get("/tracking/" + bid.getId() + "/events").with(senderOnly(sender))
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].eventType").value("DEPART"))
                .andExpect(jsonPath("$[0].step").value("DEPART"))
                .andExpect(jsonPath("$[0].stepLabel").value("At the store · Paris 18e"));
        mockMvc.perform(get("/tracking/search").param("number", after.getTrackingNumber()).with(senderOnly(sender))
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "fr"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentStep").value("DEPARTED"))
                .andExpect(jsonPath("$.stepLabel").value("Au magasin · Paris 18e"));
    }

    @Test
    void depart_without_store_keeps_the_legacy_label() throws Exception {
        BidEntity bid = persistBid(trip(null, null), BidStatus.ACCEPTED);

        mockMvc.perform(post("/tracking/events").with(both(company)).header(HttpHeaders.ACCEPT_LANGUAGE, "fr")
                        .contentType(MediaType.APPLICATION_JSON).content(scanBody(bid.getId(), "DEPART", null)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.eventType").value("DEPART"))
                .andExpect(jsonPath("$.step").value("DEPART"))
                .andExpect(jsonPath("$.stepLabel").value("Colis remis au voyageur"));
    }

    @Test
    void deposit_mode_depart_by_storekeeper_still_requires_qr_token_and_photo() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.ACCEPTED);
        ReflectionTestUtils.setField(bid, "payoutTrigger", PayoutTrigger.DEPOSIT);
        ReflectionTestUtils.setField(bid, "payoutTriggerFrozenAt", LocalDateTime.now());
        bid = bidRepository.saveAndFlush(bid);
        String photo = "tracking/" + bid.getId() + "/1731400000_DEPART.jpg";

        // sans jeton du QR
        mockMvc.perform(post("/tracking/events").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(depositBody(bid.getId(), photo, null)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("boat-deposit-qr-required"));
        // jeton juste, photo jamais téléversée
        mockMvc.perform(post("/tracking/events").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(depositBody(bid.getId(), photo, bid.getQrToken())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("boat-deposit-photo-required"));
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ?", bid.getId())).isZero();
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ACCEPTED);

        // photo téléversée par le magasinier pour ce colis : dépôt accepté
        mediaUploads.saveAndFlush(new MediaUploadEntity(photo, keeper.getId(), MediaPurpose.TRACKING, bid.getId(),
                48_213L));
        mockMvc.perform(post("/tracking/events").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(depositBody(bid.getId(), photo, bid.getQrToken())))
                .andExpect(status().isCreated());
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'PARCEL_DEPOSITED' AND entity_id = ?",
                bid.getId())).isEqualTo(1);
    }

    // ── Passage 2 ─────────────────────────────────────────────────────────────

    @Test
    void batch_handover_counts_and_is_idempotent() throws Exception {
        UserEntity keeper = keeperOf(paris);
        AnnouncementEntity trip = trip(paris, abidjan);
        BidEntity first = persistBid(trip, BidStatus.ACCEPTED);
        BidEntity second = persistBid(trip, BidStatus.ACCEPTED);
        BidEntity notYet = persistBid(trip, BidStatus.ACCEPTED);
        depart(keeper, first);
        depart(keeper, second);

        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/handover-to-carrier")
                        .with(senderOnly(keeper)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handedOver").value(2))
                .andExpect(jsonPath("$.alreadyDone").value(0));

        assertThat(bidRepository.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.IN_TRANSIT);
        assertThat(bidRepository.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.IN_TRANSIT);
        // un colis pas encore reçu au magasin n'est pas remis
        assertThat(bidRepository.findById(notYet.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ACCEPTED);
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE event_type = 'TRANSIT' AND bid_id IN (?, ?)",
                first.getId(), second.getId())).isEqualTo(2);
        // audits individuels existants, plus celui du lot
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'SCAN_TRANSIT' AND actor_id = ?",
                keeper.getId())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'STORE_HANDOVER_BATCH' AND entity_id = ?",
                trip.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT payload->>'handedOver' FROM audit_log"
                + " WHERE action = 'STORE_HANDOVER_BATCH' AND entity_id = ?", String.class, trip.getId()))
                .isEqualTo("2");

        // second appel : rien de nouveau
        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/handover-to-carrier")
                        .with(senderOnly(keeper)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handedOver").value(0))
                .andExpect(jsonPath("$.alreadyDone").value(2));
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE event_type = 'TRANSIT' AND bid_id IN (?, ?)",
                first.getId(), second.getId())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'STORE_HANDOVER_BATCH' AND entity_id = ?",
                trip.getId())).isEqualTo(1);
    }

    @Test
    void carrier_batch_handover_same_effect() throws Exception {
        UserEntity keeper = keeperOf(paris);
        UserEntity carrier = persistUser(Set.of(Role.SENDER, Role.TRAVELER));
        AnnouncementEntity trip = trip(paris, abidjan);
        jdbc.update("UPDATE announcements SET carrier_id = ? WHERE id = ?", carrier.getId(), trip.getId());
        BidEntity bid = persistBid(trip, BidStatus.ACCEPTED);
        depart(keeper, bid);

        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/handover-to-carrier")
                        .with(both(carrier)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handedOver").value(1))
                .andExpect(jsonPath("$.alreadyDone").value(0));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.IN_TRANSIT);
        assertThat(jdbc.queryForObject("SELECT actor_id FROM tracking_events WHERE bid_id = ? AND event_type = 'TRANSIT'",
                UUID.class, bid.getId())).isEqualTo(carrier.getId());
    }

    @Test
    void carrier_remittance_query_sees_a_transit_or_his_own_depart_only() throws Exception {
        // Porteur figé sur un trajet avec magasin de départ (point tranché 2, décision A) : une seule requête.
        UserEntity keeper = keeperOf(paris);
        UserEntity carrier = persistUser(Set.of(Role.SENDER, Role.TRAVELER));
        AnnouncementEntity trip = trip(paris, abidjan);
        jdbc.update("UPDATE announcements SET carrier_id = ? WHERE id = ?", carrier.getId(), trip.getId());
        BidEntity atStore = persistBid(trip, BidStatus.ACCEPTED);
        BidEntity byCarrier = persistBid(trip, BidStatus.ACCEPTED);

        depart(keeper, atStore);
        assertThat(announcementRepository.existsHandedToCarrierOrDepartedBy(trip.getId(), carrier.getId())).isFalse();
        assertThat(announcementRepository.existsHandedToCarrierOrDepartedBy(trip.getId(), null)).isFalse();

        depart(carrier, byCarrier);
        assertThat(announcementRepository.existsHandedToCarrierOrDepartedBy(trip.getId(), carrier.getId())).isTrue();
        assertThat(announcementRepository.existsHandedToCarrierOrDepartedBy(trip.getId(), keeper.getId())).isTrue();
        assertThat(announcementRepository.existsHandedToCarrierOrDepartedBy(trip.getId(), null)).isFalse();

        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/handover-to-carrier")
                        .with(both(carrier)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk());
        assertThat(announcementRepository.existsHandedToCarrierOrDepartedBy(trip.getId(), null)).isTrue();
    }

    @Test
    void batch_by_storekeeper_of_another_store_is_403_before_any_write() throws Exception {
        UserEntity arrivalKeeper = keeperOf(abidjan);
        AnnouncementEntity trip = trip(paris, abidjan);
        BidEntity bid = persistBid(trip, BidStatus.ACCEPTED);
        depart(keeperOf(paris), bid);

        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/handover-to-carrier")
                        .with(senderOnly(arrivalKeeper)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("wrong-store"));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'TRANSIT'",
                bid.getId())).isZero();
    }

    @Test
    void second_transit_on_store_trip_is_noop_200() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.ACCEPTED);
        depart(keeper, bid);

        String firstId = com.jayway.jsonpath.JsonPath.read(
                mockMvc.perform(post("/tracking/events").with(senderOnly(keeper))
                                .header(HttpHeaders.ACCEPT_LANGUAGE, "fr").contentType(MediaType.APPLICATION_JSON)
                                .content(scanBody(bid.getId(), "TRANSIT", null)))
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.eventType").value("TRANSIT"))
                        .andExpect(jsonPath("$.step").value("TRANSIT"))
                        .andExpect(jsonPath("$.stepLabel").value("En route"))
                        .andReturn().getResponse().getContentAsString(), "$.id");

        mockMvc.perform(post("/tracking/events").with(senderOnly(keeper)).header(HttpHeaders.ACCEPT_LANGUAGE, "fr")
                        .contentType(MediaType.APPLICATION_JSON).content(scanBody(bid.getId(), "TRANSIT", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(firstId))
                .andExpect(jsonPath("$.stepLabel").value("En route"));

        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'TRANSIT'",
                bid.getId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'SCAN_TRANSIT' AND actor_id = ?",
                keeper.getId())).isEqualTo(1);
    }

    @Test
    void transit_without_store_still_repeatable() throws Exception {
        BidEntity bid = persistBid(trip(null, null), BidStatus.ACCEPTED);
        depart(company, bid);

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/tracking/events").with(both(company)).header(HttpHeaders.ACCEPT_LANGUAGE, "fr")
                            .contentType(MediaType.APPLICATION_JSON).content(scanBody(bid.getId(), "TRANSIT", null)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.eventType").value("TRANSIT"))
                    .andExpect(jsonPath("$.stepLabel").value("En transit"));
        }
        // escales : deux étapes TRANSIT
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'TRANSIT'",
                bid.getId())).isEqualTo(2);
    }

    @Test
    void batch_on_trip_without_store_moves_handed_over_to_in_transit_once() throws Exception {
        // Décision B : « J'ai pris les colis » reste ouvert aux trajets sans magasin.
        AnnouncementEntity trip = trip(null, null);
        BidEntity bid = persistBid(trip, BidStatus.ACCEPTED);
        depart(company, bid);

        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/handover-to-carrier").with(both(company)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handedOver").value(1))
                .andExpect(jsonPath("$.alreadyDone").value(0));
        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/handover-to-carrier").with(both(company)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handedOver").value(0))
                .andExpect(jsonPath("$.alreadyDone").value(1));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.IN_TRANSIT);
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'TRANSIT'",
                bid.getId())).isEqualTo(1);
    }

    @Test
    void batch_and_single_transit_at_the_same_time_create_one_transit() throws Exception {
        UserEntity keeper = keeperOf(paris);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 8; round++) {
                AnnouncementEntity trip = trip(paris, abidjan);
                BidEntity bid = persistBid(trip, BidStatus.ACCEPTED);
                depart(keeper, bid);
                java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.Future<Integer> batch = pool.submit(() -> {
                    start.await();
                    return mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/handover-to-carrier")
                            .with(senderOnly(keeper))).andReturn().getResponse().getStatus();
                });
                java.util.concurrent.Future<Integer> single = pool.submit(() -> {
                    start.await();
                    return mockMvc.perform(post("/tracking/events").with(senderOnly(keeper))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(scanBody(bid.getId(), "TRANSIT", null)))
                            .andReturn().getResponse().getStatus();
                });
                start.countDown();
                assertThat(batch.get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(200);
                assertThat(single.get(30, java.util.concurrent.TimeUnit.SECONDS)).isIn(200, 201);
                assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'TRANSIT'",
                        bid.getId())).as("round %d", round).isEqualTo(1);
                assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus())
                        .isEqualTo(BidStatus.IN_TRANSIT);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void offline_batch_with_future_timestamp_is_422() throws Exception {
        UserEntity keeper = keeperOf(paris);
        AnnouncementEntity trip = trip(paris, abidjan);
        BidEntity bid = persistBid(trip, BidStatus.ACCEPTED);
        depart(keeper, bid);
        String future = LocalDateTime.now(ZoneOffset.UTC).plusMinutes(30).toString();

        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/handover-to-carrier")
                        .with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"offlineTimestamp\":\"" + future + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-timestamp"));
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'TRANSIT'",
                bid.getId())).isZero();

        // hors ligne dans le passé : accepté, heure hors ligne gardée
        String past = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(30).toString();
        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/handover-to-carrier")
                        .with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"offlineTimestamp\":\"" + past + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handedOver").value(1));
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'TRANSIT'"
                + " AND offline_timestamp IS NOT NULL", bid.getId())).isEqualTo(1);
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private void depart(UserEntity actor, BidEntity bid) throws Exception {
        mockMvc.perform(post("/tracking/events").with(both(actor)).contentType(MediaType.APPLICATION_JSON)
                        .content(scanBody(bid.getId(), "DEPART", null)))
                .andExpect(status().isCreated());
    }

    private static String scanBody(UUID bidId, String eventType, String offlineTimestamp) {
        return "{\"bidId\":\"" + bidId + "\",\"eventType\":\"" + eventType + "\""
                + (offlineTimestamp == null ? "" : ",\"offlineTimestamp\":\"" + offlineTimestamp + "\"") + "}";
    }

    private static String depositBody(UUID bidId, String photo, String qrToken) {
        return "{\"bidId\":\"" + bidId + "\",\"eventType\":\"DEPART\",\"scanMethod\":\"QR\",\"photoUrl\":\"" + photo
                + "\"" + (qrToken == null ? "" : ",\"qrToken\":\"" + qrToken + "\"") + "}";
    }

    private static RequestPostProcessor senderOnly(UserEntity user) {
        return authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"))));
    }

    private static RequestPostProcessor both(UserEntity user) {
        return authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    private static StoreEntity store(UUID companyId, String name) {
        return new StoreEntity(companyId, name, "12 rue Marcadet", "Paris", "FR", new BigDecimal("48.891200"),
                new BigDecimal("2.345600"), null, "Europe/Paris", "{}");
    }

    private UserEntity keeperOf(StoreEntity store) {
        UserEntity keeper = persistUser(Set.of(Role.SENDER));
        CompanyMemberEntity link = new CompanyMemberEntity(store.getCompanyId(), keeper.getId(),
                OffsetDateTime.now(ZoneOffset.UTC), CompanyMemberRole.STOREKEEPER, store.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        memberRepository.saveAndFlush(link);
        return keeper;
    }

    private UserEntity persistUser(Set<Role> roles) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("store-passages-it-" + UUID.randomUUID());
        user.setFirstName("Test");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(roles);
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private AnnouncementEntity trip(StoreEntity departure, StoreEntity arrival) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(company.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(LocalDate.now().plusDays(1));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Abidjan Cocody");
        a.setDeliveryLat(new BigDecimal("5.350000"));
        a.setDeliveryLng(new BigDecimal("-3.990000"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setDepartureStoreId(departure != null ? departure.getId() : null);
        a.setArrivalStoreId(arrival != null ? arrival.getId() : null);
        return announcementRepository.saveAndFlush(a);
    }

    private BidEntity persistBid(AnnouncementEntity a, BidStatus status) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(persistUser(Set.of(Role.SENDER)).getId());
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setStatus(status);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        return bidRepository.saveAndFlush(bid);
    }
}

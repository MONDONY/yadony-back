package com.yadony.api.signalements;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.city.GeoNamesDataLoader;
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
import com.yadony.api.matching.TransportMode;
import com.yadony.api.notifications.NotificationCaps;
import com.yadony.api.notifications.NotificationDispatcher;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Signaler un problème au guichet, de bout en bout (MockMvc, vrai Postgres, migrations Flyway jusqu'à V414) :
 * {@code POST /reports/parcel-issue} crée un signalement BID par {@code ReportService#createReport}, sans changer le
 * statut du colis, avec audit, et prévient la société et l'expéditeur après le commit (spec §9).
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class StoreParcelIssueIntegrationTest {

    private static final String RECIPIENT_PHONE = "+2250701020304";
    private static final String RECIPIENT_NAME = "Kouadio Brou";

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
        when(notificationDispatcher.messagesFor(any()))
                .thenAnswer(inv -> messagesResolver.forUser(inv.getArgument(0)));
        company = persistUser(Set.of(Role.SENDER, Role.TRAVELER));
        paris = storeRepository.saveAndFlush(store(company.getId(), "Magasin de Paris 18e"));
        abidjan = storeRepository.saveAndFlush(store(company.getId(), "Abidjan Cocody"));
    }

    // ── Tests du brief ───────────────────────────────────────────────────────

    @Test
    void storekeeper_reports_damaged_with_photo() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);
        String photoKey = "reports/" + keeper.getId() + "/" + UUID.randomUUID() + ".jpg";

        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(body(bid.getId(), "PARCEL_DAMAGED", photoKey, null)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").exists());

        Map<String, Object> report = jdbc.queryForMap(
                "SELECT target_type, target_id, reporter_id, reason, status, source FROM reports WHERE target_id = ?",
                bid.getId());
        assertThat(report.get("target_type")).isEqualTo("BID");
        assertThat(report.get("reporter_id")).isEqualTo(keeper.getId());
        assertThat(report.get("reason")).isEqualTo("PARCEL_DAMAGED");
        assertThat(report.get("status")).isEqualTo("OPEN");
        assertThat(report.get("source")).isEqualTo("USER");
        assertThat(count("SELECT COUNT(*) FROM report_photos WHERE object_key = ?", photoKey)).isEqualTo(1);

        // Audit : entité BID, motif, magasin, jamais de téléphone ni de nom de destinataire.
        Map<String, Object> audit = jdbc.queryForMap(
                "SELECT entity_type, actor_id, payload::text AS payload FROM audit_log"
                        + " WHERE action = 'STORE_PARCEL_ISSUE_REPORTED' AND entity_id = ?", bid.getId());
        assertThat(audit.get("entity_type")).isEqualTo("BID");
        assertThat(audit.get("actor_id")).isEqualTo(keeper.getId());
        String payload = (String) audit.get("payload");
        assertThat(payload).contains("PARCEL_DAMAGED").contains(paris.getId().toString());
        assertThat(payload).doesNotContain(RECIPIENT_PHONE).doesNotContain("Kouadio");
    }

    @Test
    void report_without_photo_ok() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);

        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(body(bid.getId(), "PARCEL_OPENED", null, null)))
                .andExpect(status().isCreated());

        assertThat(count("SELECT COUNT(*) FROM reports WHERE target_id = ? AND reason = 'PARCEL_OPENED'",
                bid.getId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM report_photos rp JOIN reports r ON r.id = rp.report_id"
                + " WHERE r.target_id = ?", bid.getId())).isZero();
    }

    @Test
    void other_store_403() throws Exception {
        // Le magasinier d'Abidjan signale au côté départ (par défaut, colis remis) : ce n'est pas son magasin.
        UserEntity arrivalKeeper = keeperOf(abidjan);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);

        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(arrivalKeeper))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(bid.getId(), "WRONG_PARCEL", null, null)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("wrong-store"))
                .andExpect(jsonPath("$.expectedStoreName").value("Magasin de Paris 18e"));

        assertThat(count("SELECT COUNT(*) FROM reports WHERE target_id = ?", bid.getId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'STORE_PARCEL_ISSUE_REPORTED'"
                + " AND entity_id = ?", bid.getId())).isZero();

        // Un magasinier d'une autre société n'a pas non plus de droit sur ce colis.
        UserEntity otherCompany = persistUser(Set.of(Role.SENDER, Role.TRAVELER));
        StoreEntity foreign = storeRepository.saveAndFlush(store(otherCompany.getId(), "Magasin ailleurs"));
        UserEntity foreignKeeper = keeperOf(foreign);
        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(foreignKeeper))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(bid.getId(), "WRONG_PARCEL", null, null)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("wrong-store"));
    }

    @Test
    void bid_status_unchanged() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);

        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(body(bid.getId(), "PARCEL_MISSING", null, null)))
                .andExpect(status().isCreated());

        BidEntity after = bidRepository.findById(bid.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ?", bid.getId())).isZero();
    }

    @Test
    void company_and_sender_notified_without_phone_in_payload() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);

        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(body(bid.getId(), "PARCEL_DAMAGED", null, null)))
                .andExpect(status().isCreated());

        ArgumentCaptor<String> titles = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> bodies = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, String>> datas = mapCaptor();
        verify(notificationDispatcher).notifyUser(eq(company.getId()), titles.capture(), bodies.capture(),
                datas.capture());
        assertTextOk(titles.getValue(), bodies.getValue(), datas.getValue(), bid);

        ArgumentCaptor<String> senderTitles = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> senderBodies = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, String>> senderDatas = mapCaptor();
        verify(notificationDispatcher).notifyUser(eq(bid.getSenderId()), senderTitles.capture(),
                senderBodies.capture(), senderDatas.capture());
        assertTextOk(senderTitles.getValue(), senderBodies.getValue(), senderDatas.getValue(), bid);

        // Le magasinier qui signale n'est pas notifié de son propre geste.
        verify(notificationDispatcher, never()).notifyUser(eq(keeper.getId()), any(), any(), any());
    }

    // ── Côtés, droits, validations ───────────────────────────────────────────

    @Test
    void arrival_keeper_reports_with_explicit_side_and_arrived_parcel_defaults_to_arrival() throws Exception {
        UserEntity arrivalKeeper = keeperOf(abidjan);
        BidEntity inTransit = persistBid(trip(paris, abidjan), BidStatus.IN_TRANSIT);

        // Colis en route, pas encore reçu : le côté se précise.
        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(arrivalKeeper))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(inTransit.getId(), "PARCEL_DAMAGED", null, "ARRIVAL")))
                .andExpect(status().isCreated());
        Map<String, Object> audit = jdbc.queryForMap("SELECT payload::text AS payload FROM audit_log"
                + " WHERE action = 'STORE_PARCEL_ISSUE_REPORTED' AND entity_id = ?", inTransit.getId());
        assertThat((String) audit.get("payload")).contains(abidjan.getId().toString()).contains("ARRIVAL");

        // Colis arrivé : le côté par défaut est l'arrivée.
        BidEntity arrived = persistBid(trip(paris, abidjan), BidStatus.ARRIVED);
        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(arrivalKeeper))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(arrived.getId(), "PARCEL_OPENED", null, null)))
                .andExpect(status().isCreated());

        // Et le magasinier du départ n'a aucun droit côté arrivée.
        UserEntity departureKeeper = keeperOf(paris);
        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(departureKeeper))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(arrived.getId(), "PARCEL_OPENED", null, null)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("wrong-store"));
    }

    @Test
    void creator_can_report_and_is_not_notified_of_own_report_but_sender_is() throws Exception {
        BidEntity bid = persistBid(trip(null, null), BidStatus.ACCEPTED);

        mockMvc.perform(post("/reports/parcel-issue").with(both(company)).contentType(MediaType.APPLICATION_JSON)
                        .content(body(bid.getId(), "WRONG_PARCEL", null, null)))
                .andExpect(status().isCreated());

        verify(notificationDispatcher, never()).notifyUser(eq(company.getId()), any(), any(), any());
        verify(notificationDispatcher).notifyUser(eq(bid.getSenderId()), any(), any(), any());
        Map<String, Object> audit = jdbc.queryForMap("SELECT payload::text AS payload FROM audit_log"
                + " WHERE action = 'STORE_PARCEL_ISSUE_REPORTED' AND entity_id = ?", bid.getId());
        assertThat((String) audit.get("payload")).contains("WRONG_PARCEL");
    }

    @Test
    void unrelated_user_and_the_sender_are_403_parcel_issue_forbidden() throws Exception {
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);
        UserEntity stranger = persistUser(Set.of(Role.SENDER));
        UserEntity sender = userRepository.findById(bid.getSenderId()).orElseThrow();

        for (UserEntity caller : List.of(stranger, sender)) {
            mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(caller))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body(bid.getId(), "PARCEL_DAMAGED", null, null)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("parcel-issue-forbidden"));
        }
        assertThat(count("SELECT COUNT(*) FROM reports WHERE target_id = ?", bid.getId())).isZero();
    }

    @Test
    void reason_outside_the_four_choices_is_422() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);

        for (String reason : List.of("OTHER", "SPAM", "SCAM_ATTEMPT")) {
            mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body(bid.getId(), reason, null, null)))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("parcel-issue-reason-invalid"));
        }
        assertThat(count("SELECT COUNT(*) FROM reports WHERE target_id = ?", bid.getId())).isZero();
    }

    @Test
    void missing_fields_are_422_and_unknown_bid_is_404() throws Exception {
        UserEntity keeper = keeperOf(paris);
        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"PARCEL_DAMAGED\"}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(body(UUID.randomUUID(), "PARCEL_DAMAGED", null, null)))
                .andExpect(status().isNotFound());
    }

    @Test
    void parcel_not_in_custody_is_422() throws Exception {
        UserEntity keeper = keeperOf(paris);
        for (BidStatus status : List.of(BidStatus.PENDING, BidStatus.COMPLETED, BidStatus.CANCELLED)) {
            BidEntity bid = persistBid(trip(paris, abidjan), status);
            mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body(bid.getId(), "PARCEL_DAMAGED", null, null)))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("parcel-issue-not-available"));
        }
    }

    @Test
    void photo_of_someone_else_is_refused() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);
        String foreignKey = "reports/" + UUID.randomUUID() + "/" + UUID.randomUUID() + ".jpg";

        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(body(bid.getId(), "PARCEL_DAMAGED", foreignKey, null)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("photo-not-owned"));
        assertThat(count("SELECT COUNT(*) FROM reports WHERE target_id = ?", bid.getId())).isZero();
    }

    @Test
    void the_four_reasons_are_not_open_to_the_generic_reports_endpoint() throws Exception {
        UserEntity stranger = persistUser(Set.of(Role.SENDER));
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);

        mockMvc.perform(post("/reports").with(senderOnly(stranger)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetType\":\"BID\",\"targetId\":\"" + bid.getId()
                                + "\",\"reason\":\"PARCEL_DAMAGED\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("reason-not-applicable"));
        assertThat(count("SELECT COUNT(*) FROM reports WHERE target_id = ?", bid.getId())).isZero();
    }

    // ── Correction tour 1 : pas de spam, une transaction par destinataire ────

    @Test
    void same_reporter_same_parcel_same_reason_is_idempotent() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);

        String first = mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(bid.getId(), "PARCEL_DAMAGED", null, null)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String second = mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(bid.getId(), "PARCEL_DAMAGED", null, null)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(second).isEqualTo(first);
        assertThat(count("SELECT COUNT(*) FROM reports WHERE target_id = ?", bid.getId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'STORE_PARCEL_ISSUE_REPORTED'"
                + " AND entity_id = ?", bid.getId())).isEqualTo(1);
        verify(notificationDispatcher, times(1)).notifyUser(eq(company.getId()), any(), any(), any());
        verify(notificationDispatcher, times(1)).notifyUser(eq(bid.getSenderId()), any(), any(), any());
    }

    @Test
    void a_closed_report_does_not_make_the_next_one_a_duplicate() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);
        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                .content(body(bid.getId(), "PARCEL_DAMAGED", null, null))).andExpect(status().isCreated());
        jdbc.update("UPDATE reports SET status = 'RESOLVED' WHERE target_id = ?", bid.getId());

        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                .content(body(bid.getId(), "PARCEL_DAMAGED", null, null))).andExpect(status().isCreated());

        assertThat(count("SELECT COUNT(*) FROM reports WHERE target_id = ?", bid.getId())).isEqualTo(2);
    }

    @Test
    void second_reporter_within_hour_creates_report_without_new_notification() throws Exception {
        UserEntity first = keeperOf(paris);
        UserEntity second = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);

        for (UserEntity keeper : List.of(first, second)) {
            mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body(bid.getId(), "PARCEL_DAMAGED", null, null)))
                    .andExpect(status().isCreated());
        }

        assertThat(count("SELECT COUNT(*) FROM reports WHERE target_id = ?", bid.getId())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'STORE_PARCEL_ISSUE_REPORTED'"
                + " AND entity_id = ?", bid.getId())).isEqualTo(2);
        verify(notificationDispatcher, times(1)).notifyUser(eq(company.getId()), any(), any(), any());
        verify(notificationDispatcher, times(1)).notifyUser(eq(bid.getSenderId()), any(), any(), any());
    }

    @Test
    void notification_resumes_after_an_hour() throws Exception {
        UserEntity first = keeperOf(paris);
        UserEntity second = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);
        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(first)).contentType(MediaType.APPLICATION_JSON)
                .content(body(bid.getId(), "PARCEL_DAMAGED", null, null))).andExpect(status().isCreated());
        jdbc.update("UPDATE reports SET created_at = created_at - interval '2 hours' WHERE target_id = ?",
                bid.getId());

        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(second)).contentType(MediaType.APPLICATION_JSON)
                .content(body(bid.getId(), "PARCEL_DAMAGED", null, null))).andExpect(status().isCreated());

        verify(notificationDispatcher, times(2)).notifyUser(eq(company.getId()), any(), any(), any());
    }

    @Test
    void other_reason_notifies() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);

        for (String reason : List.of("PARCEL_DAMAGED", "PARCEL_OPENED")) {
            mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body(bid.getId(), reason, null, null)))
                    .andExpect(status().isCreated());
        }

        assertThat(count("SELECT COUNT(*) FROM reports WHERE target_id = ?", bid.getId())).isEqualTo(2);
        verify(notificationDispatcher, times(2)).notifyUser(eq(company.getId()), any(), any(), any());
        verify(notificationDispatcher, times(2)).notifyUser(eq(bid.getSenderId()), any(), any(), any());
    }

    @Test
    void each_recipient_gets_its_own_transaction_so_a_failed_first_does_not_lose_the_second() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan), BidStatus.HANDED_OVER);
        java.util.Map<UUID, org.springframework.transaction.TransactionStatus> seen =
                new java.util.concurrent.ConcurrentHashMap<>();
        java.util.Map<UUID, Boolean> rollbackOnlyAtStart = new java.util.concurrent.ConcurrentHashMap<>();
        org.mockito.Mockito.doAnswer(inv -> {
            UUID to = inv.getArgument(0);
            var tx = org.springframework.transaction.interceptor.TransactionAspectSupport.currentTransactionStatus();
            seen.put(to, tx);
            rollbackOnlyAtStart.put(to, tx.isRollbackOnly());
            if (to.equals(company.getId())) {
                // Une persistance en échec : la transaction du premier destinataire est condamnée.
                tx.setRollbackOnly();
                throw new IllegalStateException("persist KO");
            }
            return null;
        }).when(notificationDispatcher).notifyUser(any(), any(), any(), any());

        mockMvc.perform(post("/reports/parcel-issue").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                .content(body(bid.getId(), "PARCEL_DAMAGED", null, null))).andExpect(status().isCreated());

        assertThat(seen).containsKeys(company.getId(), bid.getSenderId());
        assertThat(seen.get(bid.getSenderId())).isNotSameAs(seen.get(company.getId()));
        assertThat(rollbackOnlyAtStart.get(bid.getSenderId())).isFalse();
        assertThat(seen.get(bid.getSenderId()).isNewTransaction()).isTrue();
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private void assertTextOk(String title, String text, Map<String, String> data, BidEntity bid) {
        assertThat(title).isNotBlank().hasSizeLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
        assertThat(text).isNotBlank().hasSizeLessThanOrEqualTo(NotificationCaps.BODY_MAX);
        assertThat(text).contains(bid.getTrackingNumber());
        assertThat(data).containsEntry("type", "STORE_PARCEL_ISSUE")
                .containsEntry("bidId", bid.getId().toString());
        String everything = title + " " + text + " " + data;
        assertThat(everything).doesNotContain(RECIPIENT_PHONE).doesNotContain("0701020304")
                .doesNotContain("Kouadio").doesNotContain("Brou");
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, String>> mapCaptor() {
        return ArgumentCaptor.forClass((Class<Map<String, String>>) (Class<?>) Map.class);
    }

    private static String body(UUID bidId, String reason, String photoKey, String side) {
        return "{\"bidId\":\"" + bidId + "\",\"reason\":\"" + reason + "\""
                + (photoKey == null ? "" : ",\"photoKey\":\"" + photoKey + "\"")
                + (side == null ? "" : ",\"side\":\"" + side + "\"") + "}";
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
        user.setFirebaseUid("parcel-issue-it-" + UUID.randomUUID());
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
        a.setDepartureDate(LocalDate.now(ZoneOffset.UTC).minusDays(2));
        a.setDepartureTime(LocalTime.of(6, 0));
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
        bid.setRecipientName(RECIPIENT_NAME);
        bid.setRecipientPhone(RECIPIENT_PHONE);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        return bidRepository.saveAndFlush(bid);
    }
}

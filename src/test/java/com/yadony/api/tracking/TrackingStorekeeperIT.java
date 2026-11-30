package com.yadony.api.tracking;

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
import com.yadony.api.notifications.NotificationDispatcher;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Magasinier sur le suivi, de bout en bout (MockMvc, vrai Postgres, migrations Flyway jusqu'à V411) : rôle SENDER
 * seul suffit, chaque étape garde son auteur et son magasin, un rejeu hors ligne au mauvais magasin n'écrit rien.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class TrackingStorekeeperIT {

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
        org.mockito.Mockito.when(notificationDispatcher.messagesFor(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> messagesResolver.forUser(inv.getArgument(0)));
        company = persistUser(Set.of(Role.SENDER, Role.TRAVELER));
        paris = storeRepository.saveAndFlush(store(company.getId(), "Magasin de Paris 18e"));
        abidjan = storeRepository.saveAndFlush(store(company.getId(), "Abidjan Cocody"));
    }

    // ── Tests ────────────────────────────────────────────────────────────────

    @Test
    void storekeeper_with_sender_role_only_can_scan_depart() throws Exception {
        UserEntity keeper = keeperOf(paris);
        BidEntity bid = persistBid(trip(paris, abidjan, false), BidStatus.ACCEPTED);

        mockMvc.perform(post("/tracking/events").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(scanBody(bid.getId(), "DEPART", null)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.eventType").value("DEPART"));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        Map<String, Object> row = eventRow(bid.getId(), "DEPART");
        assertThat(row.get("actor_id")).isEqualTo(keeper.getId());
        assertThat(row.get("store_id")).isEqualTo(paris.getId());
        // audits existants gardés, plus la trace du magasinier
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'SCAN_DEPART' AND actor_id = ?",
                keeper.getId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'TRACKING_SCAN_BY_STOREKEEPER'"
                + " AND entity_id = ? AND actor_id = ?", bid.getId(), keeper.getId())).isEqualTo(1);
    }

    @Test
    void scan_records_actor_and_store() throws Exception {
        // trajet sans magasin : le créateur scanne, magasin null
        BidEntity plain = persistBid(trip(null, null, false), BidStatus.ACCEPTED);
        mockMvc.perform(post("/tracking/events").with(both(company)).contentType(MediaType.APPLICATION_JSON)
                        .content(scanBody(plain.getId(), "DEPART", null)))
                .andExpect(status().isCreated());
        Map<String, Object> plainRow = eventRow(plain.getId(), "DEPART");
        assertThat(plainRow.get("actor_id")).isEqualTo(company.getId());
        assertThat(plainRow.get("store_id")).isNull();

        // trajet avec magasins : le créateur au départ garde le magasin du côté
        AnnouncementEntity withStores = trip(paris, abidjan, true);
        BidEntity bid = persistBid(withStores, BidStatus.ACCEPTED);
        mockMvc.perform(post("/tracking/events").with(both(company)).contentType(MediaType.APPLICATION_JSON)
                        .content(scanBody(bid.getId(), "DEPART", null)))
                .andExpect(status().isCreated());
        assertThat(eventRow(bid.getId(), "DEPART").get("store_id")).isEqualTo(paris.getId());

        // magasinier du départ : TRANSIT à son nom et à son magasin
        UserEntity departureKeeper = keeperOf(paris);
        mockMvc.perform(post("/tracking/events").with(senderOnly(departureKeeper))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(scanBody(bid.getId(), "TRANSIT", null)))
                .andExpect(status().isCreated());
        Map<String, Object> transit = eventRow(bid.getId(), "TRANSIT");
        assertThat(transit.get("actor_id")).isEqualTo(departureKeeper.getId());
        assertThat(transit.get("store_id")).isEqualTo(paris.getId());

        // magasinier de l'arrivée : livraison avec le code, à son nom et à son magasin
        String code = bidRepository.findById(bid.getId()).orElseThrow().getConfirmationCode();
        UserEntity arrivalKeeper = keeperOf(abidjan);
        mockMvc.perform(post("/tracking/" + bid.getId() + "/confirm-delivery").with(senderOnly(arrivalKeeper))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmationCode\":\"" + code + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventType").value("ARRIVEE"));
        Map<String, Object> arrivee = eventRow(bid.getId(), "ARRIVEE");
        assertThat(arrivee.get("actor_id")).isEqualTo(arrivalKeeper.getId());
        assertThat(arrivee.get("store_id")).isEqualTo(abidjan.getId());
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.COMPLETED);
    }

    @Test
    void offline_replay_by_wrong_store_is_403_and_nothing_written() throws Exception {
        UserEntity arrivalKeeper = keeperOf(abidjan);
        BidEntity bid = persistBid(trip(paris, abidjan, false), BidStatus.ACCEPTED);
        String offline = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(30).toString();

        mockMvc.perform(post("/tracking/events").with(senderOnly(arrivalKeeper))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(scanBody(bid.getId(), "DEPART", offline)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("wrong-store"))
                .andExpect(jsonPath("$.expectedStoreName").value("Magasin de Paris 18e"));

        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ?", bid.getId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE actor_id = ?", arrivalKeeper.getId())).isZero();
        BidEntity after = bidRepository.findById(bid.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(BidStatus.ACCEPTED);
        assertThat(after.getConfirmationCode()).isNull();
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private static String scanBody(UUID bidId, String eventType, String offlineTimestamp) {
        return "{\"bidId\":\"" + bidId + "\",\"eventType\":\"" + eventType + "\""
                + (offlineTimestamp == null ? "" : ",\"offlineTimestamp\":\"" + offlineTimestamp + "\"") + "}";
    }

    private static RequestPostProcessor senderOnly(UserEntity user) {
        return authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"))));
    }

    private static RequestPostProcessor both(UserEntity user) {
        return authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private Map<String, Object> eventRow(UUID bidId, String type) {
        return jdbc.queryForMap("SELECT actor_id, store_id FROM tracking_events WHERE bid_id = ? AND event_type = ?",
                bidId, type);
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
        user.setFirebaseUid("tracking-keeper-it-" + UUID.randomUUID());
        user.setFirstName("Test");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(roles);
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private AnnouncementEntity trip(StoreEntity departure, StoreEntity arrival, boolean departed) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(company.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(departed ? LocalDate.now(ZoneOffset.UTC).minusDays(2) : LocalDate.now().plusDays(1));
        if (departed) {
            a.setDepartureTime(LocalTime.of(6, 0));
        }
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

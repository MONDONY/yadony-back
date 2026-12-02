package com.yadony.api.matching;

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
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code mark-arrived} ouvert au porteur (spec §6, précisions du passage 3) ; la modification des instructions reste
 * au créateur. Sur un trajet avec magasin d'arrivée, les instructions par défaut sont celles du magasin.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class MarkArrivedCarrierTest {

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
        // Le porteur n'agit (mark-arrived) que l'écran du porteur allumé (revue finale, point 13).
        registry.add("yadony.company.carrier-ui.enabled", () -> true);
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
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private UserEntity company;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.when(notificationDispatcher.messagesFor(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> messagesResolver.forUser(inv.getArgument(0)));
        company = persistUser(KycStatus.VERIFIED);
    }

    @Test
    void carrier_can_mark_arrived_but_not_update_instructions() throws Exception {
        UserEntity carrier = persistUser(KycStatus.VERIFIED);
        AnnouncementEntity trip = trip(null, carrier);
        BidEntity bid = persistBid(trip, BidStatus.IN_TRANSIT);

        mockMvc.perform(post("/announcements/" + trip.getId() + "/mark-arrived").with(as(carrier))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"arrivalInstructions\":\"Gare routière d'Adjamé\"}"))
                .andExpect(status().isOk());

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ARRIVED);
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getArrivalInstructions())
                .isEqualTo("Gare routière d'Adjamé");
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'TRIP_ARRIVED' AND actor_id = ?",
                carrier.getId())).isEqualTo(1);

        mockMvc.perform(patch("/announcements/" + trip.getId() + "/arrival-instructions").with(as(carrier))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"arrivalInstructions\":\"Ailleurs\"}"))
                .andExpect(status().isForbidden());
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getArrivalInstructions())
                .isEqualTo("Gare routière d'Adjamé");

        // le créateur, lui, peut toujours les modifier
        mockMvc.perform(patch("/announcements/" + trip.getId() + "/arrival-instructions").with(as(company))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"arrivalInstructions\":\"Agence de Treichville\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void carrier_without_kyc_cannot_mark_arrived() throws Exception {
        UserEntity carrier = persistUser(KycStatus.PENDING);
        AnnouncementEntity trip = trip(null, carrier);
        BidEntity bid = persistBid(trip, BidStatus.HANDED_OVER);

        mockMvc.perform(post("/announcements/" + trip.getId() + "/mark-arrived").with(as(carrier)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("carrier-kyc-required"));
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
    }

    @Test
    void storekeeper_cannot_mark_arrived() throws Exception {
        StoreEntity store = storeRepository.saveAndFlush(store());
        UserEntity keeper = persistUser(KycStatus.VERIFIED);
        CompanyMemberEntity link = new CompanyMemberEntity(company.getId(), keeper.getId(),
                OffsetDateTime.now(ZoneOffset.UTC), CompanyMemberRole.STOREKEEPER, store.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        memberRepository.saveAndFlush(link);
        AnnouncementEntity trip = trip(store, null);
        BidEntity bid = persistBid(trip, BidStatus.HANDED_OVER);

        mockMvc.perform(post("/announcements/" + trip.getId() + "/mark-arrived").with(as(keeper)))
                .andExpect(status().isForbidden());
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
    }

    @Test
    void mark_arrived_on_store_trip_defaults_instructions_to_the_store() throws Exception {
        StoreEntity store = storeRepository.saveAndFlush(store());
        AnnouncementEntity trip = trip(store, null);
        persistBid(trip, BidStatus.IN_TRANSIT);

        mockMvc.perform(post("/announcements/" + trip.getId() + "/mark-arrived").with(as(company)))
                .andExpect(status().isOk());

        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getArrivalInstructions())
                .isEqualTo("Abidjan Cocody, Rue des Jardins, Cocody.");
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private static RequestPostProcessor as(UserEntity user) {
        return authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    private StoreEntity store() {
        return new StoreEntity(company.getId(), "Abidjan Cocody", "Rue des Jardins, Cocody", "Abidjan", "CI",
                new BigDecimal("5.359900"), new BigDecimal("-3.987100"), null, "Africa/Abidjan", "{}");
    }

    private UserEntity persistUser(KycStatus kyc) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("mark-arrived-carrier-" + UUID.randomUUID());
        user.setFirstName("Test");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(kyc);
        user.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private AnnouncementEntity trip(StoreEntity arrivalStore, UserEntity carrier) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(company.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(LocalDate.now().minusDays(1));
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
        a.setStatus(AnnouncementStatus.IN_PROGRESS);
        a.setArrivalStoreId(arrivalStore != null ? arrivalStore.getId() : null);
        AnnouncementEntity saved = announcementRepository.saveAndFlush(a);
        if (carrier != null) {
            jdbc.update("UPDATE announcements SET carrier_id = ? WHERE id = ?", carrier.getId(), saved.getId());
        }
        return saved;
    }

    private BidEntity persistBid(AnnouncementEntity a, BidStatus status) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(persistUser(KycStatus.VERIFIED).getId());
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setStatus(status);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        return bidRepository.saveAndFlush(bid);
    }
}

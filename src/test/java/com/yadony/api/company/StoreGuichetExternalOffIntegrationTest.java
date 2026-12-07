package com.yadony.api.company;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.city.GeoNamesDataLoader;
import com.yadony.api.common.CompanyTestData;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.tracking.TrackingEventEntity;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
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
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Guichet des magasins avec les colis hors Yadony ÉTEINTS ({@code yadony.external-parcels.enabled} faux, comme en
 * production aujourd'hui) : le guichet ne voit que des colis Yadony, sans aucune erreur ni 404 global.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class StoreGuichetExternalOffIntegrationTest {

    private static final String HOURS = "{\"monday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}]}";
    private static final AtomicLong NUMBERS = new AtomicLong(Math.floorMod(System.nanoTime(), 900_000_000L));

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
        registry.add("yadony.external-parcels.enabled", () -> false);
    }

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired StoreRepository storeRepository;
    @Autowired TrackingEventRepository trackingEventRepository;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private final ObjectMapper mapper = new ObjectMapper();

    private UserEntity company;
    private StoreEntity paris;
    private StoreEntity abidjan;
    private BidEntity arrived;

    @BeforeEach
    void setUp() {
        CompanyTestData.wipe(jdbc);
        company = persistUser(Set.of(Role.SENDER, Role.TRAVELER), "Kone", "Transports");
        paris = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Paris 18e", "Rue des Jardins", "Paris",
                "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"), null, "Europe/Paris", HOURS));
        abidjan = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Abidjan Cocody", "Rue des Jardins",
                "Abidjan", "CI", new BigDecimal("5.359900"), new BigDecimal("-3.987100"), null, "Africa/Abidjan",
                HOURS));
        UserEntity sender = persistUser(Set.of(Role.SENDER), "Aïssata", "Koné");
        AnnouncementEntity trip = trip();
        arrived = persistBid(trip, sender);
    }

    @AfterEach
    void wipe() {
        CompanyTestData.wipe(jdbc);
    }

    @Test
    void list_has_only_yadony_parcels_without_the_external_identifier() throws Exception {
        String body = mockMvc.perform(get("/company/stores/" + abidjan.getId() + "/parcels").param("tab", "TO_DELIVER")
                        .with(owner())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode rows = mapper.readTree(body).get("content");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("kind").asText()).isEqualTo("APP");
        assertThat(rows.get(0).get("bidId").asText()).isEqualTo(arrived.getId().toString());
        assertThat(rows.get(0).has("externalParcelId")).isFalse();
    }

    @Test
    void lookup_still_finds_yadony_parcels_and_external_urls_are_not_found_without_error() throws Exception {
        String byNumber = lookup(arrived.getTrackingNumber());
        String byExternalUrl = lookup("https://yadony.com/c/" + "A".repeat(43));
        String unknownNumber = lookup("DON-ZZZZZZZZ");

        assertThat(mapper.readTree(byNumber).get("match").asText()).isEqualTo("FOUND");
        assertThat(byExternalUrl).isEqualTo("{\"match\":\"NOT_FOUND\"}");
        assertThat(unknownNumber).isEqualTo("{\"match\":\"NOT_FOUND\"}");
    }

    @Test
    void journal_has_only_yadony_steps_without_error() throws Exception {
        TrackingEventEntity event = new TrackingEventEntity();
        event.setBidId(arrived.getId());
        event.setEventType(TrackingEventType.STORE_ARRIVAL);
        event.setScannedAt(java.time.LocalDateTime.now(ZoneOffset.UTC));
        event.setActorId(company.getId());
        event.setStoreId(abidjan.getId());
        trackingEventRepository.saveAndFlush(event);

        String body = mockMvc.perform(get("/company/stores/" + abidjan.getId() + "/journal").with(owner()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode entries = mapper.readTree(body);
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).get("kind").asText()).isEqualTo("APP");
        assertThat(entries.get(0).get("step").asText()).isEqualTo("STORE_ARRIVAL");
    }

    private String lookup(String q) throws Exception {
        return mockMvc.perform(post("/company/stores/" + abidjan.getId() + "/lookup")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(java.util.Map.of("q", q))).with(owner()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private RequestPostProcessor owner() {
        return authentication(new UsernamePasswordAuthenticationToken(company.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private UserEntity persistUser(Set<Role> roles, String firstName, String lastName) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("store-guichet-off-it-" + UUID.randomUUID());
        user.setFirstName(firstName);
        user.setLastName(lastName);
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(roles);
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private AnnouncementEntity trip() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(company.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(LocalDate.now().plusDays(5));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Rue des Jardins");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Rue des Jardins");
        a.setDeliveryLat(new BigDecimal("5.350000"));
        a.setDeliveryLng(new BigDecimal("-3.990000"));
        a.setAvailableKg(new BigDecimal("30.00"));
        a.setTotalKg(new BigDecimal("30.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setDepartureStoreId(paris.getId());
        a.setArrivalStoreId(abidjan.getId());
        return announcementRepository.saveAndFlush(a);
    }

    private BidEntity persistBid(AnnouncementEntity a, UserEntity sender) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(sender.getId());
        bid.setRecipientName("Éloïse Traoré");
        bid.setRecipientPhone("+2250707070707");
        bid.setDescription("Tissus wax");
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setNegotiatedNetEur(new BigDecimal("42.00"));
        bid.setStatus(BidStatus.ARRIVED);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        long n = NUMBERS.incrementAndGet();
        bid.setTrackingNumber("DON-" + String.format("%8s", Long.toString(n, 36).toUpperCase()).replace(' ', '0'));
        return bidRepository.saveAndFlush(bid);
    }
}

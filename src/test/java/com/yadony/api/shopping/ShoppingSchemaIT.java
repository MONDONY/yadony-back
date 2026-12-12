package com.yadony.api.shopping;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.city.GeoNamesDataLoader;
import com.yadony.api.common.CompanyTestData;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.CapacityUnit;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.TransportMode;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Schéma des colis d'achat en ligne (V430) sur PostgreSQL embarqué, Flyway réel et {@code ddl-auto=validate} :
 * valeur par défaut {@code STANDARD} des colis existants, relecture des deux entités, contrainte de provenance du
 * suivi étendue à {@code SHOPPING_RECEPTION}.
 */
@SpringBootTest
@ActiveProfiles("e2e")
class ShoppingSchemaIT {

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
    }

    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired ShoppingParcelRepository parcels;
    @Autowired ShoppingOrderRepository orders;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean StorageService storage;
    // Import de dizaines de milliers de villes au démarrage, inutile ici.
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private UserEntity user;
    private BidEntity bid;

    @BeforeEach
    void setUp() {
        cleanUp();
        user = persistUser();
        AnnouncementEntity trip = persistTrip();
        bid = new BidEntity();
        bid.setAnnouncementId(trip.getId());
        bid.setSenderId(user.getId());
        bid.setWeightKg(new BigDecimal("2.00"));
        bid.setStatus(BidStatus.PENDING);
        bid = bidRepository.saveAndFlush(bid);
    }

    @AfterEach
    void wipe() {
        cleanUp();
    }

    private void cleanUp() {
        jdbc.update("DELETE FROM shopping_orders");
        jdbc.update("DELETE FROM shopping_parcels");
        CompanyTestData.wipe(jdbc);
    }

    @Test
    void migrationCreatesShoppingTables() {
        // Un colis existant garde la nature STANDARD (valeur par défaut de la colonne).
        assertThat(jdbc.queryForObject("SELECT parcel_kind FROM bids WHERE id = ?", String.class, bid.getId()))
                .isEqualTo("STANDARD");
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getParcelKind()).isEqualTo(ParcelKind.STANDARD);

        ShoppingParcelEntity parcel = new ShoppingParcelEntity(bid.getId(), "Amazon", LocalDate.now().plusDays(5));
        parcel.setMerchantCode("amazon");
        parcel.setReceptionLabel("Chez Awa");
        parcel.setReceptionStreet("12 rue Marcadet");
        parcel.setReceptionPostalCode("75018");
        parcel.setReceptionCity("Paris");
        parcel.setReceptionCountry("FR");
        parcel.setReceptionRecipientName("Awa Diallo");
        parcel.setReceivedWeightKg(new BigDecimal("1.85"));
        parcel.setReceivedPhotoKeys("tracking/a/1.jpg,tracking/a/2.jpg");
        parcel.setConsentAt(LocalDateTime.now());
        parcels.saveAndFlush(parcel);

        ShoppingParcelEntity reloaded = parcels.findByBidId(bid.getId()).orElseThrow();
        assertThat(reloaded.getState()).isEqualTo(ShoppingParcelState.AWAITING_CONSENT);
        assertThat(reloaded.getMerchantName()).isEqualTo("Amazon");
        assertThat(reloaded.getReceivedWeightKg()).isEqualByComparingTo("1.85");
        assertThat(reloaded.getReceivedPhotoKeys()).isEqualTo("tracking/a/1.jpg,tracking/a/2.jpg");
        assertThat(reloaded.getDeferralCount()).isZero();

        ShoppingOrderEntity second = new ShoppingOrderEntity(bid.getId(), "ORD-2", new BigDecimal("12.50"), "EUR");
        ShoppingOrderEntity first = new ShoppingOrderEntity(bid.getId(), "ORD-1", new BigDecimal("40.00"), "EUR");
        first.setTrackingUrl("https://example.test/suivi/1");
        first.setCaptureKey("bids/" + bid.getId() + "/capture.jpg");
        orders.saveAndFlush(first);
        orders.saveAndFlush(second);

        assertThat(orders.findByBidIdOrderByCreatedAtAsc(bid.getId())).extracting(ShoppingOrderEntity::getOrderNumber)
                .containsExactly("ORD-1", "ORD-2");
    }

    @Test
    void oneLiveShoppingParcelPerBid() {
        parcels.saveAndFlush(new ShoppingParcelEntity(bid.getId(), "Amazon", LocalDate.now().plusDays(5)));

        assertThatThrownBy(() -> parcels.saveAndFlush(
                new ShoppingParcelEntity(bid.getId(), "Zalando", LocalDate.now().plusDays(6))))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void shoppingKindIsStoredAndAnOrderAmountMustBePositive() {
        bid.setParcelKind(ParcelKind.SHOPPING);
        bidRepository.saveAndFlush(bid);
        assertThat(jdbc.queryForObject("SELECT parcel_kind FROM bids WHERE id = ?", String.class, bid.getId()))
                .isEqualTo("SHOPPING");

        assertThatThrownBy(() -> orders.saveAndFlush(
                new ShoppingOrderEntity(bid.getId(), "ORD-0", BigDecimal.ZERO, "EUR")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void trackingEventAcceptsShoppingReceptionScanMethodAndRefusesUnknownOnes() {
        String insert = "INSERT INTO tracking_events (id, bid_id, event_type, scanned_at, scan_method) "
                + "VALUES (?, ?, 'DEPART', NOW(), ?)";

        jdbc.update(insert, UUID.randomUUID(), bid.getId(), "SHOPPING_RECEPTION");

        assertThat(jdbc.queryForObject("SELECT scan_method FROM tracking_events WHERE bid_id = ?", String.class,
                bid.getId())).isEqualTo("SHOPPING_RECEPTION");
        assertThatThrownBy(() -> jdbc.update(insert, UUID.randomUUID(), bid.getId(), "TELEPATHY"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private UserEntity persistUser() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-shopping-schema");
        u.setUsername("shoppingschema");
        u.setFirstName("Shopping");
        u.setLastName("Test");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        return userRepository.saveAndFlush(u);
    }

    private AnnouncementEntity persistTrip() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(user.getId());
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
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("5.00"));
        a.setStatus(AnnouncementStatus.ACTIVE);
        return announcementRepository.saveAndFlush(a);
    }
}

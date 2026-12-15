package com.yadony.api.shopping;

import com.yadony.api.city.GeoNamesDataLoader;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Colonnes du lot 3 (V437) sur PostgreSQL embarqué, Flyway réel et {@code ddl-auto=validate} : une fiche écrite sans
 * acheteur vaut {@code SENDER}, la base refuse un acheteur inconnu, et la boutique d'un article s'écrit et se relit.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Achat en ligne : acheteur et boutique des articles, schéma V437 (Postgres)")
class ShoppingParcelPurchaserSchemaIT {

    private static final String URL = "https://www.zara.com/fr/fr/robe-midi-p02731.html";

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

    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired ShoppingParcelRepository parcels;
    @Autowired ShoppingParcelItemRepository items;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean StorageService storage;
    // Import de dizaines de milliers de villes au démarrage, inutile ici.
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private ShoppingBidFixtures fx;
    private AnnouncementEntity trip;

    @BeforeEach
    void setUp() {
        fx = new ShoppingBidFixtures(jdbc, announcementRepository);
        trip = fx.planeTrip(30);
    }

    private BidEntity bid() {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(trip.getId());
        bid.setSenderId(fx.sender().id());
        bid.setWeightKg(new BigDecimal("2.00"));
        bid.setStatus(BidStatus.PENDING);
        return bidRepository.saveAndFlush(bid);
    }

    private void insertParcel(UUID bidId, String purchaser) {
        if (purchaser == null) {
            jdbc.update("""
                    INSERT INTO shopping_parcels (id, bid_id, state, merchant_name, expected_delivery_date,
                                                  created_at, updated_at)
                    VALUES (?, ?, 'AWAITING_CONSENT', 'Zara', ?, now(), now())
                    """, UUID.randomUUID(), bidId, LocalDate.now().plusDays(5));
        } else {
            jdbc.update("""
                    INSERT INTO shopping_parcels (id, bid_id, state, merchant_name, expected_delivery_date, purchaser,
                                                  created_at, updated_at)
                    VALUES (?, ?, 'AWAITING_CONSENT', 'Zara', ?, ?, now(), now())
                    """, UUID.randomUUID(), bidId, LocalDate.now().plusDays(5), purchaser);
        }
    }

    @Test
    @DisplayName("une fiche écrite sans acheteur (avant le lot 3) vaut SENDER, relue par l'entité")
    void purchaserDefaultsToSender() {
        BidEntity bid = bid();
        insertParcel(bid.getId(), null);

        assertThat(parcels.findByBidId(bid.getId())).get()
                .extracting(ShoppingParcelEntity::getPurchaser).isEqualTo("SENDER");
    }

    @Test
    @DisplayName("acheteur inconnu refusé par la base ; TRAVELER, réservé, accepté par la contrainte")
    void unknownPurchaserRefusedByDatabase() {
        assertThatThrownBy(() -> insertParcel(bid().getId(), "COURIER"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("chk_shopping_parcels_purchaser");

        BidEntity traveler = bid();
        insertParcel(traveler.getId(), "TRAVELER");
        assertThat(jdbc.queryForObject("SELECT purchaser FROM shopping_parcels WHERE bid_id = ?", String.class,
                traveler.getId())).isEqualTo("TRAVELER");
    }

    @Test
    @DisplayName("la boutique d'un article s'écrit et se relit, nulle par défaut")
    void itemMerchantCodeRoundTrips() {
        BidEntity bid = bid();
        ShoppingParcelItemEntity zara = new ShoppingParcelItemEntity(bid.getId(), 0, "Robe midi", URL);
        zara.setMerchantCode("zara");
        items.saveAndFlush(zara);
        items.saveAndFlush(new ShoppingParcelItemEntity(bid.getId(), 1, "Pull", URL));

        assertThat(items.findByBidIdOrderByPositionAsc(bid.getId()))
                .extracting(ShoppingParcelItemEntity::getMerchantCode).containsExactly("zara", null);
    }
}

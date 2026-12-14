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
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Table {@code shopping_parcel_items} (V435) sur PostgreSQL embarqué, Flyway réel et {@code ddl-auto=validate} : l'entité
 * s'y relit, la base refuse un prix sans devise (ou l'inverse), un prix nul et une position hors de 0 à 19, et les
 * requêtes du dépôt suivent les offres vivantes et les marqueurs de purge.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Articles de la sélection : schéma V435 (Postgres)")
class ShoppingParcelItemsSchemaIT {

    private static final String INSERT = "INSERT INTO shopping_parcel_items (id, bid_id, position, name, price_amount, "
            + "price_currency, product_url, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, now(), now())";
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
        trip = fx.planeTrip(10);
    }

    private BidEntity bid() {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(trip.getId());
        bid.setSenderId(fx.sender().id());
        bid.setWeightKg(new BigDecimal("2.00"));
        bid.setStatus(BidStatus.PENDING);
        return bidRepository.saveAndFlush(bid);
    }

    private void insert(UUID bidId, int position, String price, String currency) {
        jdbc.update(INSERT, UUID.randomUUID(), bidId, position, "Robe midi satinée",
                price == null ? null : new BigDecimal(price), currency, URL);
    }

    @Test
    @DisplayName("l'entité s'écrit et se relit, dans l'ordre des positions")
    void itemRoundTripsThroughTheEntity() {
        BidEntity bid = bid();
        ShoppingParcelItemEntity pull = new ShoppingParcelItemEntity(bid.getId(), 1, "Pull col rond", URL);
        ShoppingParcelItemEntity robe = new ShoppingParcelItemEntity(bid.getId(), 0, "Robe midi satinée", URL);
        robe.setPriceAmount(new BigDecimal("39.95"));
        robe.setPriceCurrency("EUR");
        robe.setImageKey("bids/" + bid.getSenderId() + "/robe.jpg");
        items.saveAndFlush(pull);
        items.saveAndFlush(robe);

        assertThat(items.findByBidIdOrderByPositionAsc(bid.getId())).satisfiesExactly(
                first -> {
                    assertThat(first.getPosition()).isZero();
                    assertThat(first.getName()).isEqualTo("Robe midi satinée");
                    assertThat(first.getPriceAmount()).isEqualByComparingTo("39.95");
                    assertThat(first.getPriceCurrency()).isEqualTo("EUR");
                    assertThat(first.getImageKey()).isEqualTo("bids/" + bid.getSenderId() + "/robe.jpg");
                },
                second -> {
                    assertThat(second.getPosition()).isEqualTo(1);
                    assertThat(second.getPriceAmount()).isNull();
                    assertThat(second.getImageKey()).isNull();
                });
    }

    @Test
    @DisplayName("la base refuse un prix sans devise, une devise sans prix, un prix nul et une position hors de 0 à 19")
    void databaseRefusesPriceWithoutCurrencyAndPositionTwenty() {
        UUID bidId = bid().getId();

        assertThatThrownBy(() -> insert(bidId, 0, "39.95", null)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(bidId, 0, null, "EUR")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(bidId, 0, "0", "EUR")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(bidId, 20, "39.95", "EUR"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(bidId, -1, "39.95", "EUR"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(UUID.randomUUID(), 0, null, null))
                .as("offre inconnue : clé étrangère").isInstanceOf(DataIntegrityViolationException.class);

        insert(bidId, 19, "39.95", "EUR");
        insert(bidId, 0, null, null);
        assertThat(items.findByBidIdOrderByPositionAsc(bidId)).extracting(ShoppingParcelItemEntity::getPosition)
                .containsExactly(0, 19);
    }

    @Test
    @DisplayName("dépôt : une image n'est « vivante ailleurs » que sur une offre vivante, « non purgée » jusqu'au marqueur")
    void repositoryQueriesFollowLiveBidsAndPurgeMarkers() {
        BidEntity first = bid();
        BidEntity second = bid();
        String key = "bids/" + first.getSenderId() + "/robe.jpg";
        ShoppingParcelItemEntity robe = new ShoppingParcelItemEntity(first.getId(), 0, "Robe midi satinée", URL);
        robe.setImageKey(key);
        items.saveAndFlush(robe);

        assertThat(items.existsLiveImageOnOtherBid(key, second.getId())).isTrue();
        assertThat(items.existsLiveImageOnOtherBid(key, first.getId())).as("même offre").isFalse();
        assertThat(items.existsUnpurgedImageOnOtherBid(key, second.getId())).isTrue();
        assertThat(items.findBidIdsWithLiveImages()).contains(first.getId()).doesNotContain(second.getId());
        assertThat(items.findImageKeysUnderIncludingDeleted("bids/")).contains(key);

        // Offre abandonnée (paiement en attente nettoyé) : l'image peut resservir, son objet reste gardé.
        jdbc.update("UPDATE bids SET deleted_at = now() WHERE id = ?", first.getId());
        assertThat(items.existsLiveImageOnOtherBid(key, second.getId())).isFalse();
        assertThat(items.existsUnpurgedImageOnOtherBid(key, second.getId())).isTrue();

        jdbc.update("UPDATE shopping_parcel_items SET image_purged_at = ? WHERE id = ?", LocalDateTime.now(),
                robe.getId());
        assertThat(items.existsUnpurgedImageOnOtherBid(key, second.getId())).isFalse();
        assertThat(items.findImageKeysUnderIncludingDeleted("bids/")).doesNotContain(key);
        assertThat(items.findBidIdsWithLiveImages()).doesNotContain(first.getId());
    }
}

package com.yadony.api.externalparcels;

import com.yadony.api.common.CompanyTestData;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.company.port.ExternalParcelsAtStore.ExternalAtStore;
import com.yadony.api.company.port.ExternalParcelsAtStore.JournalLine;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.TransportMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lecture des colis hors Yadony d'un magasin sous H2 : côtés, statuts, société du trajet, recherche, noms courts,
 * anonymisation, jeton par empreinte, compteur du lot, journal ; drapeau éteint : vide.
 */
@SpringBootTest
@ActiveProfiles("test")
class ExternalParcelsAtStoreAdapterTest {

    private static final String HOURS = "{\"monday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}]}";

    @Autowired ExternalParcelsAtStoreAdapter adapter;
    @Autowired ExternalParcelRepository parcels;
    @Autowired ExternalParcelEventRepository events;
    @Autowired StoreRepository stores;
    @Autowired AnnouncementRepository announcements;
    @Autowired JdbcTemplate jdbc;

    private final UUID company = UUID.randomUUID();
    private final UUID rivalCompany = UUID.randomUUID();
    private StoreEntity paris;
    private StoreEntity abidjan;
    private StoreEntity lyon;
    private AnnouncementEntity trip;
    private AnnouncementEntity earlierTrip;
    private AnnouncementEntity rivalTrip;
    private String tokenOfArrived;

    @BeforeEach
    void setUp() {
        CompanyTestData.wipe(jdbc);
        paris = store(company, "Paris 18e");
        abidjan = store(company, "Abidjan Cocody");
        lyon = store(company, "Lyon La Guillotière");
        trip = trip(company, paris, abidjan, LocalDate.of(2026, 12, 20));
        earlierTrip = trip(company, paris, abidjan, LocalDate.of(2026, 12, 10));
        // Trajet d'une autre société qui désigne (à tort) les magasins de la première : jamais lu.
        rivalTrip = trip(rivalCompany, paris, abidjan, LocalDate.of(2026, 12, 1));
    }

    @AfterEach
    void clean() {
        CompanyTestData.wipe(jdbc);
    }

    // ── Listes ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("à recevoir : colis chez le voyageur côté arrivée, colis au magasin côté départ ; trié par départ puis numéro")
    void toReceive_bothSides_sortedByDepartureThenNumber() {
        parcel(trip, "DON-AAAA0003", ExternalParcelStatus.WITH_TRAVELER, "Awa Diallo", "Moussa Traoré");
        parcel(trip, "DON-AAAA0001", ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo", "Moussa Traoré");
        parcel(earlierTrip, "DON-AAAA0002", ExternalParcelStatus.WITH_TRAVELER, "Fanta Cissé", "Ali Bamba");
        parcel(trip, "DON-AAAA0004", ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");
        parcel(trip, "DON-AAAA0005", ExternalParcelStatus.DELIVERED, "Awa Diallo", "Moussa Traoré");

        List<ExternalAtStore> arrival = adapter.toReceive(abidjan.getId(), null);
        List<ExternalAtStore> departure = adapter.toReceive(paris.getId(), null);

        assertThat(arrival).extracting(ExternalAtStore::trackingNumber)
                .containsExactly("DON-AAAA0002", "DON-AAAA0003");
        assertThat(arrival).extracting(ExternalAtStore::side).containsOnly("ARRIVAL");
        assertThat(departure).extracting(ExternalAtStore::trackingNumber).containsExactly("DON-AAAA0001");
        assertThat(departure).extracting(ExternalAtStore::side).containsOnly("DEPARTURE");
    }

    @Test
    @DisplayName("à livrer : colis arrivés côté arrivée seulement")
    void toDeliver_arrivedAtArrivalStoreOnly() {
        parcel(trip, "DON-BBBB0001", ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");
        parcel(trip, "DON-BBBB0002", ExternalParcelStatus.WITH_TRAVELER, "Awa Diallo", "Moussa Traoré");
        parcel(trip, "DON-BBBB0003", ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo", "Moussa Traoré");

        assertThat(adapter.toDeliver(abidjan.getId(), null)).singleElement().satisfies(p -> {
            assertThat(p.trackingNumber()).isEqualTo("DON-BBBB0001");
            assertThat(p.status()).isEqualTo("ARRIVED");
            assertThat(p.side()).isEqualTo("ARRIVAL");
            assertThat(p.routeLabel()).isEqualTo("Paris → Abidjan");
            assertThat(p.departureDate()).isEqualTo(LocalDate.of(2026, 12, 20));
            assertThat(p.announcementId()).isEqualTo(trip.getId());
            assertThat(p.companyId()).isEqualTo(company);
            assertThat(p.contentCategory()).isEqualTo("CLOTHING");
            assertThat(p.weightKg()).isEqualByComparingTo("2.50");
        });
        assertThat(adapter.toDeliver(paris.getId(), null)).isEmpty();
    }

    @Test
    @DisplayName("deux magasins, deux sociétés : un autre magasin ou une autre société ne voit rien de ces colis")
    void otherStoreAndOtherCompany_seeNothing() {
        parcel(trip, "DON-CCCC0001", ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");
        parcel(rivalTrip, "DON-CCCC0002", ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");

        assertThat(adapter.toDeliver(lyon.getId(), null)).isEmpty();
        assertThat(adapter.toReceive(lyon.getId(), null)).isEmpty();
        // Le trajet rival désigne le magasin d'Abidjan, mais ce magasin n'est pas à sa société.
        assertThat(adapter.toDeliver(abidjan.getId(), null)).extracting(ExternalAtStore::trackingNumber)
                .containsExactly("DON-CCCC0001");
    }

    @Test
    @DisplayName("noms courts : prénom et initiale, destinataire rendu tel quel (à l'appelant de le masquer côté départ)")
    void shortNames() {
        parcel(trip, "DON-DDDD0001", ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");

        ExternalAtStore p = adapter.toDeliver(abidjan.getId(), null).get(0);

        assertThat(p.senderShortName()).isEqualTo("Awa D.");
        assertThat(p.recipientShortName()).isEqualTo("Moussa T.");
    }

    @Test
    @DisplayName("recherche q : numéro, prénom de l'expéditeur, prénom du destinataire côté arrivée seulement, sans casse ni accent")
    void search_numberSenderRecipient_caseAndAccentInsensitive() {
        parcel(trip, "DON-EEEE0001", ExternalParcelStatus.ARRIVED, "Awa Diallo", "Éloïse Traoré");
        parcel(trip, "DON-EEEE0002", ExternalParcelStatus.ARRIVED, "Fanta Cissé", "Moussa Bamba");
        parcel(trip, "DON-EEEE0003", ExternalParcelStatus.AT_DEPARTURE_STORE, "Fanta Cissé", "Éloïse Traoré");

        assertThat(numbers(adapter.toDeliver(abidjan.getId(), "eeee0002"))).containsExactly("DON-EEEE0002");
        assertThat(numbers(adapter.toDeliver(abidjan.getId(), "AWA"))).containsExactly("DON-EEEE0001");
        assertThat(numbers(adapter.toDeliver(abidjan.getId(), "eloise t"))).containsExactly("DON-EEEE0001");
        assertThat(numbers(adapter.toDeliver(abidjan.getId(), "  moussa "))).containsExactly("DON-EEEE0002");
        assertThat(numbers(adapter.toDeliver(abidjan.getId(), "zzz"))).isEmpty();
        // Côté départ, le destinataire n'est pas cherchable (on n'y voit pas son nom) ; l'expéditeur l'est.
        assertThat(numbers(adapter.toReceive(paris.getId(), "eloise"))).isEmpty();
        assertThat(numbers(adapter.toReceive(paris.getId(), "fanta"))).containsExactly("DON-EEEE0003");
    }

    @Test
    @DisplayName("numéro complet saisi comme un lecteur le tape (minuscules, espace) : filtré sur le numéro exact")
    void exactNumber_typedLikeAScanner() {
        parcel(trip, "DON-LLLL0001", ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");
        parcel(trip, "DON-LLLL0002", ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");
        parcel(trip, "DON-LLLL0003", ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo", "Moussa Traoré");

        assertThat(numbers(adapter.toDeliver(abidjan.getId(), "don llll0002\r\n"))).containsExactly("DON-LLLL0002");
        assertThat(numbers(adapter.toDeliver(abidjan.getId(), "DON-LLLL0009"))).isEmpty();
        assertThat(numbers(adapter.toReceive(paris.getId(), "don-llll0003"))).containsExactly("DON-LLLL0003");
        assertThat(numbers(adapter.toReceive(paris.getId(), "don-llll0002"))).isEmpty();
    }

    @Test
    @DisplayName("colis anonymisé : noms courts nuls, le colis reste lisible")
    void anonymizedParcel_hasNullShortNames() {
        ExternalParcelEntity p = parcel(trip, "DON-FFFF0001", ExternalParcelStatus.ARRIVED, "Awa Diallo",
                "Moussa Traoré");
        p.anonymize(LocalDateTime.of(2026, 12, 21, 10, 0));
        parcels.saveAndFlush(p);

        assertThat(adapter.toDeliver(abidjan.getId(), null)).singleElement().satisfies(r -> {
            assertThat(r.senderShortName()).isNull();
            assertThat(r.recipientShortName()).isNull();
            assertThat(r.trackingNumber()).isEqualTo("DON-FFFF0001");
        });
    }

    // ── Recherche d'un colis ────────────────────────────────────────────────

    @Test
    @DisplayName("par numéro : le colis et les magasins de son trajet, sans côté ; numéro inconnu ou vide : rien")
    void byTrackingNumber() {
        parcel(trip, "DON-GGGG0001", ExternalParcelStatus.WITH_TRAVELER, "Awa Diallo", "Moussa Traoré");

        assertThat(adapter.byTrackingNumber("DON-GGGG0001")).hasValueSatisfying(p -> {
            assertThat(p.side()).isNull();
            assertThat(p.departureStoreId()).isEqualTo(paris.getId());
            assertThat(p.arrivalStoreId()).isEqualTo(abidjan.getId());
            assertThat(p.companyId()).isEqualTo(company);
            assertThat(p.status()).isEqualTo("WITH_TRAVELER");
        });
        assertThat(adapter.byTrackingNumber("DON-NOPE0000")).isEmpty();
        assertThat(adapter.byTrackingNumber(" ")).isEmpty();
        assertThat(adapter.byTrackingNumber(null)).isEmpty();
    }

    @Test
    @DisplayName("par jeton : cherché par son empreinte ; jeton mal formé ou inconnu : rien")
    void byPublicToken_looksUpByHash() {
        parcel(trip, "DON-HHHH0001", ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");

        assertThat(adapter.byPublicToken(tokenOfArrived)).hasValueSatisfying(
                p -> assertThat(p.trackingNumber()).isEqualTo("DON-HHHH0001"));
        assertThat(adapter.byPublicToken(ExternalParcelTokens.newToken())).isEmpty();
        assertThat(adapter.byPublicToken("trop-court")).isEmpty();
        assertThat(adapter.byPublicToken(null)).isEmpty();
        // L'empreinte n'est pas un jeton : elle ne rouvre pas le colis.
        assertThat(adapter.byPublicToken(ExternalParcelTokens.hash(tokenOfArrived))).isEmpty();
    }

    // ── Lot « Remettre les N colis » ────────────────────────────────────────

    @Test
    @DisplayName("colis au magasin de départ par trajet : seulement AT_DEPARTURE_STORE, trajets sans colis absents")
    void countAtDepartureStore() {
        parcel(trip, "DON-IIII0001", ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo", "Moussa Traoré");
        parcel(trip, "DON-IIII0002", ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo", "Moussa Traoré");
        parcel(trip, "DON-IIII0003", ExternalParcelStatus.WITH_TRAVELER, "Awa Diallo", "Moussa Traoré");
        parcel(earlierTrip, "DON-IIII0004", ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo", "Moussa Traoré");

        Map<UUID, Integer> counts = adapter.countAtDepartureStore(
                List.of(trip.getId(), earlierTrip.getId(), rivalTrip.getId()));

        assertThat(counts).containsOnly(Map.entry(trip.getId(), 2), Map.entry(earlierTrip.getId(), 1));
        assertThat(adapter.countAtDepartureStore(List.of())).isEmpty();
        assertThat(adapter.countAtDepartureStore(null)).isEmpty();
    }

    // ── Journal ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("journal : étapes faites à ce magasin dans la fenêtre [de, à[, plus récentes d'abord, autre magasin exclu")
    void journal_windowStoreAndOrder() {
        ExternalParcelEntity p = parcel(trip, "DON-JJJJ0001", ExternalParcelStatus.ARRIVED, "Awa Diallo",
                "Moussa Traoré");
        UUID actor = UUID.randomUUID();
        event(p, ExternalParcelEventType.CREATED, actor, paris.getId(), LocalDateTime.of(2026, 12, 7, 9, 0));
        event(p, ExternalParcelEventType.HANDED_TO_TRAVELER, actor, paris.getId(), LocalDateTime.of(2026, 12, 7, 15, 0));
        event(p, ExternalParcelEventType.ARRIVED, actor, abidjan.getId(), LocalDateTime.of(2026, 12, 7, 18, 0));
        event(p, ExternalParcelEventType.DELIVERED, null, paris.getId(), LocalDateTime.of(2026, 12, 8, 0, 0));
        event(p, ExternalParcelEventType.CANCELLED, actor, null, LocalDateTime.of(2026, 12, 7, 12, 0));

        List<JournalLine> lines = adapter.journal(paris.getId(), Instant.parse("2026-12-07T00:00:00Z"),
                Instant.parse("2026-12-08T00:00:00Z"));

        assertThat(lines).extracting(JournalLine::step).containsExactly("HANDED_TO_TRAVELER", "CREATED");
        assertThat(lines.get(0).at()).isEqualTo(Instant.parse("2026-12-07T15:00:00Z"));
        assertThat(lines.get(0).trackingNumber()).isEqualTo("DON-JJJJ0001");
        assertThat(lines.get(0).parcelId()).isEqualTo(p.getId());
        assertThat(lines.get(0).actorId()).isEqualTo(actor);
        assertThat(adapter.journal(abidjan.getId(), Instant.parse("2026-12-07T00:00:00Z"),
                Instant.parse("2026-12-08T00:00:00Z"))).extracting(JournalLine::step).containsExactly("ARRIVED");
    }

    // ── Drapeau éteint ──────────────────────────────────────────────────────

    @Test
    @DisplayName("drapeau éteint : toutes les méthodes rendent vide, sans erreur")
    void flagOff_everythingIsEmpty() {
        ExternalParcelEntity p = parcel(trip, "DON-KKKK0001", ExternalParcelStatus.ARRIVED, "Awa Diallo",
                "Moussa Traoré");
        event(p, ExternalParcelEventType.ARRIVED, null, abidjan.getId(), LocalDateTime.of(2026, 12, 7, 9, 0));
        ExternalParcelsAtStoreAdapter off = new ExternalParcelsAtStoreAdapter(parcels, events,
                new ExternalParcelsProperties(false, 50, Duration.ofHours(24), Duration.ofDays(365),
                        "https://yadony.com", "https://yadony.com/app", "0 0/15 * * * *", Duration.ofDays(90),
                        Duration.ofDays(30), Duration.ofDays(30), Duration.ofDays(30)));

        assertThat(off.toReceive(abidjan.getId(), null)).isEmpty();
        assertThat(off.toDeliver(abidjan.getId(), null)).isEmpty();
        assertThat(off.byTrackingNumber("DON-KKKK0001")).isEmpty();
        assertThat(off.byPublicToken(tokenOfArrived)).isEmpty();
        assertThat(off.countAtDepartureStore(List.of(trip.getId()))).isEmpty();
        assertThat(off.journal(abidjan.getId(), Instant.parse("2026-12-07T00:00:00Z"),
                Instant.parse("2026-12-08T00:00:00Z"))).isEmpty();
        // Allumé, le même colis est bien là : le vide vient du drapeau.
        assertThat(adapter.toDeliver(abidjan.getId(), null)).hasSize(1);
    }

    // ── Outils ──────────────────────────────────────────────────────────────

    private static List<String> numbers(List<ExternalAtStore> rows) {
        return rows.stream().map(ExternalAtStore::trackingNumber).toList();
    }

    private StoreEntity store(UUID companyId, String name) {
        return stores.saveAndFlush(new StoreEntity(companyId, name, "Rue des Jardins", "Paris", "FR",
                new BigDecimal("48.891200"), new BigDecimal("2.345600"), null, "Europe/Paris", HOURS));
    }

    private AnnouncementEntity trip(UUID creator, StoreEntity departure, StoreEntity arrival, LocalDate date) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(creator);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(date);
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel(departure.getAddressLabel());
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel(arrival.getAddressLabel());
        a.setDeliveryLat(new BigDecimal("5.350000"));
        a.setDeliveryLng(new BigDecimal("-3.990000"));
        a.setAvailableKg(new BigDecimal("30.00"));
        a.setTotalKg(new BigDecimal("30.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setDepartureStoreId(departure.getId());
        a.setArrivalStoreId(arrival.getId());
        return announcements.saveAndFlush(a);
    }

    private ExternalParcelEntity parcel(AnnouncementEntity a, String number, ExternalParcelStatus status,
                                        String sender, String recipient) {
        String token = ExternalParcelTokens.newToken();
        ExternalParcelEntity p = new ExternalParcelEntity(a.getId(), a.getTravelerId(), a.getTravelerId(), number,
                token, ExternalParcelTokens.hash(token), null, new BigDecimal("2.50"), "CLOTHING");
        p.setSender(sender, "+33612345678", "k".repeat(64));
        p.setRecipient(recipient, "+2250707070707", "r".repeat(64));
        p.setStatus(status);
        if (status == ExternalParcelStatus.ARRIVED) {
            tokenOfArrived = token;
        }
        return parcels.saveAndFlush(p);
    }

    private void event(ExternalParcelEntity p, ExternalParcelEventType type, UUID actor, UUID storeId,
                       LocalDateTime at) {
        events.saveAndFlush(new ExternalParcelEventEntity(p.getId(), type, actor, storeId, at));
    }
}

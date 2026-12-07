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
import com.yadony.api.externalparcels.ExternalParcelEntity;
import com.yadony.api.externalparcels.ExternalParcelEventEntity;
import com.yadony.api.externalparcels.ExternalParcelEventRepository;
import com.yadony.api.externalparcels.ExternalParcelEventType;
import com.yadony.api.externalparcels.ExternalParcelRepository;
import com.yadony.api.externalparcels.ExternalParcelStatus;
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
import org.springframework.http.HttpHeaders;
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
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Guichet des magasins (lot 3a), de bout en bout sur PostgreSQL embarqué : colis du magasin des deux types
 * ({@code GET /company/stores/{id}/parcels}), recherche unique ({@code .../lookup}) et journal du jour
 * ({@code .../journal}). Colis hors Yadony allumés ({@code yadony.external-parcels.enabled}).
 */
@SpringBootTest(properties = "yadony.external-parcels.enabled=true")
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class StoreGuichetIntegrationTest {

    private static final String ALL_DAYS_8_TO_18 = "{\"monday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"tuesday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"wednesday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"thursday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"friday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"saturday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"sunday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}]}";
    private static final String BASE36 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final AtomicLong NUMBERS = new AtomicLong(Math.floorMod(System.nanoTime(), 1_000_000_000L));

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
    @Autowired TrackingEventRepository trackingEventRepository;
    @Autowired ExternalParcelRepository externalParcels;
    @Autowired ExternalParcelEventRepository externalEvents;
    @Autowired JdbcTemplate jdbc;
    // Import de dizaines de milliers de villes au démarrage, inutile ici.
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private final ObjectMapper mapper = new ObjectMapper();

    private UserEntity company;
    private StoreEntity paris;
    private StoreEntity abidjan;
    private StoreEntity lyon;
    private UserEntity aissata;
    private AnnouncementEntity trip;

    @BeforeEach
    void setUp() {
        CompanyTestData.wipe(jdbc);
        company = persistUser(Set.of(Role.SENDER, Role.TRAVELER), "Kone", "Transports");
        paris = store(company, "Paris 18e", "Paris", "FR", "Europe/Paris");
        abidjan = store(company, "Abidjan Cocody", "Abidjan", "CI", "Africa/Abidjan");
        lyon = store(company, "Lyon La Guillotière", "Lyon", "FR", "Europe/Paris");
        aissata = persistUser(Set.of(Role.SENDER), "Aïssata", "Koné");
        trip = trip(company, paris, abidjan, LocalDate.now().plusDays(5));
    }

    @AfterEach
    void wipe() {
        CompanyTestData.wipe(jdbc);
    }

    // ── Colis du magasin des deux types ─────────────────────────────────────

    @Test
    void parcels_mix_both_kinds_with_kind_and_the_right_identifier() throws Exception {
        UserEntity keeper = keeperOf(paris, "Awa", "Diallo");
        BidEntity accepted = persistBid(trip, aissata, BidStatus.ACCEPTED);
        ExternalParcelEntity atStore = externalParcel(trip, ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo",
                "Moussa Traoré");

        JsonNode rows = rows(parcels(keeper, paris, "TO_RECEIVE", null, null));

        assertThat(rows).hasSize(2);
        JsonNode app = rowOf(rows, accepted.getTrackingNumber());
        JsonNode ext = rowOf(rows, atStore.getTrackingNumber());
        assertThat(app.get("kind").asText()).isEqualTo("APP");
        assertThat(app.get("bidId").asText()).isEqualTo(accepted.getId().toString());
        assertThat(app.has("externalParcelId")).isFalse();
        assertThat(ext.get("kind").asText()).isEqualTo("EXTERNAL");
        assertThat(ext.get("externalParcelId").asText()).isEqualTo(atStore.getId().toString());
        assertThat(ext.has("bidId")).isFalse();
        assertThat(ext.get("side").asText()).isEqualTo("DEPARTURE");
        assertThat(ext.get("senderShortName").asText()).isEqualTo("Awa D.");
        assertThat(ext.has("recipientShortName")).isFalse();
        assertThat(ext.get("content").asText()).isEqualTo("CLOTHING");
        assertThat(ext.get("routeLabel").asText()).isEqualTo("Paris → Abidjan");
        assertThat(ext.get("announcementId").asText()).isEqualTo(trip.getId().toString());
    }

    @Test
    void without_include_external_the_list_is_the_one_of_before_even_with_the_flag_on() throws Exception {
        UserEntity keeper = keeperOf(paris, "Awa", "Diallo");
        UserEntity abidjanKeeper = keeperOf(abidjan, "Fanta", "Cissé");
        BidEntity handedOver = persistBid(trip, aissata, BidStatus.HANDED_OVER);
        BidEntity arrived = persistBid(trip, aissata, BidStatus.ARRIVED);
        externalParcel(trip, ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo", "Moussa Traoré");
        externalParcel(trip, ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");
        externalParcel(trip, ExternalParcelStatus.WITH_TRAVELER, "Awa Diallo", "Moussa Traoré");

        // Paramètre absent, faux, ou autre valeur de la même famille : jamais de ligne hors Yadony.
        for (Boolean flag : new Boolean[] {null, false}) {
            JsonNode departure = mapper.readTree(parcels(keeper, paris, "TO_RECEIVE", null, null, flag));
            JsonNode toDeliver = mapper.readTree(parcels(abidjanKeeper, abidjan, "TO_DELIVER", null, null, flag));
            JsonNode toReceive = mapper.readTree(parcels(abidjanKeeper, abidjan, "TO_RECEIVE", null, null, flag));

            assertThat(numbers(departure.get("content"))).containsExactly(handedOver.getTrackingNumber());
            // tripParcelCount : les colis Yadony seuls (1), jamais les 1 colis hors Yadony du magasin en plus.
            assertThat(departure.get("content").get(0).get("tripParcelCount").asInt()).isEqualTo(1);
            assertThat(departure.get("totalElements").asInt()).isEqualTo(1);
            assertThat(numbers(toDeliver.get("content"))).containsExactly(arrived.getTrackingNumber());
            assertThat(toReceive.get("content")).isNotNull();
            for (JsonNode page : new JsonNode[] {departure, toDeliver, toReceive}) {
                page.get("content").forEach(r -> {
                    assertThat(r.get("kind").asText()).isEqualTo("APP");
                    assertThat(r.has("externalParcelId")).isFalse();
                });
            }
        }
        // Demandés, les mêmes colis hors Yadony apparaissent.
        assertThat(rows(parcels(keeper, paris, "TO_RECEIVE", null, null, true))).hasSize(2);
        assertThat(rows(parcels(abidjanKeeper, abidjan, "TO_DELIVER", null, null, true))).hasSize(2);
    }

    @Test
    void trip_parcel_count_adds_external_parcels_at_the_departure_store() throws Exception {
        UserEntity keeper = keeperOf(paris, "Awa", "Diallo");
        persistBid(trip, aissata, BidStatus.HANDED_OVER);
        externalParcel(trip, ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo", "Moussa Traoré");
        externalParcel(trip, ExternalParcelStatus.AT_DEPARTURE_STORE, "Fanta Cissé", "Moussa Traoré");
        externalParcel(trip, ExternalParcelStatus.WITH_TRAVELER, "Fanta Cissé", "Moussa Traoré");

        JsonNode rows = rows(parcels(keeper, paris, "TO_RECEIVE", null, null));

        assertThat(rows).hasSize(3);
        rows.forEach(r -> assertThat(r.get("tripParcelCount").asInt()).isEqualTo(3));
    }

    @Test
    void arrival_tabs_list_external_parcels_with_recipient_and_notification_flag() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Fanta", "Cissé");
        ExternalParcelEntity onTheWay = externalParcel(trip, ExternalParcelStatus.WITH_TRAVELER, "Awa Diallo",
                "Moussa Traoré");
        ExternalParcelEntity arrived = externalParcel(trip, ExternalParcelStatus.ARRIVED, "Awa Diallo",
                "Éloïse Bamba");

        JsonNode toReceive = rows(parcels(keeper, abidjan, "TO_RECEIVE", null, null));
        JsonNode toDeliver = rows(parcels(keeper, abidjan, "TO_DELIVER", null, null));

        assertThat(toReceive).hasSize(1);
        assertThat(toReceive.get(0).get("trackingNumber").asText()).isEqualTo(onTheWay.getTrackingNumber());
        assertThat(toReceive.get(0).get("side").asText()).isEqualTo("ARRIVAL");
        assertThat(toReceive.get(0).get("canNotifyRecipient").asBoolean()).isFalse();
        assertThat(toDeliver).hasSize(1);
        assertThat(toDeliver.get(0).get("trackingNumber").asText()).isEqualTo(arrived.getTrackingNumber());
        assertThat(toDeliver.get(0).get("recipientShortName").asText()).isEqualTo("Éloïse B.");
        assertThat(toDeliver.get(0).get("canNotifyRecipient").asBoolean()).isTrue();
        assertThat(toDeliver.get(0).has("tripParcelCount")).isFalse();
    }

    @Test
    void pagination_runs_over_the_merged_list_in_departure_then_number_order() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Fanta", "Cissé");
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            expected.add(persistBid(trip, aissata, BidStatus.ARRIVED).getTrackingNumber());
            expected.add(externalParcel(trip, ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré")
                    .getTrackingNumber());
        }
        expected.sort(String::compareTo);

        JsonNode first = mapper.readTree(parcels(keeper, abidjan, "TO_DELIVER", null, "0,4"));
        JsonNode second = mapper.readTree(parcels(keeper, abidjan, "TO_DELIVER", null, "1,4"));

        assertThat(first.get("totalElements").asInt()).isEqualTo(6);
        assertThat(first.get("totalPages").asInt()).isEqualTo(2);
        assertThat(first.get("last").asBoolean()).isFalse();
        assertThat(second.get("last").asBoolean()).isTrue();
        List<String> all = new ArrayList<>(numbers(first.get("content")));
        all.addAll(numbers(second.get("content")));
        assertThat(all).hasSize(6).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(numbers(first.get("content"))).hasSize(4);
        assertThat(numbers(second.get("content"))).hasSize(2);
    }

    @Test
    void search_q_finds_both_kinds() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Fanta", "Cissé");
        BidEntity byAissata = persistBid(trip, aissata, BidStatus.ARRIVED);
        ExternalParcelEntity byAwa = externalParcel(trip, ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");

        assertThat(numbers(rows(parcels(keeper, abidjan, "TO_DELIVER", "aissata", null))))
                .containsExactly(byAissata.getTrackingNumber());
        assertThat(numbers(rows(parcels(keeper, abidjan, "TO_DELIVER", "AWA", null))))
                .containsExactly(byAwa.getTrackingNumber());
        assertThat(numbers(rows(parcels(keeper, abidjan, "TO_DELIVER", byAwa.getTrackingNumber().toLowerCase(), null))))
                .containsExactly(byAwa.getTrackingNumber());
    }

    @Test
    void other_store_keeper_is_refused_for_the_list_too() throws Exception {
        UserEntity keeper = keeperOf(lyon, "Awa", "Diallo");
        externalParcel(trip, ExternalParcelStatus.ARRIVED, "Awa Diallo", "Moussa Traoré");

        mockMvc.perform(get("/company/stores/" + abidjan.getId() + "/parcels").param("tab", "TO_DELIVER")
                        .with(senderOnly(keeper)))
                .andExpect(status().isForbidden());
    }

    // ── Recherche unique ────────────────────────────────────────────────────

    @Test
    void lookup_scanner_input_finds_a_yadony_parcel_at_the_departure_store() throws Exception {
        UserEntity keeper = keeperOf(paris, "Awa", "Diallo");
        BidEntity accepted = persistBid(trip, aissata, BidStatus.ACCEPTED);
        String scanned = accepted.getTrackingNumber().toLowerCase().replace("-", " ") + "\r\n";

        JsonNode r = lookup(keeper, paris, scanned);

        assertThat(r.get("match").asText()).isEqualTo("FOUND");
        assertThat(r.get("kind").asText()).isEqualTo("APP");
        assertThat(r.get("bidId").asText()).isEqualTo(accepted.getId().toString());
        assertThat(r.has("externalParcelId")).isFalse();
        assertThat(r.get("trackingNumber").asText()).isEqualTo(accepted.getTrackingNumber());
        assertThat(r.get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(r.get("side").asText()).isEqualTo("DEPARTURE");
        assertThat(r.get("routeLabel").asText()).isEqualTo("Paris → Abidjan");
        assertThat(r.get("senderShortName").asText()).isEqualTo("Aïssata K.");
        assertThat(r.has("recipientShortName")).isFalse();
        assertThat(numbersOf(r.get("actions"))).containsExactly("RECEIVE");
    }

    @Test
    void lookup_qr_url_of_another_environment_with_a_deposit_key_reads_the_id_from_the_path() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Fanta", "Cissé");
        BidEntity arrived = persistBid(trip, aissata, BidStatus.ARRIVED);

        JsonNode r = lookup(keeper, abidjan,
                "https://staging.yadony.com/api/v1/tracking/" + arrived.getId() + "/scan?k=" + UUID.randomUUID());

        assertThat(r.get("match").asText()).isEqualTo("FOUND");
        assertThat(r.get("side").asText()).isEqualTo("ARRIVAL");
        assertThat(r.get("recipientShortName").asText()).isEqualTo("Éloïse T.");
        assertThat(numbersOf(r.get("actions"))).containsExactly("DELIVER_WITH_CODE");
    }

    @Test
    void lookup_external_parcel_by_number_and_by_c_url() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Fanta", "Cissé");
        ExternalParcelEntity arrived = externalParcel(trip, ExternalParcelStatus.ARRIVED, "Awa Diallo",
                "Moussa Traoré");

        JsonNode byNumber = lookup(keeper, abidjan, arrived.getTrackingNumber().toLowerCase());
        JsonNode byUrl = lookup(keeper, abidjan, "https://yadony.com/c/" + tokens.get(arrived.getId()) + "\n");

        for (JsonNode r : new JsonNode[] {byNumber, byUrl}) {
            assertThat(r.get("match").asText()).isEqualTo("FOUND");
            assertThat(r.get("kind").asText()).isEqualTo("EXTERNAL");
            assertThat(r.get("externalParcelId").asText()).isEqualTo(arrived.getId().toString());
            assertThat(r.has("bidId")).isFalse();
            assertThat(r.get("side").asText()).isEqualTo("ARRIVAL");
            assertThat(r.get("senderShortName").asText()).isEqualTo("Awa D.");
            assertThat(r.get("recipientShortName").asText()).isEqualTo("Moussa T.");
            assertThat(numbersOf(r.get("actions"))).containsExactly("DELIVER");
        }
        // Un jeton inconnu ne trouve rien.
        assertThat(lookup(keeper, abidjan, "https://yadony.com/c/" + "A".repeat(43)).get("match").asText())
                .isEqualTo("NOT_FOUND");
    }

    @Test
    void lookup_other_store_of_the_same_company_names_the_right_store() throws Exception {
        UserEntity keeper = keeperOf(lyon, "Awa", "Diallo");
        BidEntity accepted = persistBid(trip, aissata, BidStatus.ACCEPTED);
        ExternalParcelEntity atStore = externalParcel(trip, ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo",
                "Moussa Traoré");

        for (String number : new String[] {accepted.getTrackingNumber(), atStore.getTrackingNumber()}) {
            JsonNode r = lookup(keeper, lyon, number);
            assertThat(r.get("match").asText()).isEqualTo("OTHER_STORE");
            assertThat(r.get("otherStoreName").asText()).isEqualTo("Paris 18e");
            assertThat(r.size()).isEqualTo(3);
        }
    }

    @Test
    void lookup_other_company_is_not_found_like_an_unknown_number() throws Exception {
        UserEntity keeper = keeperOf(paris, "Awa", "Diallo");
        UserEntity rival = persistUser(Set.of(Role.SENDER, Role.TRAVELER), "Rival", "Cargo");
        StoreEntity rivalParis = store(rival, "Rival Paris", "Paris", "FR", "Europe/Paris");
        StoreEntity rivalAbidjan = store(rival, "Rival Abidjan", "Abidjan", "CI", "Africa/Abidjan");
        AnnouncementEntity rivalTrip = trip(rival, rivalParis, rivalAbidjan, LocalDate.now().plusDays(3));
        BidEntity rivalBid = persistBid(rivalTrip, aissata, BidStatus.ACCEPTED);
        ExternalParcelEntity rivalExternal = externalParcel(rivalTrip, ExternalParcelStatus.AT_DEPARTURE_STORE,
                "Awa Diallo", "Moussa Traoré");

        for (String q : new String[] {rivalBid.getTrackingNumber(), rivalExternal.getTrackingNumber(),
                "https://yadony.com/c/" + tokens.get(rivalExternal.getId()),
                "https://yadony.com/api/v1/tracking/" + rivalBid.getId() + "/scan", "DON-ZZZZZZZZ", "n'importe quoi"}) {
            assertThat(lookupBody(keeper, paris, q)).as(q).isEqualTo("{\"match\":\"NOT_FOUND\"}");
        }
    }

    @Test
    void lookup_is_refused_to_a_keeper_of_another_store_and_to_strangers() throws Exception {
        UserEntity keeper = keeperOf(lyon, "Awa", "Diallo");
        UserEntity stranger = persistUser(Set.of(Role.SENDER), "Moussa", "Sow");

        mockMvc.perform(post("/company/stores/" + abidjan.getId() + "/lookup").contentType(APPLICATION_JSON)
                        .content("{\"q\":\"DON-AAAAAAAA\"}").with(senderOnly(keeper)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/company/stores/" + abidjan.getId() + "/lookup").contentType(APPLICATION_JSON)
                        .content("{\"q\":\"DON-AAAAAAAA\"}").with(senderOnly(stranger)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/company/stores/" + UUID.randomUUID() + "/lookup").contentType(APPLICATION_JSON)
                        .content("{\"q\":\"DON-AAAAAAAA\"}").with(senderOnly(stranger)))
                .andExpect(status().isNotFound());
    }

    @Test
    void lookup_is_a_post_with_a_body_the_url_is_never_the_carrier_of_the_token() throws Exception {
        UserEntity keeper = keeperOf(paris, "Awa", "Diallo");

        // L'ancien GET ?q= n'existe plus : le jeton d'une URL /c/ ne doit pas passer par l'URL de la requête.
        mockMvc.perform(get("/company/stores/" + paris.getId() + "/lookup").param("q", "DON-AAAAAAAA")
                        .with(senderOnly(keeper))).andExpect(status().isMethodNotAllowed());
        // Saisie absente ou vide : NOT_FOUND, pas d'erreur.
        mockMvc.perform(post("/company/stores/" + paris.getId() + "/lookup").contentType(APPLICATION_JSON)
                        .content("{}").with(senderOnly(keeper))).andExpect(status().isOk());
        // Saisie de plus de 2048 caractères : refusée par la validation du corps.
        int refused = mockMvc.perform(post("/company/stores/" + paris.getId() + "/lookup")
                        .contentType(APPLICATION_JSON).content("{\"q\":\"" + "x".repeat(2049) + "\"}")
                        .with(senderOnly(keeper))).andReturn().getResponse().getStatus();
        assertThat(refused).isIn(400, 422);
        // Exactement 2048 caractères : acceptée (NOT_FOUND).
        assertThat(lookupBody(keeper, paris, "x".repeat(2048))).isEqualTo("{\"match\":\"NOT_FOUND\"}");
    }

    @Test
    void lookup_company_owner_reads_any_of_its_stores() throws Exception {
        BidEntity accepted = persistBid(trip, aissata, BidStatus.ACCEPTED);

        assertThat(lookup(company, paris, accepted.getTrackingNumber()).get("match").asText()).isEqualTo("FOUND");
    }

    // ── Journal du jour ─────────────────────────────────────────────────────

    @Test
    void journal_mixes_both_kinds_sorted_with_labels_and_first_names() throws Exception {
        UserEntity keeper = keeperOf(paris, "Awa", "Diallo");
        BidEntity bid = persistBid(trip, aissata, BidStatus.HANDED_OVER);
        ExternalParcelEntity ext = externalParcel(trip, ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo",
                "Moussa Traoré");
        LocalDateTime base = LocalDateTime.of(2026, 12, 7, 9, 0);
        trackingEvent(bid, TrackingEventType.DEPART, keeper.getId(), paris, base);
        externalEvent(ext, ExternalParcelEventType.CREATED, keeper.getId(), paris, base.plusHours(2));
        trackingEvent(bid, TrackingEventType.TRANSIT, keeper.getId(), paris, base.plusHours(4));
        // Autre magasin, autre jour : jamais dans ce journal.
        trackingEvent(bid, TrackingEventType.STORE_ARRIVAL, keeper.getId(), abidjan, base.plusHours(1));
        externalEvent(ext, ExternalParcelEventType.HANDED_TO_TRAVELER, keeper.getId(), paris, base.plusDays(2));

        JsonNode entries = journal(keeper, paris, "2026-12-07");

        assertThat(entries).hasSize(3);
        assertThat(entries.get(0).get("step").asText()).isEqualTo("TRANSIT");
        assertThat(entries.get(0).get("kind").asText()).isEqualTo("APP");
        assertThat(entries.get(0).get("bidId").asText()).isEqualTo(bid.getId().toString());
        assertThat(entries.get(0).has("externalParcelId")).isFalse();
        assertThat(entries.get(0).get("stepLabel").asText()).isEqualTo("Remis au voyageur");
        assertThat(entries.get(0).get("actorFirstName").asText()).isEqualTo("Awa");
        assertThat(entries.get(0).get("trackingNumber").asText()).isEqualTo(bid.getTrackingNumber());
        assertThat(entries.get(1).get("step").asText()).isEqualTo("CREATED");
        assertThat(entries.get(1).get("kind").asText()).isEqualTo("EXTERNAL");
        assertThat(entries.get(1).get("externalParcelId").asText()).isEqualTo(ext.getId().toString());
        assertThat(entries.get(1).has("bidId")).isFalse();
        assertThat(entries.get(1).get("stepLabel").asText()).isEqualTo("Colis enregistré");
        assertThat(entries.get(2).get("step").asText()).isEqualTo("DEPART");
        assertThat(entries.get(2).get("stepLabel").asText()).isEqualTo("Reçu au magasin");
        assertThat(entries.toString()).doesNotContain("Diallo");
    }

    @Test
    void journal_day_is_the_store_day_not_utc_around_midnight() throws Exception {
        UserEntity keeper = keeperOf(paris, "Awa", "Diallo");
        BidEntity bid = persistBid(trip, aissata, BidStatus.HANDED_OVER);
        ExternalParcelEntity ext = externalParcel(trip, ExternalParcelStatus.AT_DEPARTURE_STORE, "Awa Diallo",
                "Moussa Traoré");
        // Paris est à UTC+1 en décembre : 23:30 UTC le 6 est 00:30 le 7 à Paris, 23:30 UTC le 7 est 00:30 le 8.
        trackingEvent(bid, TrackingEventType.DEPART, keeper.getId(), paris, LocalDateTime.of(2026, 12, 6, 23, 30));
        externalEvent(ext, ExternalParcelEventType.CREATED, keeper.getId(), paris, LocalDateTime.of(2026, 12, 6, 23, 45));
        trackingEvent(bid, TrackingEventType.TRANSIT, keeper.getId(), paris, LocalDateTime.of(2026, 12, 7, 23, 30));
        // 22:59 UTC le 6 est 23:59 le 6 à Paris : la veille.
        trackingEvent(bid, TrackingEventType.ARRIVEE, keeper.getId(), paris, LocalDateTime.of(2026, 12, 6, 22, 59));

        JsonNode seventh = journal(keeper, paris, "2026-12-07");
        JsonNode eighth = journal(keeper, paris, "2026-12-08");
        JsonNode sixth = journal(keeper, paris, "2026-12-06");

        assertThat(numbersOfSteps(seventh)).containsExactly("CREATED", "DEPART");
        assertThat(numbersOfSteps(eighth)).containsExactly("TRANSIT");
        assertThat(numbersOfSteps(sixth)).containsExactly("ARRIVEE");
    }

    @Test
    void journal_without_date_is_today_in_the_store_zone_and_empty_when_nothing_happened() throws Exception {
        UserEntity keeper = keeperOf(paris, "Awa", "Diallo");
        BidEntity bid = persistBid(trip, aissata, BidStatus.HANDED_OVER);
        trackingEvent(bid, TrackingEventType.DEPART, keeper.getId(), paris, LocalDateTime.now(ZoneOffset.UTC));
        trackingEvent(bid, TrackingEventType.TRANSIT, keeper.getId(), paris,
                LocalDateTime.now(ZoneOffset.UTC).minusDays(3));

        JsonNode today = journal(keeper, paris, null);

        assertThat(numbersOfSteps(today)).containsExactly("DEPART");
        assertThat(journal(company, lyon, null)).isEmpty();
    }

    @Test
    void journal_is_refused_to_a_keeper_of_another_store_and_a_bad_date_is_a_400() throws Exception {
        UserEntity keeper = keeperOf(lyon, "Awa", "Diallo");
        UserEntity parisKeeper = keeperOf(paris, "Fanta", "Cissé");

        mockMvc.perform(get("/company/stores/" + paris.getId() + "/journal").with(senderOnly(keeper)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/company/stores/" + paris.getId() + "/journal").param("date", "hier")
                        .with(senderOnly(parisKeeper))).andExpect(status().isBadRequest());
    }

    @Test
    void journal_english_labels_follow_the_request_language() throws Exception {
        UserEntity keeper = keeperOf(paris, "Awa", "Diallo");
        BidEntity bid = persistBid(trip, aissata, BidStatus.HANDED_OVER);
        trackingEvent(bid, TrackingEventType.DEPART, keeper.getId(), paris, LocalDateTime.of(2026, 12, 7, 9, 0));

        String body = mockMvc.perform(get("/company/stores/" + paris.getId() + "/journal").param("date", "2026-12-07")
                        .with(senderOnly(keeper)).header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(mapper.readTree(body).get(0).get("stepLabel").asText()).isEqualTo("Received at the store");
    }

    @Test
    void journal_index_of_external_events_exists_and_is_partial() {
        String definition = jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = "
                + "'idx_external_parcel_events_store_time'", String.class);

        assertThat(definition).contains("(store_id, occurred_at)").contains("WHERE (store_id IS NOT NULL)");
    }

    // ── Outils ──────────────────────────────────────────────────────────────

    /** {@code paging} : « page,size » ou nul. Colis hors Yadony demandés ({@code includeExternal=true}). */
    private String parcels(UserEntity caller, StoreEntity store, String tab, String q, String paging)
            throws Exception {
        return parcels(caller, store, tab, q, paging, true);
    }

    private String parcels(UserEntity caller, StoreEntity store, String tab, String q, String paging,
                           Boolean includeExternal) throws Exception {
        var request = get("/company/stores/" + store.getId() + "/parcels").param("tab", tab)
                .with(senderOnly(caller)).header(HttpHeaders.ACCEPT_LANGUAGE, "fr");
        if (includeExternal != null) {
            request = request.param("includeExternal", includeExternal.toString());
        }
        if (q != null) {
            request = request.param("q", q);
        }
        if (paging != null) {
            request = request.param("page", paging.split(",")[0]).param("size", paging.split(",")[1]);
        }
        return mockMvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode journal(UserEntity caller, StoreEntity store, String date) throws Exception {
        var request = get("/company/stores/" + store.getId() + "/journal").with(senderOnly(caller))
                .header(HttpHeaders.ACCEPT_LANGUAGE, "fr");
        if (date != null) {
            request = request.param("date", date);
        }
        return mapper.readTree(mockMvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static List<String> numbersOfSteps(JsonNode entries) {
        List<String> out = new ArrayList<>();
        entries.forEach(e -> out.add(e.get("step").asText()));
        return out;
    }

    private JsonNode lookup(UserEntity caller, StoreEntity store, String q) throws Exception {
        return mapper.readTree(lookupBody(caller, store, q));
    }

    private String lookupBody(UserEntity caller, StoreEntity store, String q) throws Exception {
        return mockMvc.perform(post("/company/stores/" + store.getId() + "/lookup").contentType(APPLICATION_JSON)
                        .content(mapper.writeValueAsString(java.util.Map.of("q", q)))
                        .with(senderOnly(caller)).header(HttpHeaders.ACCEPT_LANGUAGE, "fr"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static List<String> numbersOf(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    private JsonNode rows(String body) throws Exception {
        return mapper.readTree(body).get("content");
    }

    private static JsonNode rowOf(JsonNode rows, String number) {
        for (JsonNode r : rows) {
            if (number.equals(r.get("trackingNumber").asText())) {
                return r;
            }
        }
        throw new AssertionError("colis absent : " + number);
    }

    private static List<String> numbers(JsonNode rows) {
        List<String> out = new ArrayList<>();
        rows.forEach(r -> out.add(r.get("trackingNumber").asText()));
        return out;
    }

    private static RequestPostProcessor senderOnly(UserEntity user) {
        return authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"))));
    }

    private StoreEntity store(UserEntity owner, String name, String city, String country, String timezone) {
        return storeRepository.saveAndFlush(new StoreEntity(owner.getId(), name, "Rue des Jardins", city, country,
                new BigDecimal("48.891200"), new BigDecimal("2.345600"), "+33142000000", timezone, ALL_DAYS_8_TO_18));
    }

    private UserEntity keeperOf(StoreEntity store, String firstName, String lastName) {
        UserEntity keeper = persistUser(Set.of(Role.SENDER), firstName, lastName);
        CompanyMemberEntity link = new CompanyMemberEntity(store.getCompanyId(), keeper.getId(),
                OffsetDateTime.now(ZoneOffset.UTC), CompanyMemberRole.STOREKEEPER, store.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        memberRepository.saveAndFlush(link);
        return keeper;
    }

    private UserEntity persistUser(Set<Role> roles, String firstName, String lastName) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("store-guichet-it-" + UUID.randomUUID());
        user.setFirstName(firstName);
        user.setLastName(lastName);
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(roles);
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private AnnouncementEntity trip(UserEntity creator, StoreEntity departure, StoreEntity arrival, LocalDate date) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(creator.getId());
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
        return announcementRepository.saveAndFlush(a);
    }

    /** Numéro au format {@code DON-XXXXXXXX}, unique dans la base partagée. */
    private static String number() {
        long n = NUMBERS.incrementAndGet();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            sb.append(BASE36.charAt((int) (n % 36)));
            n /= 36;
        }
        return "DON-" + sb.reverse();
    }

    private BidEntity persistBid(AnnouncementEntity a, UserEntity sender, BidStatus status) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(sender.getId());
        bid.setRecipientName("Éloïse Traoré");
        bid.setRecipientPhone("+2250707070707");
        bid.setDescription("Tissus wax");
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setNegotiatedNetEur(new BigDecimal("42.00"));
        bid.setStatus(status);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber(number());
        return bidRepository.saveAndFlush(bid);
    }

    private final java.util.Map<UUID, String> tokens = new java.util.HashMap<>();

    private ExternalParcelEntity externalParcel(AnnouncementEntity a, ExternalParcelStatus status, String sender,
                                                String recipient) {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        String token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        ExternalParcelEntity p = new ExternalParcelEntity(a.getId(), a.getTravelerId(), a.getTravelerId(), number(),
                token, hashOf(token), null, new BigDecimal("2.50"), "CLOTHING");
        p.setSender(sender, "+33612345678", "k".repeat(64));
        p.setRecipient(recipient, "+2250707070707", "r".repeat(64));
        p.setStatus(status);
        ExternalParcelEntity saved = externalParcels.saveAndFlush(p);
        tokens.put(saved.getId(), token);
        return saved;
    }

    private static String hashOf(String token) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void externalEvent(ExternalParcelEntity p, ExternalParcelEventType type, UUID actor, StoreEntity at,
                               LocalDateTime when) {
        externalEvents.saveAndFlush(new ExternalParcelEventEntity(p.getId(), type, actor,
                at == null ? null : at.getId(), when));
    }

    private void trackingEvent(BidEntity bid, TrackingEventType type, UUID actor, StoreEntity at, LocalDateTime when) {
        TrackingEventEntity event = new TrackingEventEntity();
        event.setBidId(bid.getId());
        event.setEventType(type);
        event.setScannedAt(when);
        event.setActorId(actor);
        event.setStoreId(at == null ? null : at.getId());
        trackingEventRepository.saveAndFlush(event);
    }
}

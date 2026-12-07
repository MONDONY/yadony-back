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
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.reception.BidRecipientLinkEntity;
import com.yadony.api.matching.reception.BidRecipientLinkRepository;
import com.yadony.api.matching.reception.ReceptionLinkStatus;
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
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Colis du magasin ({@code GET /company/stores/{id}/parcels}) et détail d'un trajet confié au voyageur
 * ({@code GET /me/carrier-assignments/{id}}), de bout en bout sur PostgreSQL embarqué (migrations Flyway, vraie
 * recherche sans accent par {@code translate()}).
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class StoreParcelControllerIntegrationTest {

    private static final String ALL_DAYS_8_TO_18 = "{\"monday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"tuesday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"wednesday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"thursday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"friday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"saturday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"sunday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}]}";
    private static final String PHONE = "+2250707070707";
    private static final AtomicLong NUMBERS = new AtomicLong(Math.floorMod(System.nanoTime(), 500_000_000L));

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
    @Autowired JdbcTemplate jdbc;
    @Autowired BidRecipientLinkRepository receptionLinkRepository;
    // Import de dizaines de milliers de villes au démarrage, inutile ici.
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;

    private final ObjectMapper mapper = new ObjectMapper();

    private UserEntity company;
    private StoreEntity paris;
    private StoreEntity abidjan;
    private StoreEntity dakar;
    private UserEntity aissata;
    private UserEntity ibrahim;
    private AnnouncementEntity trip;
    private AnnouncementEntity earlierTrip;

    // Colis du trajet Paris → Abidjan, numéros croissants dans l'ordre de création.
    private BidEntity accepted;
    private BidEntity handedOver;
    private BidEntity inTransit;
    private BidEntity alreadyReceived;
    private BidEntity arrivedWithPhone;
    private BidEntity arrivedWithoutPhone;
    private BidEntity earlierAccepted;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM bid_recipient_links");
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        company = persistUser(Set.of(Role.SENDER, Role.TRAVELER), "Kone", "Transports");
        paris = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Paris 18e", "12 rue Marcadet",
                "Paris", "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"), "+33142000000",
                "Europe/Paris", ALL_DAYS_8_TO_18));
        abidjan = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Abidjan Cocody",
                "Rue des Jardins, Cocody", "Abidjan", "CI", new BigDecimal("5.359900"), new BigDecimal("-3.987100"),
                "+2250101010101", "Africa/Abidjan", ALL_DAYS_8_TO_18));
        dakar = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Dakar Plateau", "Avenue Pompidou",
                "Dakar", "SN", new BigDecimal("14.670000"), new BigDecimal("-17.430000"), null, "Africa/Dakar",
                ALL_DAYS_8_TO_18));
        aissata = persistUser(Set.of(Role.SENDER), "Aïssata", "Koné");
        ibrahim = persistUser(Set.of(Role.SENDER), "Ibrahim", "Sow");

        trip = trip(company, paris, abidjan, LocalDate.now().plusDays(5));
        accepted = persistBid(trip, aissata, "Éloïse Traoré", PHONE, BidStatus.ACCEPTED);
        handedOver = persistBid(trip, ibrahim, "Moussa Bamba", PHONE, BidStatus.HANDED_OVER);
        inTransit = persistBid(trip, aissata, "Éloïse Traoré", PHONE, BidStatus.IN_TRANSIT);
        alreadyReceived = persistBid(trip, aissata, "Éloïse Traoré", PHONE, BidStatus.IN_TRANSIT);
        storeArrivalEvent(alreadyReceived);
        arrivedWithPhone = persistBid(trip, aissata, "Éloïse Traoré", PHONE, BidStatus.ARRIVED);
        arrivedWithoutPhone = persistBid(trip, ibrahim, "Moussa Bamba", null, BidStatus.ARRIVED);
        persistBid(trip, aissata, "Éloïse Traoré", PHONE, BidStatus.COMPLETED);
        persistBid(trip, aissata, "Éloïse Traoré", PHONE, BidStatus.CANCELLED);
        persistBid(trip, aissata, "Éloïse Traoré", PHONE, BidStatus.REJECTED);

        // Trajet plus tôt, même magasins : passe en tête (tri par date de départ, puis numéro).
        earlierTrip = trip(company, paris, abidjan, LocalDate.now().plusDays(2));
        earlierAccepted = persistBid(earlierTrip, ibrahim, "Moussa Bamba", PHONE, BidStatus.ACCEPTED);

        // Trajet d'une autre société qui désigne (à tort) le magasin de Paris : jamais listé.
        UserEntity rival = persistUser(Set.of(Role.SENDER, Role.TRAVELER), "Rival", "Cargo");
        persistBid(trip(rival, paris, abidjan, LocalDate.now().plusDays(1)), aissata, "Éloïse Traoré", PHONE,
                BidStatus.ACCEPTED);
    }

    @AfterEach
    void wipe() {
        jdbc.update("DELETE FROM bid_recipient_links");
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    // ── Colis du magasin ────────────────────────────────────────────────────

    @Test
    void external_parcels_flag_off_rows_are_kind_app_with_only_a_bid_identifier() throws Exception {
        UserEntity parisKeeper = keeperOf(paris, "Awa", "Diallo");

        JsonNode rows = rows(parcels(parisKeeper, paris, "TO_RECEIVE", null));

        assertThat(rows.size()).isPositive();
        rows.forEach(r -> {
            assertThat(r.get("kind").asText()).isEqualTo("APP");
            assertThat(r.get("bidId").asText()).isNotBlank();
            assertThat(r.has("externalParcelId")).isFalse();
        });
    }

    @Test
    void to_receive_lists_departure_accepted_and_arrival_en_route() throws Exception {
        UserEntity parisKeeper = keeperOf(paris, "Awa", "Diallo");
        UserEntity abidjanKeeper = keeperOf(abidjan, "Fanta", "Cissé");

        JsonNode departureRows = rows(parcels(parisKeeper, paris, "TO_RECEIVE", null));
        // Le colis reçu au magasin de départ (HANDED_OVER, sans TRANSIT) reste « à remettre au voyageur ».
        assertThat(numbers(departureRows)).containsExactly(earlierAccepted.getTrackingNumber(),
                accepted.getTrackingNumber(), handedOver.getTrackingNumber());
        assertThat(departureRows.get(1).get("senderShortName").asText()).isEqualTo("Aïssata K.");
        assertThat(departureRows.get(1).path("recipientShortName").isMissingNode()).isTrue();
        assertThat(departureRows.get(1).get("canNotifyRecipient").asBoolean()).isFalse();
        assertThat(departureRows.get(1).get("routeLabel").asText()).isEqualTo("Paris → Abidjan");
        assertThat(departureRows.get(1).get("status").asText()).isEqualTo("ACCEPTED");

        JsonNode arrivalRows = rows(parcels(abidjanKeeper, abidjan, "TO_RECEIVE", null));
        assertThat(numbers(arrivalRows)).containsExactly(handedOver.getTrackingNumber(),
                inTransit.getTrackingNumber());
        assertThat(arrivalRows.get(1).get("recipientShortName").asText()).isEqualTo("Éloïse T.");
        assertThat(arrivalRows.get(1).get("canNotifyRecipient").asBoolean()).isFalse();
    }

    @Test
    void departure_store_lists_parcels_to_hand_to_the_traveler_with_side_trip_and_count() throws Exception {
        UserEntity parisKeeper = keeperOf(paris, "Awa", "Diallo");
        UserEntity abidjanKeeper = keeperOf(abidjan, "Fanta", "Cissé");
        BidEntity secondHandedOver = persistBid(trip, aissata, "Éloïse Traoré", PHONE, BidStatus.HANDED_OVER);
        // Remis au voyageur (TRANSIT enregistré) alors que le statut n'a pas suivi : plus au magasin de départ.
        BidEntity alreadyGiven = persistBid(trip, ibrahim, "Moussa Bamba", PHONE, BidStatus.HANDED_OVER);
        event(alreadyGiven, TrackingEventType.TRANSIT);

        JsonNode departureRows = rows(parcels(parisKeeper, paris, "TO_RECEIVE", null));
        assertThat(numbers(departureRows)).containsExactly(earlierAccepted.getTrackingNumber(),
                accepted.getTrackingNumber(), handedOver.getTrackingNumber(),
                secondHandedOver.getTrackingNumber());
        JsonNode toHand = departureRows.get(2);
        assertThat(toHand.get("side").asText()).isEqualTo("DEPARTURE");
        assertThat(toHand.get("status").asText()).isEqualTo("HANDED_OVER");
        assertThat(toHand.get("announcementId").asText()).isEqualTo(trip.getId().toString());
        assertThat(toHand.get("tripParcelCount").asInt()).isEqualTo(2);
        assertThat(toHand.path("recipientShortName").isMissingNode()).isTrue();
        assertThat(departureRows.get(1).get("side").asText()).isEqualTo("DEPARTURE");
        assertThat(departureRows.get(1).get("tripParcelCount").asInt()).isEqualTo(2);
        assertThat(departureRows.get(0).get("announcementId").asText()).isEqualTo(earlierTrip.getId().toString());
        assertThat(departureRows.get(0).get("tripParcelCount").asInt()).isZero();

        // Le magasin d'arrivée voit les mêmes colis remis de son côté, sans nombre de lot.
        JsonNode arrivalRows = rows(parcels(abidjanKeeper, abidjan, "TO_RECEIVE", null));
        assertThat(arrivalRows).allSatisfy(r -> {
            assertThat(r.get("side").asText()).isEqualTo("ARRIVAL");
            assertThat(r.path("tripParcelCount").isMissingNode()).isTrue();
        });
        // Côté départ, le destinataire d'un colis remis n'est ni montré ni cherchable.
        assertThat(rows(parcels(parisKeeper, paris, "TO_RECEIVE", "moussa"))).isEmpty();
    }

    @Test
    void to_deliver_lists_arrived_only() throws Exception {
        UserEntity abidjanKeeper = keeperOf(abidjan, "Fanta", "Cissé");
        UserEntity parisKeeper = keeperOf(paris, "Awa", "Diallo");

        String body = parcels(abidjanKeeper, abidjan, "TO_DELIVER", null);
        JsonNode page = mapper.readTree(body);
        assertThat(numbers(page.get("content"))).containsExactly(arrivedWithPhone.getTrackingNumber(),
                arrivedWithoutPhone.getTrackingNumber());
        assertThat(page.get("totalElements").asLong()).isEqualTo(2);
        assertThat(page.get("page").asInt()).isZero();

        // Le magasin de départ n'a rien à livrer.
        assertThat(rows(parcels(parisKeeper, paris, "TO_DELIVER", null))).isEmpty();
    }

    @Test
    void list_says_who_can_be_notified_without_any_number_or_link() throws Exception {
        UserEntity abidjanKeeper = keeperOf(abidjan, "Fanta", "Cissé");
        BidEntity declined = persistBid(trip, aissata, "Awa Touré", PHONE, BidStatus.ARRIVED);
        link(declined, ReceptionLinkStatus.DECLINED, false);
        BidEntity confirmed = persistBid(trip, aissata, "Mariam Sy", PHONE, BidStatus.ARRIVED);
        link(confirmed, ReceptionLinkStatus.CONFIRMED, true);

        String body = parcels(abidjanKeeper, abidjan, "TO_DELIVER", null);
        JsonNode rows = rows(body);
        assertThat(numbers(rows)).containsExactly(arrivedWithPhone.getTrackingNumber(),
                arrivedWithoutPhone.getTrackingNumber(), declined.getTrackingNumber(), confirmed.getTrackingNumber());
        assertThat(rows.get(0).get("canNotifyRecipient").asBoolean()).isTrue();
        assertThat(rows.get(1).get("canNotifyRecipient").asBoolean()).isFalse();
        assertThat(rows.get(2).get("canNotifyRecipient").asBoolean()).isFalse();
        assertThat(rows.get(2).path("recipientShortName").isMissingNode()).isTrue();
        assertThat(rows.get(3).get("canNotifyRecipient").asBoolean()).isFalse();
        assertThat(rows.get(3).get("recipientShortName").asText()).isEqualTo("Mariam S.");
        assertThat(body).doesNotContain("wa.me").doesNotContain("2250707070707").doesNotContain("Awa T");
    }

    @Test
    void notify_link_gives_the_whatsapp_url_and_is_audited_without_number() throws Exception {
        UserEntity abidjanKeeper = keeperOf(abidjan, "Fanta", "Cissé");

        String url = notifyLink(abidjanKeeper, abidjan, arrivedWithPhone, "fr")
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        url = mapper.readTree(url).get("url").asText();
        assertThat(url).startsWith("https://wa.me/2250707070707?text=");
        String text = URLDecoder.decode(url.substring(url.indexOf("?text=") + 6), StandardCharsets.UTF_8);
        assertThat(text).contains("Abidjan Cocody").contains(arrivedWithPhone.getTrackingNumber())
                .contains("8h-18h").contains("Apportez votre code");

        String en = mapper.readTree(notifyLink(abidjanKeeper, abidjan, arrivedWithPhone, "en")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("url").asText();
        assertThat(URLDecoder.decode(en.substring(en.indexOf("?text=") + 6), StandardCharsets.UTF_8))
                .contains("8 AM-6 PM").contains("Bring your code");

        List<String> payloads = jdbc.queryForList("SELECT CAST(payload AS TEXT) FROM audit_log"
                + " WHERE action = 'STORE_RECIPIENT_NOTIFY_LINK' AND entity_type = 'BID' AND entity_id = ?"
                + " AND actor_id = ?", String.class, arrivedWithPhone.getId(), abidjanKeeper.getId());
        assertThat(payloads).hasSize(2).allSatisfy(p -> assertThat(p).contains(abidjan.getId().toString())
                .doesNotContain("0707070707").doesNotContain("wa.me"));
    }

    @Test
    void notify_link_refused_declined_confirmed_other_store_departure_side_and_without_phone() throws Exception {
        UserEntity abidjanKeeper = keeperOf(abidjan, "Fanta", "Cissé");
        UserEntity dakarKeeper = keeperOf(dakar, "Ousmane", "Ba");
        UserEntity parisKeeper = keeperOf(paris, "Awa", "Diallo");
        BidEntity declined = persistBid(trip, aissata, "Awa Touré", PHONE, BidStatus.ARRIVED);
        link(declined, ReceptionLinkStatus.DECLINED, false);
        BidEntity confirmed = persistBid(trip, aissata, "Mariam Sy", PHONE, BidStatus.ARRIVED);
        link(confirmed, ReceptionLinkStatus.CONFIRMED, false);

        for (BidEntity b : List.of(declined, confirmed, arrivedWithoutPhone, inTransit)) {
            notifyLink(abidjanKeeper, abidjan, b, "fr").andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("recipient-not-notifiable"));
        }
        notifyLink(dakarKeeper, abidjan, arrivedWithPhone, "fr").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("wrong-store"));
        notifyLink(parisKeeper, paris, arrivedWithPhone, "fr").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("wrong-store"));
        // audit_log est immuable (trigger) : on compte les seules lignes des magasiniers de ce test.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = 'STORE_RECIPIENT_NOTIFY_LINK'"
                + " AND actor_id IN (?, ?, ?)", Long.class, abidjanKeeper.getId(), dakarKeeper.getId(),
                parisKeeper.getId())).isZero();
    }

    @Test
    void search_by_number_and_first_name_accent_insensitive() throws Exception {
        UserEntity abidjanKeeper = keeperOf(abidjan, "Fanta", "Cissé");
        UserEntity parisKeeper = keeperOf(paris, "Awa", "Diallo");

        // Prénom de l'expéditeur, sans accent ni casse.
        assertThat(numbers(rows(parcels(abidjanKeeper, abidjan, "TO_DELIVER", "AISSATA"))))
                .containsExactly(arrivedWithPhone.getTrackingNumber());
        // Prénom du destinataire, côté arrivée.
        assertThat(numbers(rows(parcels(abidjanKeeper, abidjan, "TO_DELIVER", "eloise"))))
                .containsExactly(arrivedWithPhone.getTrackingNumber());
        // Fin du numéro, en minuscules.
        String tail = arrivedWithoutPhone.getTrackingNumber().substring(1).toLowerCase();
        assertThat(numbers(rows(parcels(abidjanKeeper, abidjan, "TO_DELIVER", tail))))
                .containsExactly(arrivedWithoutPhone.getTrackingNumber());
        // Le nom de famille n'est pas cherchable (il ne s'affiche qu'en initiale).
        assertThat(rows(parcels(abidjanKeeper, abidjan, "TO_DELIVER", "traore"))).isEmpty();
        // Côté départ, le destinataire n'est ni montré ni cherchable.
        assertThat(rows(parcels(parisKeeper, paris, "TO_RECEIVE", "éloïse"))).isEmpty();
        assertThat(numbers(rows(parcels(parisKeeper, paris, "TO_RECEIVE", "aïssata"))))
                .containsExactly(accepted.getTrackingNumber());
    }

    @Test
    void declined_recipient_first_name_is_not_searchable_but_number_is() throws Exception {
        UserEntity abidjanKeeper = keeperOf(abidjan, "Fanta", "Cissé");
        BidEntity declined = persistBid(trip, aissata, "Zénabou Ouattara", PHONE, BidStatus.ARRIVED);
        link(declined, ReceptionLinkStatus.DECLINED, false);

        // Recherche par préfixe du prénom : aucun oracle, à aucune longueur.
        for (String prefix : List.of("z", "ze", "zen", "zenabou", "ZÉNABOU")) {
            assertThat(rows(parcels(abidjanKeeper, abidjan, "TO_DELIVER", prefix))).isEmpty();
        }
        // Un lien seulement soft-deleted (ancien destinataire) ne masque plus rien.
        BidEntity replaced = persistBid(trip, aissata, "Zoé Kanté", PHONE, BidStatus.ARRIVED);
        link(replaced, ReceptionLinkStatus.DECLINED, false);
        jdbc.update("UPDATE bid_recipient_links SET deleted_at = now() WHERE bid_id = ?", replaced.getId());
        assertThat(numbers(rows(parcels(abidjanKeeper, abidjan, "TO_DELIVER", "zoe"))))
                .containsExactly(replaced.getTrackingNumber());
        // Le même colis refusé remonte par son numéro, et le comptage suit la même règle.
        String byNumber = parcels(abidjanKeeper, abidjan, "TO_DELIVER", declined.getTrackingNumber());
        assertThat(numbers(rows(byNumber))).containsExactly(declined.getTrackingNumber());
        assertThat(mapper.readTree(byNumber).get("totalElements").asLong()).isEqualTo(1);
        assertThat(mapper.readTree(parcels(abidjanKeeper, abidjan, "TO_DELIVER", "zenabou"))
                .get("totalElements").asLong()).isZero();
    }

    @Test
    void other_store_storekeeper_403() throws Exception {
        UserEntity dakarKeeper = keeperOf(dakar, "Ousmane", "Ba");

        mockMvc.perform(get("/company/stores/" + abidjan.getId() + "/parcels").param("tab", "TO_DELIVER")
                        .with(senderOnly(dakarKeeper)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("wrong-store"));
    }

    @Test
    void company_reads_its_store_and_page_size_is_capped() throws Exception {
        String body = mockMvc.perform(get("/company/stores/" + abidjan.getId() + "/parcels")
                        .param("tab", "TO_DELIVER").param("size", "1000").with(both(company)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(mapper.readTree(body).get("size").asInt()).isEqualTo(100);

        mockMvc.perform(get("/company/stores/" + abidjan.getId() + "/parcels").param("tab", "NOPE")
                        .with(both(company)))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void response_has_no_amount_and_no_raw_phone_fields() throws Exception {
        UserEntity abidjanKeeper = keeperOf(abidjan, "Fanta", "Cissé");

        for (String tab : List.of("TO_RECEIVE", "TO_DELIVER")) {
            String body = parcels(abidjanKeeper, abidjan, tab, null);
            for (JsonNode row : rows(body)) {
                for (Iterator<String> it = row.fieldNames(); it.hasNext(); ) {
                    String field = it.next().toLowerCase();
                    assertThat(field).doesNotContain("phone").doesNotContain("amount").doesNotContain("price")
                            .doesNotContain("eur").doesNotContain("negotiated");
                }
            }
            assertThat(body).doesNotContain(PHONE).doesNotContain("2250707070707").doesNotContain("wa.me")
                    .doesNotContain("42.0").doesNotContain("Traoré")
                    .doesNotContain("Koné").doesNotContain("+2250101010101");
        }
    }

    // ── Détail d'un trajet confié au voyageur ───────────────────────────────

    @Test
    void carrier_trip_detail_lists_parcels_without_names_phones_amounts() throws Exception {
        UserEntity carrier = carrierOf(trip);

        String body = mockMvc.perform(get("/me/carrier-assignments/" + trip.getId()).with(travelerOnly(carrier)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trip.announcementId").value(trip.getId().toString()))
                .andExpect(jsonPath("$.parcelCount").value(6))
                .andExpect(jsonPath("$.totalWeightKg").value(18.0))
                .andExpect(jsonPath("$.departureStore.name").value("Paris 18e"))
                .andExpect(jsonPath("$.arrivalStore.name").value("Abidjan Cocody"))
                .andExpect(jsonPath("$.parcels[0].trackingNumber").value(accepted.getTrackingNumber()))
                .andExpect(jsonPath("$.parcels[0].deliveryArea").value("Cocody"))
                .andExpect(jsonPath("$.parcels[0].content").value("Tissus wax"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(body.toLowerCase()).doesNotContain("phone").doesNotContain("negotiated")
                .doesNotContain("amount").doesNotContain("42.0").doesNotContain("traor").doesNotContain("koné")
                .doesNotContain("aïssata").doesNotContain("ibrahim").doesNotContain("éloïse")
                .doesNotContain("+225").doesNotContain("+33");
    }

    @Test
    void carrier_trip_detail_of_other_trip_404() throws Exception {
        UserEntity carrier = carrierOf(trip);

        mockMvc.perform(get("/me/carrier-assignments/" + earlierTrip.getId()).with(travelerOnly(carrier)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/me/carrier-assignments/" + UUID.randomUUID()).with(travelerOnly(carrier)))
                .andExpect(status().isNotFound());
    }

    // ── Outils ──────────────────────────────────────────────────────────────

    private String parcels(UserEntity caller, StoreEntity store, String tab, String q) throws Exception {
        var request = get("/company/stores/" + store.getId() + "/parcels").param("tab", tab)
                .with(senderOnly(caller)).header(HttpHeaders.ACCEPT_LANGUAGE, "fr");
        if (q != null) {
            request = request.param("q", q);
        }
        return mockMvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private org.springframework.test.web.servlet.ResultActions notifyLink(UserEntity caller, StoreEntity store,
                                                                         BidEntity bid, String language)
            throws Exception {
        return mockMvc.perform(get("/company/stores/" + store.getId() + "/parcels/" + bid.getId() + "/notify-link")
                .with(senderOnly(caller)).header(HttpHeaders.ACCEPT_LANGUAGE, language));
    }

    /** Destinataire rattaché par son compte, qui a répondu {@code answer}. */
    private void link(BidEntity bid, ReceptionLinkStatus answer, boolean hidePhone) {
        UserEntity recipient = persistUser(Set.of(Role.SENDER), "Dest", "Inataire");
        recipient.setHidePhoneNumber(hidePhone);
        userRepository.saveAndFlush(recipient);
        BidRecipientLinkEntity link = new BidRecipientLinkEntity(bid.getId(), recipient.getId());
        link.respond(answer, OffsetDateTime.now(ZoneOffset.UTC));
        receptionLinkRepository.saveAndFlush(link);
    }

    private JsonNode rows(String body) throws Exception {
        return mapper.readTree(body).get("content");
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

    private static RequestPostProcessor travelerOnly(UserEntity user) {
        return authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private static RequestPostProcessor both(UserEntity user) {
        return authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private UserEntity keeperOf(StoreEntity store, String firstName, String lastName) {
        UserEntity keeper = persistUser(Set.of(Role.SENDER), firstName, lastName);
        CompanyMemberEntity link = new CompanyMemberEntity(store.getCompanyId(), keeper.getId(),
                OffsetDateTime.now(ZoneOffset.UTC), CompanyMemberRole.STOREKEEPER, store.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        memberRepository.saveAndFlush(link);
        return keeper;
    }

    private UserEntity carrierOf(AnnouncementEntity a) {
        UserEntity carrier = persistUser(Set.of(Role.SENDER, Role.TRAVELER), "Moussa", "Traore");
        CompanyMemberEntity link = new CompanyMemberEntity(company.getId(), carrier.getId(),
                OffsetDateTime.now(ZoneOffset.UTC));
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        memberRepository.saveAndFlush(link);
        jdbc.update("UPDATE announcements SET carrier_id = ? WHERE id = ?", carrier.getId(), a.getId());
        return carrier;
    }

    private UserEntity persistUser(Set<Role> roles, String firstName, String lastName) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("store-parcels-it-" + UUID.randomUUID());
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

    private BidEntity persistBid(AnnouncementEntity a, UserEntity sender, String recipient, String phone,
                                 BidStatus status) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(sender.getId());
        bid.setRecipientName(recipient);
        bid.setRecipientPhone(phone);
        bid.setDescription("Tissus wax");
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setNegotiatedNetEur(new BigDecimal("42.00"));
        bid.setStatus(status);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", NUMBERS.incrementAndGet()));
        return bidRepository.saveAndFlush(bid);
    }

    private void storeArrivalEvent(BidEntity bid) {
        event(bid, TrackingEventType.STORE_ARRIVAL);
    }

    private void event(BidEntity bid, TrackingEventType type) {
        TrackingEventEntity event = new TrackingEventEntity();
        event.setBidId(bid.getId());
        event.setEventType(type);
        event.setScannedAt(LocalDateTime.now().minusHours(1));
        trackingEventRepository.saveAndFlush(event);
    }
}

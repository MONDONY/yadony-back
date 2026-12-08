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
import com.yadony.api.matching.events.TripArrivedEvent;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Passage 3 (spec §6, points tranchés 3 et 7), de bout en bout (MockMvc, vrai Postgres, migrations Flyway) : le colis
 * reçu au magasin d'arrivée ({@code STORE_ARRIVAL}, un par colis), « Je suis arrivé » du voyageur, et la livraison
 * (passage 4) inchangée après.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@RecordApplicationEvents
class StoreArrivalIT {

    private static final String ALL_DAYS_8_TO_18 = "{\"monday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"tuesday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"wednesday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"thursday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"friday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"saturday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"sunday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}]}";
    private static final String ABIDJAN_INSTRUCTIONS =
            "Abidjan Cocody, Rue des Jardins, Cocody.";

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
    @Autowired ApplicationEvents events;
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
        company = persistUser(Set.of(Role.SENDER, Role.TRAVELER), "Kone", "Transports");
        paris = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Paris 18e", "12 rue Marcadet",
                "Paris", "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"), null, "Europe/Paris", "{}"));
        abidjan = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Abidjan Cocody",
                "Rue des Jardins, Cocody", "Abidjan", "CI", new BigDecimal("5.359900"), new BigDecimal("-3.987100"),
                null, "Africa/Abidjan", ALL_DAYS_8_TO_18));
    }

    // ── Passage 3 par le magasinier ──────────────────────────────────────────

    @Test
    void arrival_storekeeper_receives_parcel_arrived_with_store_instructions() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Awa", "Diallo");
        AnnouncementEntity trip = trip(paris, abidjan, false);
        BidEntity bid = persistBid(trip);
        depart(keeperOf(paris, "Moussa", "Traore"), bid);

        mockMvc.perform(post("/tracking/events").with(senderOnly(keeper)).header(HttpHeaders.ACCEPT_LANGUAGE, "fr")
                        .contentType(MediaType.APPLICATION_JSON).content(scanBody(bid.getId(), "STORE_ARRIVAL", null)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.step").value("STORE_ARRIVAL"))
                .andExpect(jsonPath("$.stepLabel").value("Arrivé au magasin · Abidjan Cocody"))
                .andExpect(jsonPath("$.actorName").value("Awa D."));

        BidEntity after = bidRepository.findById(bid.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(BidStatus.ARRIVED);
        assertThat(after.getArrivedAt()).isNotNull();
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getArrivalInstructions())
                .isEqualTo(ABIDJAN_INSTRUCTIONS);
        assertThat(jdbc.queryForObject("SELECT actor_id FROM tracking_events WHERE bid_id = ?"
                + " AND event_type = 'STORE_ARRIVAL'", UUID.class, bid.getId())).isEqualTo(keeper.getId());
        assertThat(jdbc.queryForObject("SELECT store_id FROM tracking_events WHERE bid_id = ?"
                + " AND event_type = 'STORE_ARRIVAL'", UUID.class, bid.getId())).isEqualTo(abidjan.getId());
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'SCAN_STORE_ARRIVAL' AND actor_id = ?",
                keeper.getId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'TRACKING_SCAN_BY_STOREKEEPER'"
                + " AND entity_id = ? AND payload->>'eventType' = 'STORE_ARRIVAL'", bid.getId())).isEqualTo(1);
    }

    @Test
    void instructions_already_written_are_kept() throws Exception {
        AnnouncementEntity trip = trip(paris, abidjan, false);
        trip.setArrivalInstructions("Demandez Awa au comptoir");
        trip = announcementRepository.saveAndFlush(trip);
        BidEntity bid = persistBid(trip);
        depart(company, bid);

        storeArrival(keeperOf(abidjan, "Awa", "Diallo"), bid).andExpect(status().isCreated());

        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getArrivalInstructions())
                .isEqualTo("Demandez Awa au comptoir");
    }

    @Test
    void second_store_arrival_is_200_with_first_actor() throws Exception {
        UserEntity first = keeperOf(abidjan, "Awa", "Diallo");
        UserEntity second = keeperOf(abidjan, "Ibrahim", "Kone");
        BidEntity bid = persistBid(trip(paris, abidjan, false));
        depart(company, bid);

        String firstId = com.jayway.jsonpath.JsonPath.read(storeArrival(first, bid)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.id");

        storeArrival(second, bid)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(firstId))
                .andExpect(jsonPath("$.step").value("STORE_ARRIVAL"))
                .andExpect(jsonPath("$.actorName").value("Awa D."))
                .andExpect(jsonPath("$.scannedAt").exists());

        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'STORE_ARRIVAL'",
                bid.getId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'SCAN_STORE_ARRIVAL' AND actor_id = ?",
                second.getId())).isZero();
        assertThat(events.stream(TripArrivedEvent.class).count()).isEqualTo(1);
    }

    @Test
    void departure_storekeeper_cannot_store_arrival_wrong_store() throws Exception {
        UserEntity departureKeeper = keeperOf(paris, "Moussa", "Traore");
        BidEntity bid = persistBid(trip(paris, abidjan, false));
        depart(departureKeeper, bid);

        storeArrival(departureKeeper, bid)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("wrong-store"));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'STORE_ARRIVAL'",
                bid.getId())).isZero();
    }

    @Test
    void store_arrival_without_arrival_store_is_422() throws Exception {
        BidEntity bid = persistBid(trip(paris, null, false));
        depart(company, bid);

        storeArrival(company, bid)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("no-arrival-store"));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'STORE_ARRIVAL'",
                bid.getId())).isZero();
    }

    @Test
    void store_arrival_on_parcel_not_departed_is_422() throws Exception {
        BidEntity bid = persistBid(trip(paris, abidjan, false));

        storeArrival(keeperOf(abidjan, "Awa", "Diallo"), bid)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("bid-not-departed"));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ACCEPTED);
    }

    @Test
    void store_arrival_on_parcel_already_marked_arrived_records_step_without_push() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Awa", "Diallo");
        AnnouncementEntity trip = trip(paris, abidjan, false);
        BidEntity bid = persistBid(trip);
        depart(company, bid);
        mockMvc.perform(post("/announcements/" + trip.getId() + "/mark-arrived").with(both(company)))
                .andExpect(status().isOk());
        BidEntity arrived = bidRepository.findById(bid.getId()).orElseThrow();
        assertThat(arrived.getStatus()).isEqualTo(BidStatus.ARRIVED);
        LocalDateTime arrivedAt = arrived.getArrivedAt();
        assertThat(arrivedAt).isNotNull();
        assertThat(events.stream(TripArrivedEvent.class).count()).isEqualTo(1);

        storeArrival(keeper, bid)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.step").value("STORE_ARRIVAL"))
                .andExpect(jsonPath("$.actorName").value("Awa D."));

        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'STORE_ARRIVAL'",
                bid.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT actor_id FROM tracking_events WHERE bid_id = ?"
                + " AND event_type = 'STORE_ARRIVAL'", UUID.class, bid.getId())).isEqualTo(keeper.getId());
        assertThat(jdbc.queryForObject("SELECT store_id FROM tracking_events WHERE bid_id = ?"
                + " AND event_type = 'STORE_ARRIVAL'", UUID.class, bid.getId())).isEqualTo(abidjan.getId());
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'SCAN_STORE_ARRIVAL' AND actor_id = ?",
                keeper.getId())).isEqualTo(1);
        BidEntity after = bidRepository.findById(bid.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(BidStatus.ARRIVED);
        assertThat(after.getArrivedAt()).isEqualTo(arrivedAt);
        // aucun second push d'arrivée ; le trajet est quand même prévenu
        assertThat(events.stream(TripArrivedEvent.class).count()).isEqualTo(1);
        assertThat(events.stream(com.yadony.api.tracking.events.StoreArrivalRecordedEvent.class)
                .filter(e -> e.bidId().equals(bid.getId()))).hasSize(1);
    }

    @Test
    void first_store_arrival_closes_trip_once() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Awa", "Diallo");
        AnnouncementEntity trip = trip(paris, abidjan, false);
        BidEntity first = persistBid(trip);
        BidEntity second = persistBid(trip);
        depart(company, first);
        depart(company, second);
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.ACTIVE);

        storeArrival(keeper, first).andExpect(status().isCreated());
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getStatus())
                .isEqualTo(AnnouncementStatus.IN_PROGRESS);
        storeArrival(keeper, second).andExpect(status().isCreated());

        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'ANNOUNCEMENT_IN_PROGRESS'"
                + " AND actor_id = ?", trip.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT payload->>'trigger' FROM audit_log"
                + " WHERE action = 'ANNOUNCEMENT_IN_PROGRESS' AND actor_id = ?", String.class, trip.getId()))
                .isEqualTo("STORE_ARRIVAL");
        // le second colis seul est touché
        assertThat(bidRepository.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ARRIVED);
    }

    @Test
    void trip_arrived_push_per_parcel() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Awa", "Diallo");
        AnnouncementEntity trip = trip(paris, abidjan, false);
        BidEntity first = persistBid(trip);
        BidEntity second = persistBid(trip);
        depart(company, first);
        depart(company, second);

        storeArrival(keeper, first).andExpect(status().isCreated());
        storeArrival(keeper, second).andExpect(status().isCreated());

        List<TripArrivedEvent> arrived = events.stream(TripArrivedEvent.class).toList();
        assertThat(arrived).hasSize(2);
        assertThat(arrived).allSatisfy(e -> {
            assertThat(e.getAnnouncementId()).isEqualTo(trip.getId());
            assertThat(e.getTargets()).hasSize(1);
            // Colis lu un par un : l'arrivée ne vaut que pour lui, pas pour les colis hors Yadony du trajet.
            assertThat(e.isWholeTrip()).isFalse();
        });
        assertThat(arrived.get(0).getTargets().get(0).bidId()).isEqualTo(first.getId());
        assertThat(arrived.get(0).getTargets().get(0).senderId()).isEqualTo(first.getSenderId());
        assertThat(arrived.get(0).getTargets().get(0).recipientName()).isEqualTo("Fatou Bamba");
        assertThat(arrived.get(1).getTargets().get(0).bidId()).isEqualTo(second.getId());
    }

    // ── Passage 4 après (ou sans) passage 3 ──────────────────────────────────

    @Test
    void delivery_after_store_arrival_works_and_payment_event_has_creator() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Awa", "Diallo");
        BidEntity bid = persistBid(trip(paris, abidjan, true));
        depart(company, bid);
        storeArrival(keeper, bid).andExpect(status().isCreated());
        String code = bidRepository.findById(bid.getId()).orElseThrow().getConfirmationCode();

        mockMvc.perform(post("/tracking/" + bid.getId() + "/confirm-delivery").with(senderOnly(keeper))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"confirmationCode\":\"" + code + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventType").value("ARRIVEE"));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.COMPLETED);
        List<DeliveryConfirmedEvent> delivered = events.stream(DeliveryConfirmedEvent.class).toList();
        assertThat(delivered).hasSize(1);
        assertThat(delivered.get(0).getTravelerId()).isEqualTo(company.getId());
    }

    @Test
    void delivery_without_store_arrival_still_works() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Awa", "Diallo");
        BidEntity bid = persistBid(trip(paris, abidjan, true));
        depart(company, bid);
        String code = bidRepository.findById(bid.getId()).orElseThrow().getConfirmationCode();

        mockMvc.perform(post("/tracking/" + bid.getId() + "/confirm-delivery").with(senderOnly(keeper))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"confirmationCode\":\"" + code + "\"}"))
                .andExpect(status().isOk());

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.COMPLETED);
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'STORE_ARRIVAL'",
                bid.getId())).isZero();
    }

    // ── « Je suis arrivé » du voyageur ───────────────────────────────────────

    @Test
    void carrier_arrived_button_with_store_creates_store_arrivals() throws Exception {
        UserEntity carrier = persistUser(Set.of(Role.SENDER, Role.TRAVELER), "Seydou", "Camara");
        AnnouncementEntity trip = trip(paris, abidjan, false);
        jdbc.update("UPDATE announcements SET carrier_id = ? WHERE id = ?", carrier.getId(), trip.getId());
        BidEntity first = persistBid(trip);
        BidEntity second = persistBid(trip);
        BidEntity notYet = persistBid(trip);
        depart(company, first);
        depart(company, second);

        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/arrived").with(both(carrier)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.arrived").value(2))
                .andExpect(jsonPath("$.alreadyDone").value(0))
                .andExpect(jsonPath("$.viaStore").value(true));

        assertThat(bidRepository.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ARRIVED);
        assertThat(bidRepository.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ARRIVED);
        assertThat(bidRepository.findById(notYet.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ACCEPTED);
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE event_type = 'STORE_ARRIVAL' AND actor_id = ?",
                carrier.getId())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'STORE_ARRIVAL_BATCH' AND entity_id = ?",
                trip.getId())).isEqualTo(1);
        // un seul TripArrivedEvent (un push par expéditeur) et une seule clôture du trajet pour le lot
        List<TripArrivedEvent> tripArrived = events.stream(TripArrivedEvent.class).toList();
        assertThat(tripArrived).hasSize(1);
        assertThat(tripArrived.get(0).isWholeTrip()).isTrue();
        assertThat(tripArrived.get(0).getTargets()).extracting(TripArrivedEvent.BidTarget::bidId)
                .containsExactlyInAnyOrder(first.getId(), second.getId());
        assertThat(events.stream(com.yadony.api.tracking.events.StoreArrivalRecordedEvent.class)).hasSize(1);

        // rejeu : rien de nouveau
        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/arrived").with(both(carrier)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.arrived").value(0))
                .andExpect(jsonPath("$.alreadyDone").value(2));
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE event_type = 'STORE_ARRIVAL' AND actor_id = ?",
                carrier.getId())).isEqualTo(2);
    }

    @Test
    void carrier_arrived_button_without_store_marks_arrived() throws Exception {
        UserEntity carrier = persistUser(Set.of(Role.SENDER, Role.TRAVELER), "Seydou", "Camara");
        AnnouncementEntity trip = trip(null, null, false);
        jdbc.update("UPDATE announcements SET carrier_id = ? WHERE id = ?", carrier.getId(), trip.getId());
        BidEntity bid = persistBid(trip);
        depart(company, bid);

        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/arrived").with(both(carrier))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"arrivalInstructions\":\"Marché de Cocody, stand 12\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.arrived").value(1))
                .andExpect(jsonPath("$.viaStore").value(false));

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.ARRIVED);
        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getArrivalInstructions())
                .isEqualTo("Marché de Cocody, stand 12");
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'STORE_ARRIVAL'",
                bid.getId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'TRIP_ARRIVED' AND actor_id = ?",
                carrier.getId())).isEqualTo(1);
    }

    @Test
    void arrived_button_without_store_and_without_instructions_keeps_existing_ones() throws Exception {
        UserEntity carrier = persistUser(Set.of(Role.SENDER, Role.TRAVELER), "Seydou", "Camara");
        AnnouncementEntity trip = trip(null, null, false);
        jdbc.update("UPDATE announcements SET carrier_id = ?, arrival_instructions = ? WHERE id = ?",
                carrier.getId(), "Gare routière, quai 4", trip.getId());
        BidEntity bid = persistBid(trip);
        depart(company, bid);

        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/arrived").with(both(carrier)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.arrived").value(1))
                .andExpect(jsonPath("$.viaStore").value(false));

        assertThat(announcementRepository.findById(trip.getId()).orElseThrow().getArrivalInstructions())
                .isEqualTo("Gare routière, quai 4");
    }

    @Test
    void storekeeper_cannot_use_the_arrived_button() throws Exception {
        AnnouncementEntity trip = trip(paris, abidjan, false);
        BidEntity bid = persistBid(trip);
        depart(company, bid);

        mockMvc.perform(post("/tracking/announcements/" + trip.getId() + "/arrived")
                        .with(senderOnly(keeperOf(abidjan, "Awa", "Diallo"))))
                .andExpect(status().isForbidden());

        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);
    }

    // ── Anciens clients et hors ligne ────────────────────────────────────────

    @Test
    void legacy_eventType_is_TRANSIT_step_is_STORE_ARRIVAL() throws Exception {
        BidEntity bid = persistBid(trip(paris, abidjan, false));
        depart(company, bid);

        storeArrival(keeperOf(abidjan, "Awa", "Diallo"), bid)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.eventType").value("TRANSIT"))
                .andExpect(jsonPath("$.step").value("STORE_ARRIVAL"));

        UserEntity sender = userRepository.findById(bid.getSenderId()).orElseThrow();
        mockMvc.perform(get("/tracking/" + bid.getId() + "/events").with(senderOnly(sender))
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[1].eventType").value("TRANSIT"))
                .andExpect(jsonPath("$[1].step").value("STORE_ARRIVAL"))
                .andExpect(jsonPath("$[1].stepLabel").value("Arrived at the store · Abidjan Cocody"));
        // historique du trajet : même repli
        mockMvc.perform(get("/tracking/announcements/" + bid.getAnnouncementId() + "/events").with(both(company)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].eventType").value("TRANSIT"));
        // recherche par numéro : étape historique, libellé du magasin
        mockMvc.perform(get("/tracking/search").param("number", bid.getTrackingNumber()).with(senderOnly(sender))
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "fr"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentStep").value("IN_TRANSIT"))
                .andExpect(jsonPath("$.stepLabel").value("Arrivé au magasin · Abidjan Cocody"));
    }

    @Test
    void offline_store_arrival_future_timestamp_422() throws Exception {
        UserEntity keeper = keeperOf(abidjan, "Awa", "Diallo");
        BidEntity bid = persistBid(trip(paris, abidjan, false));
        depart(company, bid);
        String future = LocalDateTime.now(ZoneOffset.UTC).plusMinutes(30).toString();

        mockMvc.perform(post("/tracking/events").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(scanBody(bid.getId(), "STORE_ARRIVAL", future)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-timestamp"));
        assertThat(bidRepository.findById(bid.getId()).orElseThrow().getStatus()).isEqualTo(BidStatus.HANDED_OVER);

        String past = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(30).toString();
        mockMvc.perform(post("/tracking/events").with(senderOnly(keeper)).contentType(MediaType.APPLICATION_JSON)
                        .content(scanBody(bid.getId(), "STORE_ARRIVAL", past)))
                .andExpect(status().isCreated());
        assertThat(count("SELECT COUNT(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'STORE_ARRIVAL'"
                + " AND offline_timestamp IS NOT NULL", bid.getId())).isEqualTo(1);
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private void depart(UserEntity actor, BidEntity bid) throws Exception {
        mockMvc.perform(post("/tracking/events").with(both(actor)).contentType(MediaType.APPLICATION_JSON)
                        .content(scanBody(bid.getId(), "DEPART", null)))
                .andExpect(status().isCreated());
    }

    private org.springframework.test.web.servlet.ResultActions storeArrival(UserEntity actor, BidEntity bid)
            throws Exception {
        return mockMvc.perform(post("/tracking/events").with(both(actor)).header(HttpHeaders.ACCEPT_LANGUAGE, "fr")
                .contentType(MediaType.APPLICATION_JSON).content(scanBody(bid.getId(), "STORE_ARRIVAL", null)));
    }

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

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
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
        user.setFirebaseUid("store-arrival-it-" + UUID.randomUUID());
        user.setFirstName(firstName);
        user.setLastName(lastName);
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(roles);
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    /** {@code departed} : départ il y a deux jours (la livraison n'est permise qu'après le départ du trajet). */
    private AnnouncementEntity trip(StoreEntity departure, StoreEntity arrival, boolean departed) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(company.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(departed ? LocalDate.now().minusDays(2) : LocalDate.now().plusDays(1));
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

    private BidEntity persistBid(AnnouncementEntity a) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(persistUser(Set.of(Role.SENDER), "Mariam", "Kone").getId());
        bid.setRecipientName("Fatou Bamba");
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setStatus(BidStatus.ACCEPTED);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        return bidRepository.saveAndFlush(bid);
    }
}

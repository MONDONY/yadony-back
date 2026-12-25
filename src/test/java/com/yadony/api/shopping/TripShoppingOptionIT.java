package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.addressbook.pickup.PickupAddressEntity;
import com.yadony.api.addressbook.pickup.PickupAddressRepository;
import com.yadony.api.auth.events.UserFinalizedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementService;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidCheckoutService;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.matching.BidService;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.TripSeriesService;
import com.yadony.api.matching.dto.AddressDto;
import com.yadony.api.matching.dto.AnnouncementRequest;
import com.yadony.api.matching.dto.TripSeriesRequest;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.payments.StripeGateway;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.checkout;
import static com.yadony.api.shopping.ShoppingBidFixtures.firmOffer;
import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.endsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * « Je reçois des achats en ligne » sur un trajet (Shopping en 3 étapes, lot 3), sur PostgreSQL embarqué avec toutes les
 * migrations Flyway et {@code ddl-auto=validate}.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Option « Je reçois des achats en ligne » d'un trajet (Postgres)")
class TripShoppingOptionIT {

    private static EmbeddedPostgres postgres;

    private static final BigDecimal VALUE = new BigDecimal("40");

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired AnnouncementRepository announcements;
    @Autowired AnnouncementService announcementService;
    @Autowired TripSeriesService tripSeriesService;
    @Autowired PickupAddressRepository pickupAddresses;
    @Autowired org.springframework.context.ApplicationEventPublisher publisher;
    @Autowired PlatformTransactionManager transactions;
    @Autowired BidService bidService;
    @Autowired BidCheckoutService bidCheckoutService;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;

    private ShoppingBidFixtures fx;
    private AnnouncementEntity trip;
    private UUID addressId;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) postgres.close();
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

    @BeforeEach
    void setUp() {
        fx = new ShoppingBidFixtures(jdbc, announcements);
        trip = fx.planeTrip(10);
        addressId = address(fx.travelerId, "12 rue des Lilas");
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private UUID address(UUID userId, String street) {
        PickupAddressEntity a = new PickupAddressEntity();
        a.setUserId(userId);
        a.setLabel("Chez moi");
        a.setStreet(street);
        a.setPostalCode("75019");
        a.setCity("Paris");
        a.setCountry("FR");
        return pickupAddresses.saveAndFlush(a).getId();
    }

    private Map<String, Object> on() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", true);
        body.put("maxKg", 5);
        body.put("pickupAddressId", addressId.toString());
        body.put("recipientName", "Awa Diallo");
        return body;
    }

    private ResultActions save(String uid, UUID tripId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(put("/announcements/{id}/shopping-option", tripId).with(as(uid))
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private JsonNode saved(UUID tripId, Map<String, Object> body) throws Exception {
        return objectMapper.readTree(save(fx.travelerUid(), tripId, body).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private JsonNode read(UUID tripId) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/announcements/{id}/shopping-option", tripId)
                .with(as(fx.travelerUid()))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private void refused(ResultActions actions, HttpStatus status, String code) throws Exception {
        actions.andExpect(status().is(status.value())).andExpect(jsonPath("$.type", endsWith(code)));
    }

    private Map<String, Object> row(UUID tripId) {
        return jdbc.queryForMap("SELECT * FROM announcements WHERE id = ?", tripId);
    }

    private static AnnouncementRequest edit(AnnouncementEntity a, TransportMode mode) {
        return new AnnouncementRequest(a.getDepartureCity(), a.getArrivalCity(), a.getDepartureDate(),
                LocalTime.of(10, 0), LocalTime.of(18, 0), new AddressDto("Aéroport CDG", 49.009, 2.547),
                new AddressDto("Aéroport AIBD", 14.739, -17.49), new BigDecimal("18"), new BigDecimal("8"), mode, null,
                null, null, null, null, null, "FR", "SN", a.getDepartureDate().minusDays(1).atTime(18, 0), false, true,
                null, a.getArrivalDate());
    }

    // ── Réglage ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("jamais réglée : éteinte, possible, sans dernier réglage")
    void offByDefault() throws Exception {
        JsonNode option = read(trip.getId());
        assertThat(option.get("enabled").asBoolean()).isFalse();
        assertThat(option.get("available").asBoolean()).isTrue();
        assertThat(option.path("address").isNull() || option.path("address").isMissingNode()).isTrue();
        mockMvc.perform(get("/announcements/shopping-option/last").with(as(fx.travelerUid())))
                .andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("allumée : relue avec l'adresse, reprise comme dernier réglage ; éteinte : le réglage reste")
    void savedThenReadThenSwitchedOff() throws Exception {
        JsonNode option = saved(trip.getId(), on());
        assertThat(option.get("enabled").asBoolean()).isTrue();
        assertThat(option.get("maxKg").decimalValue()).isEqualByComparingTo("5");
        assertThat(option.get("recipientName").asText()).isEqualTo("Awa Diallo");
        assertThat(option.get("address").get("street").asText()).isEqualTo("12 rue des Lilas");
        assertThat(read(trip.getId()).get("pickupAddressId").asText()).isEqualTo(addressId.toString());

        mockMvc.perform(get("/announcements/shopping-option/last").with(as(fx.travelerUid())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.address.city").value("Paris"));

        JsonNode off = saved(trip.getId(), Map.of("enabled", false));
        assertThat(off.get("enabled").asBoolean()).isFalse();
        assertThat(off.get("recipientName").asText()).isEqualTo("Awa Diallo");
        assertThat(off.get("pickupAddressId").asText()).isEqualTo(addressId.toString());
    }

    @Test
    @DisplayName("numéro à appeler : relu, repris au trajet suivant, gardé éteinte ; vidé par un nouveau réglage")
    void deliveryPhoneFollowsTheOption() throws Exception {
        Map<String, Object> body = on();
        body.put("phone", "0033 6 12 34 56 78");
        assertThat(saved(trip.getId(), body).path("phone").asText()).isEqualTo("+33612345678");
        assertThat(read(trip.getId()).path("phone").asText()).isEqualTo("+33612345678");
        mockMvc.perform(get("/announcements/shopping-option/last").with(as(fx.travelerUid())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.phone").value("+33612345678"));

        AnnouncementEntity next = fx.planeTrip(20);
        assertThat(saved(next.getId(), Map.of("enabled", false)).path("phone").asText()).isEqualTo("+33612345678");
        assertThat(jdbc.queryForObject("""
                SELECT payload::text FROM audit_log WHERE entity_id = ? AND action = 'SHOPPING_OPTION_CHANGED'
                """, String.class, trip.getId())).doesNotContain("612345678");

        body.put("phone", "06 12 34 56 78");
        refused(save(fx.travelerUid(), trip.getId(), body), HttpStatus.UNPROCESSABLE_ENTITY, "shopping-invalid-phone");
        assertThat(row(trip.getId())).containsEntry("shopping_phone", "+33612345678");
        assertThat(saved(trip.getId(), on()).hasNonNull("phone")).isFalse();
        assertThat(row(trip.getId())).containsEntry("shopping_phone", null);
    }

    @Test
    @DisplayName("éteinte à la publication : le trajet garde l'adresse et le nom, et le trajet suivant repart éteint")
    void switchedOffOnANewTripIsTheLastChoice() throws Exception {
        saved(trip.getId(), on());
        AnnouncementEntity next = fx.planeTrip(20);

        JsonNode off = saved(next.getId(), Map.of("enabled", false));
        assertThat(off.get("enabled").asBoolean()).isFalse();
        assertThat(off.get("recipientName").asText()).isEqualTo("Awa Diallo");

        mockMvc.perform(get("/announcements/shopping-option/last").with(as(fx.travelerUid())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.address.city").value("Paris"));
        assertThat(row(trip.getId())).containsEntry("shopping_enabled", true);
    }

    @Test
    @DisplayName("l'audit ne porte ni nom ni adresse")
    void auditWithoutPersonalData() throws Exception {
        saved(trip.getId(), on());
        String payload = jdbc.queryForObject("""
                SELECT payload::text FROM audit_log WHERE entity_id = ? AND action = 'SHOPPING_OPTION_CHANGED'
                """, String.class, trip.getId());
        assertThat(payload).contains("maxKg").doesNotContain("Awa", "Lilas", addressId.toString());
    }

    @Test
    @DisplayName("refus : trajet d'un autre, bus, trajet parti, adresse absente ou d'un autre, nom vide, poids nul")
    void refusals() throws Exception {
        ShoppingBidFixtures.Sender other = fx.sender();
        refused(save(other.uid(), trip.getId(), on()), HttpStatus.FORBIDDEN, "forbidden");
        mockMvc.perform(get("/announcements/{id}/shopping-option", trip.getId()).with(as(other.uid())))
                .andExpect(status().isForbidden());
        refused(save(fx.travelerUid(), UUID.randomUUID(), on()), HttpStatus.NOT_FOUND, "announcement-not-found");
        refused(save(fx.travelerUid(), fx.trip(TransportMode.BUS, 10).getId(), on()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-air-only");

        AnnouncementEntity gone = fx.planeTrip(10);
        jdbc.update("UPDATE announcements SET status = 'COMPLETED' WHERE id = ?", gone.getId());
        refused(save(fx.travelerUid(), gone.getId(), on()), HttpStatus.CONFLICT, "shopping-option-locked");
        assertThat(read(gone.getId()).get("available").asBoolean()).isFalse();

        Map<String, Object> noAddress = on();
        noAddress.remove("pickupAddressId");
        refused(save(fx.travelerUid(), trip.getId(), noAddress), HttpStatus.UNPROCESSABLE_ENTITY,
                "shopping-reception-address-required");
        Map<String, Object> notMine = on();
        notMine.put("pickupAddressId", address(other.id(), "1 rue d'un autre").toString());
        refused(save(fx.travelerUid(), trip.getId(), notMine), HttpStatus.NOT_FOUND,
                "shopping-pickup-address-not-found");
        Map<String, Object> noName = on();
        noName.put("recipientName", " \u200B ");
        refused(save(fx.travelerUid(), trip.getId(), noName), HttpStatus.UNPROCESSABLE_ENTITY, "validation");
        Map<String, Object> noWeight = on();
        noWeight.put("maxKg", 0);
        save(fx.travelerUid(), trip.getId(), noWeight).andExpect(status().is4xxClientError());

        assertThat(row(trip.getId()).get("shopping_option_at")).isNull();
    }

    @Test
    @DisplayName("adresse supprimée du carnet : l'option reste active, sans adresse à montrer")
    void deletedAddressKeepsTheOption() throws Exception {
        saved(trip.getId(), on());
        pickupAddresses.deleteById(addressId);

        JsonNode option = read(trip.getId());
        assertThat(option.get("enabled").asBoolean()).isTrue();
        assertThat(option.path("pickupAddressId").isNull() || option.path("pickupAddressId").isMissingNode()).isTrue();
        assertThat(option.path("address").isNull() || option.path("address").isMissingNode()).isTrue();
        assertThat(option.get("recipientName").asText()).isEqualTo("Awa Diallo");
    }

    // ── Vie du trajet ────────────────────────────────────────────────────────

    @Test
    @DisplayName("ancienne app qui modifie le trajet : option conservée ; trajet passé en bus : éteinte")
    void surviveAnEditUnlessTheTripCannotReceive() throws Exception {
        saved(trip.getId(), on());
        AnnouncementEntity fresh = announcements.findById(trip.getId()).orElseThrow();
        announcementService.updateAnnouncement(trip.getId(), fx.travelerUid(), edit(fresh, TransportMode.PLANE));
        assertThat(row(trip.getId())).containsEntry("shopping_enabled", true)
                .containsEntry("shopping_recipient_name", "Awa Diallo");

        announcementService.updateAnnouncement(trip.getId(), fx.travelerUid(), edit(fresh, TransportMode.BUS));
        assertThat(row(trip.getId())).containsEntry("shopping_enabled", false);
        assertThat(read(trip.getId()).get("available").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("dates d'une série créées ensuite : même réglage")
    void seriesCopiesKeepTheOption() throws Exception {
        saved(trip.getId(), on());
        jdbc.update("UPDATE announcements SET departure_time = '10:00', handover_deadline = ? WHERE id = ?",
                trip.getDepartureDate().minusDays(1).atTime(18, 0), trip.getId());
        LocalDate next = trip.getDepartureDate().plusDays(14);

        var series = tripSeriesService.createSeries(fx.travelerUid(), trip.getId(),
                new TripSeriesRequest(List.of(next), false));

        assertThat(series.failed()).isEmpty();
        assertThat(row(series.created().get(0).id())).containsEntry("shopping_enabled", true)
                .containsEntry("shopping_recipient_name", "Awa Diallo")
                .containsEntry("shopping_pickup_address_id", addressId);
    }

    @Test
    @DisplayName("compte supprimé : nom et adresse effacés de tous ses trajets, supprimés compris")
    void accountFinalizedClearsPersonalData() throws Exception {
        Map<String, Object> withPhone = on();
        withPhone.put("phone", "+33612345678");
        saved(trip.getId(), withPhone);
        AnnouncementEntity deleted = fx.planeTrip(20);
        saved(deleted.getId(), on());
        jdbc.update("UPDATE announcements SET deleted_at = NOW() WHERE id = ?", deleted.getId());

        // Vidé dès le commit de la finalisation : l'annulation de ses trajets part au même instant, en parallèle, et
        // réécrit toutes les colonnes d'un trajet lu après ce commit.
        List<Map<String, Object>> atCommit = new java.util.ArrayList<>();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            publisher.publishEvent(new UserFinalizedEvent(fx.travelerId,
                    com.yadony.api.auth.FinalizationReason.values()[0]));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    List.of(trip.getId(), deleted.getId()).forEach(id -> atCommit.add(row(id)));
                }
            });
        });

        assertThat(atCommit).hasSize(2).allSatisfy(row -> assertThat(row)
                .containsEntry("shopping_enabled", false)
                .containsEntry("shopping_recipient_name", null)
                .containsEntry("shopping_phone", null)
                .containsEntry("shopping_pickup_address_id", null));
    }

    // ── Poids maximum ────────────────────────────────────────────────────────

    @Test
    @DisplayName("commande de 5 kg pour 4 kg acceptés : 422 shopping-too-heavy, sur les trois chemins")
    void tooHeavyOnTheThreePaths() throws Exception {
        Map<String, Object> four = on();
        four.put("maxKg", 4);
        saved(trip.getId(), four);
        UUID id = trip.getId();

        assertTooHeavy(() -> bidNegotiationService.propose(id, fx.sender().uid(), proposal("STRIPE", shopping(7), VALUE),
                new MockHttpServletRequest()));
        assertTooHeavy(() -> bidService.createBid(id, fx.sender().uid(), firmOffer("STRIPE", shopping(7), VALUE),
                new MockHttpServletRequest()));
        assertTooHeavy(() -> bidCheckoutService.checkout(fx.sender().uid(), checkout(id, shopping(7), VALUE),
                new MockHttpServletRequest()));
        // Un colis ordinaire n'est pas concerné.
        assertThat(bidService.createBid(id, fx.sender().uid(), firmOffer("STRIPE", null, null),
                new MockHttpServletRequest())).isNotNull();
    }

    @Test
    @DisplayName("juste au maximum, option éteinte ou sans maximum : acceptée")
    void withinTheLimit() throws Exception {
        saved(trip.getId(), on());
        assertThat(propose(trip.getId())).isNotNull();

        Map<String, Object> two = on();
        two.put("maxKg", 2);
        AnnouncementEntity off = fx.planeTrip(12);
        saved(off.getId(), two);
        saved(off.getId(), Map.of("enabled", false));
        assertThat(propose(off.getId())).isNotNull();

        AnnouncementEntity unlimited = fx.planeTrip(12);
        Map<String, Object> none = on();
        none.remove("maxKg");
        saved(unlimited.getId(), none);
        assertThat(propose(unlimited.getId())).isNotNull();
    }

    private UUID propose(UUID tripId) {
        return bidNegotiationService.propose(tripId, fx.sender().uid(), proposal("STRIPE", shopping(7), VALUE),
                new MockHttpServletRequest()).bidId();
    }

    private static void assertTooHeavy(org.assertj.core.api.ThrowableAssert.ThrowingCallable creation) {
        assertThatThrownBy(creation).isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
            assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(ex.getErrorCode()).isEqualTo("shopping-too-heavy");
        });
    }
}

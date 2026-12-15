package com.yadony.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.payments.cash.PaymentMethod;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.endsWith;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /announcements/shopping-trips} (lot 3 shopping, A2) : seuls les trajets sur lesquels la proposition
 * réussira (avion, sans magasin de départ, ouverts, carte ou mobile money, pas le sien, pas bloqué), partis du pays de
 * livraison de la boutique vers le pays du lecteur, et jamais avant la date de livraison + 2 jours. Aujourd'hui figé au
 * 15/12/2026 (UTC).
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "yadony.shopping.enabled=true")
class ShoppingTripSearchIT {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
    private static final String READER_UID = "shop-trips-reader";

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired UserRepository userRepository;
    @Autowired ShoppingTripSearch shoppingTripSearch;
    @Autowired com.yadony.api.payments.currency.ExchangeRateRepository exchangeRateRepository;
    @MockitoSpyBean ShoppingGate shoppingGate;

    private UUID travelerId;
    private UUID readerId;

    @BeforeEach
    void seed() {
        shoppingTripSearch.setClock(Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC));
        announcementRepository.deleteAll();
        userRepository.deleteAll();
        // Prix convertis dans la devise du lecteur (sénégalais : F CFA) : taux requis.
        for (String[] rate : new String[][] {{"EUR", "1"}, {"XOF", "655.957"}}) {
            if (exchangeRateRepository.findById(rate[0]).isEmpty()) {
                exchangeRateRepository.save(new com.yadony.api.payments.currency.ExchangeRateEntity(
                        rate[0], new BigDecimal(rate[1])));
            }
        }
        travelerId = user("shop-trips-traveler", null).getId();
        readerId = user(READER_UID, "SN").getId();
    }

    @AfterEach
    void resetClock() {
        shoppingTripSearch.setClock(Clock.systemUTC());
    }

    @Test
    void excludesTripDepartingBeforeEndOfRangePlusMargin() throws Exception {
        // Shein 7-14 : fin 29/12, départ au plus tôt 31/12.
        UUID tooEarly = planeTrip(TODAY.plusDays(15));
        UUID first = planeTrip(TODAY.plusDays(16));

        JsonNode body = ok(request("shein"));

        assertThat(ids(body)).containsExactly(first).doesNotContain(tooEarly);
        assertThat(body.get("deliveryDate").asText()).isEqualTo("2026-12-29");
        assertThat(body.get("deliveryDateMin").asText()).isEqualTo("2026-12-22");
        assertThat(body.get("deliveryDateMax").asText()).isEqualTo("2026-12-29");
        assertThat(body.get("earliestDeparture").asText()).isEqualTo("2026-12-31");
        assertThat(body.get("slowDelivery").asBoolean()).isFalse();
    }

    @Test
    void mixedSelectionUsesSlowest() throws Exception {
        // Amazon 2-5 et Shein 7-14 : la plus lente fixe tout, même avec la rapide en premier.
        UUID tooEarly = planeTrip(TODAY.plusDays(15));
        UUID first = planeTrip(TODAY.plusDays(16));

        JsonNode body = ok(request("amazon", "shein"));

        assertThat(ids(body)).containsExactly(first).doesNotContain(tooEarly);
        assertThat(body.get("earliestDeparture").asText()).isEqualTo("2026-12-31");
    }

    @Test
    void userEarlierDateWidensResults() throws Exception {
        // Amazon 2-5 : la date choisie 17/12 (plancher) ouvre les départs dès le 19/12.
        UUID tooEarly = planeTrip(TODAY.plusDays(3));
        UUID atMargin = planeTrip(TODAY.plusDays(4));

        JsonNode body = ok(request("amazon").param("deliveryDate", "2026-12-17"));

        assertThat(ids(body)).containsExactly(atMargin).doesNotContain(tooEarly);
        assertThat(body.get("deliveryDate").asText()).isEqualTo("2026-12-17");
        assertThat(body.get("earliestDeparture").asText()).isEqualTo("2026-12-19");
        // Sans date : fin de fourchette (20/12), départ au plus tôt le 22/12.
        JsonNode byDefault = ok(request("amazon"));
        assertThat(ids(byDefault)).isEmpty();
        assertThat(byDefault.get("deliveryDate").asText()).isEqualTo("2026-12-20");
    }

    @Test
    void slowMerchantRefusesEarlierDate() throws Exception {
        // AliExpress 15-35 : date figée au 19/01/2027, une autre date est refusée.
        mockMvc.perform(request("aliexpress").param("deliveryDate", "2027-01-10"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.type").value(endsWith("shopping-delivery-fixed")));

        UUID tooEarly = planeTrip(LocalDate.of(2027, 1, 20));
        UUID first = planeTrip(LocalDate.of(2027, 1, 21));
        JsonNode body = ok(request("aliexpress"));
        assertThat(ids(body)).containsExactly(first).doesNotContain(tooEarly);
        assertThat(body.get("slowDelivery").asBoolean()).isTrue();
        assertThat(body.get("deliveryDate").asText()).isEqualTo("2027-01-19");
    }

    @Test
    void otherSiteUsesPrudentRange() throws Exception {
        // Aucun code (« Autre site ») : 10-25 j, lent, date figée au 09/01/2027, départ au plus tôt le 11/01.
        UUID tooEarly = planeTrip(LocalDate.of(2027, 1, 10));
        UUID first = planeTrip(LocalDate.of(2027, 1, 11));

        JsonNode body = ok(request());

        assertThat(ids(body)).containsExactly(first).doesNotContain(tooEarly);
        assertThat(body.get("slowDelivery").asBoolean()).isTrue();
        assertThat(body.get("earliestDeparture").asText()).isEqualTo("2027-01-11");
    }

    @Test
    void belowFloorRefused() throws Exception {
        mockMvc.perform(request("amazon").param("deliveryDate", "2026-12-16"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.type").value(endsWith("shopping-delivery-too-early")));
    }

    @Test
    void tooManyMerchantsRefused() throws Exception {
        String[] eleven = new String[11];
        java.util.Arrays.fill(eleven, "amazon");
        mockMvc.perform(request(eleven))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.type").value(endsWith("invalid-request")));
    }

    @Test
    void onlyPlaneFromDeliveryCountryToReaderCountry() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID plane = planeTrip(d);
        UUID boat = trip(travelerId, "FR", "SN", d, TransportMode.BOAT, "5", EnumSet.of(PaymentMethod.STRIPE), null);
        UUID fromBelgium = trip(travelerId, "BE", "SN", d, TransportMode.PLANE, "5",
                EnumSet.of(PaymentMethod.STRIPE), null);
        UUID toIvoryCoast = trip(travelerId, "FR", "CI", d, TransportMode.PLANE, "5",
                EnumSet.of(PaymentMethod.STRIPE), null);

        assertThat(ids(ok(request("shein")))).containsExactly(plane)
                .doesNotContain(boat, fromBelgium, toIvoryCoast);
    }

    @Test
    void arrivalCountryParamOverridesProfile() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID toSenegal = planeTrip(d);
        UUID toIvoryCoast = trip(travelerId, "FR", "CI", d, TransportMode.PLANE, "5",
                EnumSet.of(PaymentMethod.STRIPE), null);

        assertThat(ids(ok(request("shein").param("arrivalCountry", "ci"))))
                .containsExactly(toIvoryCoast).doesNotContain(toSenegal);
    }

    @Test
    void cashOnlyTripExcluded() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID card = planeTrip(d);
        UUID cashOnly = trip(travelerId, "FR", "SN", d, TransportMode.PLANE, "5", EnumSet.of(PaymentMethod.CASH), null);

        assertThat(ids(ok(request("shein")))).containsExactly(card).doesNotContain(cashOnly);
    }

    @Test
    void storeTripAndOwnTripExcluded() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID open = planeTrip(d);
        UUID storeTrip = trip(travelerId, "FR", "SN", d, TransportMode.PLANE, "5",
                EnumSet.of(PaymentMethod.STRIPE), UUID.randomUUID());
        UUID ownTrip = trip(readerId, "FR", "SN", d, TransportMode.PLANE, "5", EnumSet.of(PaymentMethod.STRIPE), null);
        AnnouncementEntity full = announcementRepository.findById(
                trip(travelerId, "FR", "SN", d, TransportMode.PLANE, "5", EnumSet.of(PaymentMethod.STRIPE), null))
                .orElseThrow();
        full.setStatus(AnnouncementStatus.FULL);
        announcementRepository.save(full);

        assertThat(ids(ok(request("shein")))).containsExactly(open)
                .doesNotContain(storeTrip, ownTrip, full.getId());
    }

    @Test
    void sortedByDepartureThenPrice() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID laterCheap = trip(travelerId, "FR", "SN", d.plusDays(1), TransportMode.PLANE, "4",
                EnumSet.of(PaymentMethod.STRIPE), null);
        UUID soonExpensive = trip(travelerId, "FR", "SN", d, TransportMode.PLANE, "10",
                EnumSet.of(PaymentMethod.STRIPE), null);
        UUID soonCheap = trip(travelerId, "FR", "SN", d, TransportMode.PLANE, "6",
                EnumSet.of(PaymentMethod.STRIPE), null);

        assertThat(ids(ok(request("shein")))).containsExactly(soonCheap, soonExpensive, laterCheap);
    }

    @Test
    void flagOffIs404FeatureDisabled() throws Exception {
        doThrow(YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "feature-disabled",
                "problem.feature-disabled.shopping")).when(shoppingGate).requireEnabled();

        mockMvc.perform(request("shein"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.type").value(endsWith("feature-disabled")));
    }

    @Test
    void cardsNeverCarryTravelerAddressOrPhone() throws Exception {
        planeTrip(TODAY.plusDays(20));

        String json = mockMvc.perform(request("shein")).andExpect(status().isOk())
                .andExpect(jsonPath("$.trips.content[0].pickupAddress").doesNotExist())
                .andExpect(jsonPath("$.trips.content[0].deliveryAddress").doesNotExist())
                .andExpect(jsonPath("$.trips.content[0].pricePerKgDisplay").exists())
                .andExpect(jsonPath("$.trips.content[0].availableKg").exists())
                .andReturn().getResponse().getContentAsString();

        assertThat(json).doesNotContain("Rue du Voyageur").doesNotContain("Rue de l'aéroport")
                .doesNotContainIgnoringCase("phone");
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    private MockHttpServletRequestBuilder request(String... merchantCodes) {
        MockHttpServletRequestBuilder request = get("/announcements/shopping-trips")
                .with(authentication(new UsernamePasswordAuthenticationToken(READER_UID, null,
                        List.of(new SimpleGrantedAuthority("ROLE_SENDER")))));
        for (String code : merchantCodes) {
            request = request.param("merchantCodes", code);
        }
        return request;
    }

    private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
        ResultActions result = mockMvc.perform(request).andExpect(status().isOk());
        return objectMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static List<UUID> ids(JsonNode body) {
        List<UUID> ids = new ArrayList<>();
        body.get("trips").get("content").forEach(n -> ids.add(UUID.fromString(n.get("id").asText())));
        return ids;
    }

    private UserEntity user(String uid, String country) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid(uid);
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(new HashSet<>(List.of(Role.TRAVELER, Role.SENDER)));
        user.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
        user.setCountry(country);
        return userRepository.save(user);
    }

    private UUID planeTrip(LocalDate departure) {
        return trip(travelerId, "FR", "SN", departure, TransportMode.PLANE, "5", EnumSet.of(PaymentMethod.STRIPE),
                null);
    }

    private UUID trip(UUID traveler, String fromCountry, String toCountry, LocalDate departure, TransportMode mode,
                      String pricePerKg, Set<PaymentMethod> methods, UUID departureStoreId) {
        AnnouncementEntity e = new AnnouncementEntity();
        e.setTravelerId(traveler);
        e.setDepartureCity("BE".equals(fromCountry) ? "Bruxelles" : "Paris");
        e.setDepartureCountryCode(fromCountry);
        e.setArrivalCity("CI".equals(toCountry) ? "Abidjan" : "Dakar");
        e.setArrivalCountryCode(toCountry);
        e.setDepartureDate(departure);
        e.setAvailableKg(new BigDecimal("8"));
        e.setTotalKg(new BigDecimal("8"));
        e.setPricePerKg(new BigDecimal(pricePerKg));
        e.setPricePerKgEur(new BigDecimal(pricePerKg));
        e.setCurrency("EUR");
        e.setAcceptedPaymentMethods(EnumSet.copyOf(methods));
        e.setStatus(AnnouncementStatus.ACTIVE);
        e.setTransportMode(mode);
        e.setDepartureStoreId(departureStoreId);
        e.setPickupAddressLabel("Rue du Voyageur");
        e.setPickupLat(BigDecimal.valueOf(48.8566));
        e.setPickupLng(BigDecimal.valueOf(2.3522));
        e.setDeliveryAddressLabel("Rue de l'aéroport");
        e.setDeliveryLat(BigDecimal.valueOf(14.6928));
        e.setDeliveryLng(BigDecimal.valueOf(-17.4467));
        return announcementRepository.save(e).getId();
    }
}

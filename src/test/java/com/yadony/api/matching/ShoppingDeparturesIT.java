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
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /announcements/shopping-departures} (Shopping en 3 étapes, lot 2) : qui part vers une ville, et le dernier
 * jour pour commander dans chaque boutique. Mêmes trajets que {@code shopping-trips}. Aujourd'hui figé au 22/12/2026
 * (UTC).
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = {"yadony.shopping.enabled=true", "yadony.shopping.cash-allowed=true"})
class ShoppingDeparturesIT {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 22);
    private static final String READER_UID = "shop-departures-reader";

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired UserRepository userRepository;
    @Autowired ShoppingTripSearch shoppingTripSearch;
    @Autowired com.yadony.api.payments.currency.ExchangeRateRepository exchangeRateRepository;
    @Autowired BidRepository bidRepository;
    @Autowired com.yadony.api.auth.UserBlockJpaRepository userBlockRepository;
    @Autowired com.yadony.api.shopping.ShoppingProperties shoppingProperties;
    @MockitoSpyBean ShoppingGate shoppingGate;

    private UUID travelerId;
    private UUID readerId;

    @BeforeEach
    void seed() {
        shoppingTripSearch.setClock(Clock.fixed(Instant.parse("2026-12-22T10:00:00Z"), ZoneOffset.UTC));
        bidRepository.deleteAll();
        userBlockRepository.deleteAll();
        announcementRepository.deleteAll();
        userRepository.deleteAll();
        // Prix convertis dans la devise du lecteur (sénégalais : F CFA) : taux requis.
        for (String[] rate : new String[][] {{"EUR", "1"}, {"XOF", "655.957"}}) {
            if (exchangeRateRepository.findById(rate[0]).isEmpty()) {
                exchangeRateRepository.save(new com.yadony.api.payments.currency.ExchangeRateEntity(
                        rate[0], new BigDecimal(rate[1])));
            }
        }
        travelerId = user("shop-departures-traveler", null).getId();
        readerId = user(READER_UID, "SN").getId();
    }

    @AfterEach
    void resetClock() {
        shoppingTripSearch.setClock(Clock.systemUTC());
    }

    @Test
    void givesTheLastOrderDayOfEachShop() throws Exception {
        UUID january5 = planeTrip(LocalDate.of(2027, 1, 5));
        UUID january19 = planeTrip(LocalDate.of(2027, 1, 19));

        JsonNode body = ok(departures());

        assertThat(ids(body)).containsExactly(january5, january19);
        assertThat(body.get("page").asInt()).isZero();
        assertThat(body.get("hasMore").asBoolean()).isFalse();
        JsonNode first = body.get("departures").get(0);
        assertThat(orderBefore(first)).containsEntry("zara", "2026-12-27").containsEntry("amazon", "2026-12-29")
                .containsEntry("asos", "2026-12-26").doesNotContainKeys("shein", "temu", "aliexpress", "other");
        assertThat(late(first)).containsExactly("shein", "temu", "aliexpress", "other");
        JsonNode second = body.get("departures").get(1);
        assertThat(orderBefore(second)).containsEntry("shein", "2027-01-03").containsEntry("temu", "2026-12-23")
                .containsEntry("other", "2026-12-23");
        assertThat(late(second)).containsExactly("aliexpress");
    }

    /** Un trajet qu'aucune boutique ne rattrape n'est pas montré (la plus rapide livre en 5 jours, marge 2). */
    @Test
    void aTripWithoutAnyShopOnTimeIsLeftOut() throws Exception {
        UUID tooSoon = planeTrip(TODAY.plusDays(6));
        UUID justInTime = planeTrip(TODAY.plusDays(7));

        assertThat(ids(ok(departures()))).containsExactly(justInTime).doesNotContain(tooSoon);
    }

    /** Lot 3 : qui a dit recevoir des achats passe devant, même s'il part plus tard ; les autres restent visibles. */
    @Test
    void tripsThatReceivePurchasesComeFirst() throws Exception {
        UUID sooner = planeTrip(TODAY.plusDays(15));
        UUID receiver = receiver(TODAY.plusDays(20), new BigDecimal("5"));
        UUID withoutLimit = receiver(TODAY.plusDays(22), null);

        JsonNode body = ok(departures());
        assertThat(ids(body)).containsExactly(receiver, withoutLimit, sooner);
        JsonNode first = body.get("departures").get(0);
        assertThat(first.get("shoppingEnabled").asBoolean()).isTrue();
        assertThat(first.get("shoppingMaxKg").decimalValue()).isEqualByComparingTo("5");
        JsonNode last = body.get("departures").get(2);
        assertThat(last.get("shoppingEnabled").asBoolean()).isFalse();
        assertThat(last.path("shoppingMaxKg").isNumber()).isFalse();
        // Ni l'adresse ni le nom ne sortent vers l'expéditeur.
        assertThat(body.toString()).doesNotContain("Awa Diallo", "pickupAddressId", "recipientName");

        JsonNode trips = ok(trips("zara"));
        assertThat(trips.get("trips").get("content")).extracting(t -> t.get("id").asText())
                .containsExactly(receiver.toString(), withoutLimit.toString(), sooner.toString());
        assertThat(trips.get("options")).extracting(o -> o.get("tripId").asText())
                .containsExactly(receiver.toString(), withoutLimit.toString());
        assertThat(trips.toString()).doesNotContain("Awa Diallo");
    }

    @Test
    void theSwitchKeepsOnlyTripsThatReceivePurchases() throws Exception {
        planeTrip(TODAY.plusDays(15));
        UUID receiver = receiver(TODAY.plusDays(20), null);

        doReturn(true).when(shoppingGate).tripOptionRequired();

        assertThat(ids(ok(departures()))).containsExactly(receiver);
        assertThat(ok(trips("zara")).get("trips").get("content")).hasSize(1);
    }

    @Test
    void onlyTheRequestedCity() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID dakar = planeTrip(d);
        UUID abidjan = trip(travelerId, "FR", "CI", d, TransportMode.PLANE, "5", EnumSet.of(PaymentMethod.STRIPE), null);

        assertThat(ids(ok(departures().param("arrivalCountry", "CI").param("arrivalCity", " abidjan "))))
                .containsExactly(abidjan).doesNotContain(dakar);
        assertThat(ids(ok(departures().param("arrivalCountry", "CI").param("arrivalCity", "Bouaké")))).isEmpty();
    }

    @Test
    void cashOnlyTripFollowsTheSwitch() throws Exception {
        UUID cashOnly = trip(travelerId, "FR", "SN", TODAY.plusDays(20), TransportMode.PLANE, "5",
                EnumSet.of(PaymentMethod.CASH), null);

        assertThat(ids(ok(departures()))).isEmpty();
        assertThat(ids(ok(departures().param("includeCash", "true")))).containsExactly(cashOnly);
        doReturn(false).when(shoppingGate).cashAllowed();
        assertThat(ids(ok(departures().param("includeCash", "true")))).isEmpty();
    }

    /** Les filtres sont ceux de {@code shopping-trips} : une demande en cours, un blocage, son propre trajet. */
    @Test
    void sharesTheFiltersOfShoppingTrips() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID open = planeTrip(d);
        UUID withLiveBid = planeTrip(d);
        bid(withLiveBid, readerId, BidStatus.PENDING);
        trip(readerId, "FR", "SN", d, TransportMode.PLANE, "5", EnumSet.of(PaymentMethod.STRIPE), null);
        UUID blockedTraveler = user("shop-departures-blocked", null).getId();
        trip(blockedTraveler, "FR", "SN", d, TransportMode.PLANE, "5", EnumSet.of(PaymentMethod.STRIPE), null);
        block(readerId, blockedTraveler);

        assertThat(ids(ok(departures()))).containsExactly(open);
    }

    /** Une boutique annoncée à temps l'est aussi pour la demande envoyée le même jour. */
    @Test
    void everyShopOnTimeIsAcceptedTheSameDay() throws Exception {
        UUID january19 = planeTrip(LocalDate.of(2027, 1, 19));
        JsonNode departure = ok(departures()).get("departures").get(0);

        for (String code : orderBefore(departure).keySet()) {
            JsonNode body = ok(trips(code).param("tripId", january19.toString()));
            assertThat(body.get("trips").get("content")).as(code).hasSize(1);
            assertThat(LocalDate.parse(body.get("deliveryDate").asText()).plusDays(2)).as(code)
                    .isBeforeOrEqualTo(LocalDate.of(2027, 1, 19));
        }
        for (String code : late(departure)) {
            assertThat(ok(trips(code).param("tripId", january19.toString())).get("trips").get("content")).as(code)
                    .isEmpty();
        }
    }

    /** {@code tripId} : ce trajet seul, s'il passe tous les filtres ; {@code arrivalCity} comme pour les départs. */
    @Test
    void shoppingTripsCanBeNarrowedToOneTripAndOneCity() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID wanted = planeTrip(d);
        UUID abidjan = trip(travelerId, "FR", "CI", d, TransportMode.PLANE, "5", EnumSet.of(PaymentMethod.STRIPE), null);

        JsonNode one = ok(trips("zara").param("tripId", wanted.toString()));
        assertThat(one.get("trips").get("content")).hasSize(1);
        assertThat(one.get("trips").get("content").get(0).get("id").asText()).isEqualTo(wanted.toString());
        JsonNode city = ok(trips("zara").param("arrivalCountry", "CI").param("arrivalCity", "Abidjan"));
        assertThat(city.get("trips").get("content")).hasSize(1);
        assertThat(city.get("trips").get("content").get(0).get("id").asText()).isEqualTo(abidjan.toString());
        assertThat(ok(trips("zara").param("arrivalCountry", "CI").param("arrivalCity", "Dakar")).get("trips")
                .get("content")).isEmpty();
    }

    @Test
    void pagesAreBoundedAndTellWhenThereIsMore() throws Exception {
        UUID first = planeTrip(TODAY.plusDays(20));
        UUID second = planeTrip(TODAY.plusDays(21));

        JsonNode page0 = ok(departures().param("size", "1"));
        assertThat(ids(page0)).containsExactly(first);
        assertThat(page0.get("hasMore").asBoolean()).isTrue();
        JsonNode page1 = ok(departures().param("size", "1").param("page", "1"));
        assertThat(ids(page1)).containsExactly(second);
        assertThat(page1.get("hasMore").asBoolean()).isFalse();
        assertThat(ids(ok(departures().param("size", "-3").param("page", "-1")))).containsExactly(first);
    }

    @Test
    void neverCarriesTheTravelerAddress() throws Exception {
        planeTrip(TODAY.plusDays(20));

        String body = mockMvc.perform(departures()).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();

        assertThat(body).doesNotContain("Rue du Voyageur").doesNotContain("Rue de l'aéroport");
    }

    @Test
    void sameGuardAsShoppingTrips() throws Exception {
        doThrow(YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "feature-disabled",
                "problem.feature-disabled.shopping")).when(shoppingGate).requireEnabledFor(READER_UID);
        mockMvc.perform(departures()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.type").value(endsWith("feature-disabled")));

        mockMvc.perform(get("/announcements/shopping-departures")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/announcements/shopping-departures").with(authentication(
                        new UsernamePasswordAuthenticationToken("inconnu", null,
                                List.of(new SimpleGrantedAuthority("ROLE_SENDER"))))))
                .andExpect(status().isUnauthorized());
    }

    private void bid(UUID announcementId, UUID senderId, BidStatus status) {
        bid(announcementId, senderId, status, PaymentMethod.STRIPE);
    }

    private UUID bid(UUID announcementId, UUID senderId, BidStatus status, PaymentMethod paymentMethod) {
        BidEntity bid = new BidEntity();
        bid.setPaymentMethod(paymentMethod);
        bid.setAnnouncementId(announcementId);
        bid.setSenderId(senderId);
        bid.setStatus(status);
        return bidRepository.save(bid).getId();
    }

    private void block(UUID blocker, UUID blocked) {
        com.yadony.api.auth.UserBlockEntity block = new com.yadony.api.auth.UserBlockEntity();
        block.setBlockerId(blocker);
        block.setBlockedId(blocked);
        userBlockRepository.save(block);
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    private MockHttpServletRequestBuilder departures() {
        return get("/announcements/shopping-departures").with(reader());
    }

    private MockHttpServletRequestBuilder trips(String merchantCode) {
        return get("/announcements/shopping-trips").with(reader()).param("merchantCodes", merchantCode);
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor reader() {
        return authentication(new UsernamePasswordAuthenticationToken(READER_UID, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"))));
    }

    private static List<UUID> ids(JsonNode body) {
        List<UUID> ids = new ArrayList<>();
        body.get("departures").forEach(n -> ids.add(UUID.fromString(n.get("trip").get("id").asText())));
        return ids;
    }

    private static java.util.Map<String, String> orderBefore(JsonNode departure) {
        java.util.Map<String, String> days = new java.util.LinkedHashMap<>();
        departure.get("shops").forEach(s -> days.put(s.get("merchantCode").asText(), s.get("orderBefore").asText()));
        return days;
    }

    private static List<String> late(JsonNode departure) {
        List<String> codes = new ArrayList<>();
        departure.get("lateMerchantCodes").forEach(c -> codes.add(c.asText()));
        return codes;
    }

    private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
        ResultActions result = mockMvc.perform(request).andExpect(status().isOk());
        return objectMapper.readTree(result.andReturn().getResponse().getContentAsString());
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

    /** Trajet dont le voyageur a dit « Je reçois des achats en ligne ». */
    private UUID receiver(LocalDate departure, BigDecimal maxKg) {
        AnnouncementEntity trip = announcementRepository.findById(planeTrip(departure)).orElseThrow();
        trip.setShoppingOption(maxKg, UUID.randomUUID(), "Awa Diallo", null, java.time.LocalDateTime.of(2026, 12, 20, 9, 0));
        return announcementRepository.save(trip).getId();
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

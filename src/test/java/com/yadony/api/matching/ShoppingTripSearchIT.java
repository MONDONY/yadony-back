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
 * {@code GET /announcements/shopping-trips} (lot 3 shopping, A2) : seuls les trajets sur lesquels la proposition
 * réussira (avion, sans magasin de départ, ouverts, carte ou mobile money, pas le sien, pas bloqué), partis du pays de
 * livraison de la boutique vers le pays du lecteur, et jamais avant la date de livraison + 2 jours. Lot 4 : espèces
 * seules listées avec {@code includeCash=true} si l'interrupteur l'autorise, jamais vers un magasin d'arrivée. Aujourd'hui
 * figé au 15/12/2026 (UTC).
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = {"yadony.shopping.enabled=true", "yadony.shopping.cash-allowed=true"})
class ShoppingTripSearchIT {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
    private static final String READER_UID = "shop-trips-reader";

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
        shoppingTripSearch.setClock(Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC));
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

    /** Lot 4 : boutique rapide (Amazon 2-5), une date avant la fin du délai est refusée comme pour une lente. */
    @Test
    void earlierDateIsRefusedForAFastShop() throws Exception {
        mockMvc.perform(request("amazon").param("deliveryDate", "2026-12-17"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.type").value(endsWith("shopping-delivery-fixed")))
                .andExpect(jsonPath("$.deliveryDate").value("2026-12-20"));
        // La veille de la fin passe (changement de jour UTC).
        mockMvc.perform(request("amazon").param("deliveryDate", "2026-12-19")).andExpect(status().isOk());
    }

    /** Sans date : la fin du délai (20/12), départ au plus tôt le 22/12 ; « 2 à 5 jours » reste servi. */
    @Test
    void noDateUsesTheEndOfTheRange() throws Exception {
        UUID tooEarly = planeTrip(TODAY.plusDays(6));
        UUID atMargin = planeTrip(TODAY.plusDays(7));

        JsonNode body = ok(request("amazon"));

        assertThat(ids(body)).containsExactly(atMargin).doesNotContain(tooEarly);
        assertThat(body.get("deliveryDate").asText()).isEqualTo("2026-12-20");
        assertThat(body.get("deliveryDateMin").asText()).isEqualTo("2026-12-17");
        assertThat(body.get("earliestDeparture").asText()).isEqualTo("2026-12-22");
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

    /** Boutique lente (AliExpress, date fixe 19/01/2027) : une date plus tardive est acceptée, jamais un 422. */
    @Test
    void slowMerchantAcceptsLaterDate() throws Exception {
        UUID tooEarly = planeTrip(LocalDate.of(2027, 1, 30));
        UUID ok = planeTrip(LocalDate.of(2027, 2, 1));

        JsonNode body = ok(request("aliexpress").param("deliveryDate", "2027-01-30"));

        assertThat(body.get("deliveryDate").asText()).isEqualTo("2027-01-30");
        assertThat(ids(body)).containsExactly(ok).doesNotContain(tooEarly);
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

    /** Lot 4 : la nouvelle app, qui sait proposer en espèces à la livraison, demande aussi les trajets espèces seules. */
    @Test
    void cashOnlyTripListedWithIncludeCash() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID card = planeTrip(d);
        UUID cashOnly = trip(travelerId, "FR", "SN", d, TransportMode.PLANE, "6", EnumSet.of(PaymentMethod.CASH), null);

        assertThat(ids(ok(request("shein").param("includeCash", "true")))).containsExactly(card, cashOnly);
        assertThat(ids(ok(request("shein").param("includeCash", "false")))).containsExactly(card);
    }

    @Test
    void includeCashIgnoredWhenSwitchedOff() throws Exception {
        doReturn(false).when(shoppingGate).cashAllowed();
        LocalDate d = TODAY.plusDays(20);
        UUID card = planeTrip(d);
        UUID cashOnly = trip(travelerId, "FR", "SN", d, TransportMode.PLANE, "6", EnumSet.of(PaymentMethod.CASH), null);

        assertThat(ids(ok(request("shein").param("includeCash", "true")))).containsExactly(card)
                .doesNotContain(cashOnly);
    }

    /** Magasin d'arrivée : un magasinier remettrait le colis, les espèces y sont refusées (422), le trajet reste écarté. */
    @Test
    void cashOnlyTripWithAnArrivalStoreStaysExcluded() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID card = planeTrip(d);
        AnnouncementEntity storeTrip = announcementRepository.findById(
                trip(travelerId, "FR", "SN", d, TransportMode.PLANE, "6", EnumSet.of(PaymentMethod.CASH), null))
                .orElseThrow();
        storeTrip.setArrivalStoreId(UUID.randomUUID());
        announcementRepository.save(storeTrip);

        assertThat(ids(ok(request("shein").param("includeCash", "true")))).containsExactly(card)
                .doesNotContain(storeTrip.getId());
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

    // ── Fix round 1 ────────────────────────────────────────────────────────────────────────────

    @Test
    void tripWithLiveBidOfReaderExcluded() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID free = planeTrip(d);
        UUID negotiating = planeTrip(d);
        UUID pending = planeTrip(d);
        UUID rejectedBefore = planeTrip(d);
        UUID otherSender = planeTrip(d);
        bid(negotiating, readerId, BidStatus.NEGOTIATING);
        bid(pending, readerId, BidStatus.PENDING);
        bid(rejectedBefore, readerId, BidStatus.REJECTED);
        bid(otherSender, travelerId, BidStatus.PENDING);

        assertThat(ids(ok(request("shein")))).containsExactlyInAnyOrder(free, rejectedBefore, otherSender)
                .doesNotContain(negotiating, pending);
    }

    /**
     * Même règle que {@code BidService.assertCanBidOn} : une demande mobile money en attente de dépôt bloque (409
     * already-bid), le trajet est écarté ; une demande carte impayée est abandonnée par la nouvelle, le trajet reste.
     */
    @Test
    void awaitingMobileMoneyBidExcludedButUnpaidCardKept() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID awaitingMobileMoney = planeTrip(d);
        UUID awaitingCard = planeTrip(d);
        bid(awaitingMobileMoney, readerId, BidStatus.AWAITING_PAYMENT, PaymentMethod.MOBILE_MONEY);
        bid(awaitingCard, readerId, BidStatus.AWAITING_PAYMENT, PaymentMethod.STRIPE);

        assertThat(ids(ok(request("shein")))).contains(awaitingCard).doesNotContain(awaitingMobileMoney);
    }

    /**
     * Commande en ligne accordée par le voyageur (prix d'accord posé), en attente du paiement carte : trajet écarté, une
     * nouvelle proposition y répondrait 409 shopping-agreement-pending. Une demande shopping carte impayée sans accord
     * reste listée (remplaçable).
     */
    @Test
    void agreedCardBidAwaitingPaymentExcluded() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID agreed = planeTrip(d);
        UUID unpaidWithoutAgreement = planeTrip(d);
        BidEntity agreedBid = bidRepository.findById(
                bid(agreed, readerId, BidStatus.AWAITING_PAYMENT, PaymentMethod.STRIPE)).orElseThrow();
        agreedBid.setParcelKind(ParcelKind.SHOPPING);
        agreedBid.setNegotiatedGrossEur(new BigDecimal("56.00"));
        bidRepository.save(agreedBid);
        BidEntity unpaidBid = bidRepository.findById(
                bid(unpaidWithoutAgreement, readerId, BidStatus.AWAITING_PAYMENT, PaymentMethod.STRIPE)).orElseThrow();
        unpaidBid.setParcelKind(ParcelKind.SHOPPING);
        bidRepository.save(unpaidBid);

        assertThat(ids(ok(request("shein")))).contains(unpaidWithoutAgreement).doesNotContain(agreed);
    }

    @Test
    void unknownReaderIs401() throws Exception {
        mockMvc.perform(get("/announcements/shopping-trips").param("merchantCodes", "shein")
                        .with(authentication(new UsernamePasswordAuthenticationToken("shop-trips-ghost", null,
                                List.of(new SimpleGrantedAuthority("ROLE_SENDER"))))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void farDeliveryDateRefusedWithout500() throws Exception {
        mockMvc.perform(request("amazon").param("deliveryDate", "+999999999-12-31"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(request("amazon").param("deliveryDate", "2027-12-16"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.type").value(endsWith("shopping-delivery-too-far")));
        // Aujourd'hui + 365 : accepté (plus tard est sûr).
        mockMvc.perform(request("amazon").param("deliveryDate", "2027-12-15")).andExpect(status().isOk());
    }

    @Test
    void capacityZeroExcludedAndFreeKgIncluded() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID open = planeTrip(d);
        AnnouncementEntity empty = announcementRepository.findById(planeTrip(d)).orElseThrow();
        empty.setAvailableKg(BigDecimal.ZERO);
        announcementRepository.save(empty);
        AnnouncementEntity freeKg = announcementRepository.findById(planeTrip(d)).orElseThrow();
        freeKg.setCapacityUnit(CapacityUnit.KG_FREE);
        freeKg.setAvailableKg(BigDecimal.ZERO);
        announcementRepository.save(freeKg);

        assertThat(ids(ok(request("shein")))).containsExactlyInAnyOrder(open, freeKg.getId())
                .doesNotContain(empty.getId());
    }

    @Test
    void blockedTravelerExcludedBothWays() throws Exception {
        LocalDate d = TODAY.plusDays(20);
        UUID blockedByReader = planeTrip(d);
        UUID otherTravelerId = user("shop-trips-blocker", null).getId();
        UUID blockerTrip = trip(otherTravelerId, "FR", "SN", d, TransportMode.PLANE, "5",
                EnumSet.of(PaymentMethod.STRIPE), null);
        block(readerId, travelerId);
        block(otherTravelerId, readerId);

        assertThat(ids(ok(request("shein")))).doesNotContain(blockedByReader, blockerTrip).isEmpty();
    }

    @Test
    void pageBoundsAreClamped() throws Exception {
        UUID trip = planeTrip(TODAY.plusDays(20));

        JsonNode big = ok(request("shein").param("size", "500"));
        assertThat(big.get("trips").get("size").asInt()).isEqualTo(50);
        JsonNode negative = ok(request("shein").param("page", "-1").param("size", "0"));
        assertThat(negative.get("trips").get("page").asInt()).isZero();
        assertThat(negative.get("trips").get("size").asInt()).isEqualTo(1);
        assertThat(ids(negative)).containsExactly(trip);
        // D13 : un numéro de page énorme (décalage au-delà d'Integer.MAX_VALUE) est ramené, jamais un 500.
        JsonNode huge = ok(request("shein").param("page", "50000000").param("size", "50"));
        assertThat(huge.get("trips").get("page").asInt()).isEqualTo(ShoppingTripSearch.MAX_PAGE);
        assertThat(ids(huge)).isEmpty();
        JsonNode max = ok(request("shein").param("page", String.valueOf(Integer.MAX_VALUE)).param("size", "50"));
        assertThat(max.get("trips").get("page").asInt()).isEqualTo(ShoppingTripSearch.MAX_PAGE);
    }

    /** Expéditeur de la diaspora (réside en France, pays de départ) : jamais de filtre FR → FR, ses trajets sortent. */
    @Test
    void residenceEqualToDepartureCountryIsNotAnArrivalFilter() throws Exception {
        UserEntity reader = userRepository.findById(readerId).orElseThrow();
        reader.setCountry("FR");
        userRepository.save(reader);
        LocalDate d = TODAY.plusDays(20);
        UUID toSenegal = planeTrip(d);
        UUID toIvoryCoast = trip(travelerId, "FR", "CI", d, TransportMode.PLANE, "5",
                EnumSet.of(PaymentMethod.STRIPE), null);

        assertThat(ids(ok(request("shein")))).containsExactlyInAnyOrder(toSenegal, toIvoryCoast);
    }

    /** Résidence = pays de départ, destination déclarée à l'inscription : repli sur elle. */
    @Test
    void residenceEqualToDepartureFallsBackToIntentDestination() throws Exception {
        UserEntity reader = userRepository.findById(readerId).orElseThrow();
        reader.setCountry("fr");
        reader.setIntentDestinationCountry("CI");
        userRepository.save(reader);
        LocalDate d = TODAY.plusDays(20);
        UUID toSenegal = planeTrip(d);
        UUID toIvoryCoast = trip(travelerId, "FR", "CI", d, TransportMode.PLANE, "5",
                EnumSet.of(PaymentMethod.STRIPE), null);

        assertThat(ids(ok(request("shein")))).containsExactly(toIvoryCoast).doesNotContain(toSenegal);
    }

    @Test
    void defaultArrivalCountryRules() {
        assertThat(ShoppingTripSearch.defaultArrivalCountry("FR", "SN", "CI")).isEqualTo("SN");
        assertThat(ShoppingTripSearch.defaultArrivalCountry("FR", "FR", "CI")).isEqualTo("CI");
        assertThat(ShoppingTripSearch.defaultArrivalCountry("FR", "FR", null)).isNull();
        assertThat(ShoppingTripSearch.defaultArrivalCountry("FR", "FR", "FR")).isNull();
        assertThat(ShoppingTripSearch.defaultArrivalCountry("FR", null, " ")).isNull();
        assertThat(ShoppingTripSearch.defaultArrivalCountry("FR", null, "ML")).isEqualTo("ML");
    }

    @Test
    void noProfileCountryNorParamMeansNoArrivalFilter() throws Exception {
        UserEntity reader = userRepository.findById(readerId).orElseThrow();
        reader.setCountry(null);
        userRepository.save(reader);
        LocalDate d = TODAY.plusDays(20);
        UUID toSenegal = planeTrip(d);
        UUID toIvoryCoast = trip(travelerId, "FR", "CI", d, TransportMode.PLANE, "5",
                EnumSet.of(PaymentMethod.STRIPE), null);

        assertThat(ids(ok(request("shein")))).containsExactlyInAnyOrder(toSenegal, toIvoryCoast);
    }

    @Test
    void realFlagOffWinsOverTooManyMerchants() throws Exception {
        // Le vrai contrôle du drapeau (ShoppingProperties éteint), pas un bouchon : il passe avant la validation.
        org.mockito.Mockito.doAnswer(invocation -> {
            new com.yadony.api.shopping.ShoppingProperties(false, shoppingProperties.minDaysBeforeDeparture(),
                    shoppingProperties.deferralMaxDays(), shoppingProperties.strayPickupDays(),
                    shoppingProperties.unknownMerchantDaysMin(), shoppingProperties.unknownMerchantDaysMax(),
                    shoppingProperties.classicPathEnabled(), shoppingProperties.cashAllowed()).requireEnabled();
            return null;
        }).when(shoppingGate).requireEnabled();
        String[] eleven = new String[11];
        java.util.Arrays.fill(eleven, "amazon");

        mockMvc.perform(request(eleven))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.type").value(endsWith("feature-disabled")));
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

package com.yadony.api.matching;

import com.yadony.api.matching.dto.ShoppingDeparturesResponse.Shop;
import com.yadony.api.matching.dto.ShoppingShopDelay;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Date limite de commande de chaque boutique pour un départ : départ, moins la marge, moins le délai maximum. */
class ShoppingDeparturesTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 22);
    private static final List<ShoppingShopDelay> SHOPS = List.of(
            new ShoppingShopDelay("shein", 14, "FR"), new ShoppingShopDelay("amazon", 5, "FR"),
            new ShoppingShopDelay("zara", 7, "FR"), new ShoppingShopDelay("asos", 8, "FR"),
            new ShoppingShopDelay("temu", 25, "FR"), new ShoppingShopDelay("aliexpress", 35, "FR"),
            new ShoppingShopDelay("other", 25, "FR"));

    @Test
    void eachShopHasItsLastOrderDay() {
        ShoppingDepartures.Deadlines january5 = ShoppingDepartures.deadlines(SHOPS, "FR",
                LocalDate.of(2027, 1, 5), 2, TODAY);

        assertThat(january5.onTime()).containsExactly(
                new Shop("amazon", LocalDate.of(2026, 12, 29)),
                new Shop("zara", LocalDate.of(2026, 12, 27)),
                new Shop("asos", LocalDate.of(2026, 12, 26)));
        assertThat(january5.late()).containsExactly("shein", "temu", "aliexpress", "other");
    }

    @Test
    void aLaterDepartureOpensTheSlowShops() {
        ShoppingDepartures.Deadlines january19 = ShoppingDepartures.deadlines(SHOPS, "FR",
                LocalDate.of(2027, 1, 19), 2, TODAY);

        assertThat(january19.onTime()).contains(
                new Shop("shein", LocalDate.of(2027, 1, 3)),
                new Shop("temu", LocalDate.of(2026, 12, 23)),
                new Shop("other", LocalDate.of(2026, 12, 23)));
        assertThat(january19.late()).containsExactly("aliexpress");
    }

    /** Le dernier jour compte encore : la demande envoyée ce jour-là passe. */
    @Test
    void theLastDayIsStillOnTime() {
        LocalDate departure = LocalDate.of(2027, 1, 5);
        List<ShoppingShopDelay> zara = List.of(new ShoppingShopDelay("zara", 7, "FR"));

        assertThat(ShoppingDepartures.deadlines(zara, "FR", departure, 2, LocalDate.of(2026, 12, 27)).late()).isEmpty();
        assertThat(ShoppingDepartures.deadlines(zara, "FR", departure, 2, LocalDate.of(2026, 12, 28)).onTime())
                .isEmpty();
    }

    /** Une boutique ne livre que dans son pays : ni à temps ni en retard pour un trajet parti d'ailleurs. */
    @Test
    void aShopOfAnotherCountryIsLeftOut() {
        List<ShoppingShopDelay> shops = List.of(new ShoppingShopDelay("zara", 7, "FR"),
                new ShoppingShopDelay("bol", 3, "BE"));

        ShoppingDepartures.Deadlines fromBelgium = ShoppingDepartures.deadlines(shops, "be",
                LocalDate.of(2027, 1, 5), 2, TODAY);

        assertThat(fromBelgium.onTime()).extracting(Shop::merchantCode).containsExactly("bol");
        assertThat(fromBelgium.late()).isEmpty();
    }

    @Test
    void theFastestShopOfEachCountryFixesTheFirstDeparture() {
        List<ShoppingShopDelay> shops = List.of(new ShoppingShopDelay("zara", 7, "FR"),
                new ShoppingShopDelay("amazon", 5, "FR"), new ShoppingShopDelay("bol", 3, "BE"));

        assertThat(ShoppingDepartures.fastestByCountry(shops)).containsOnly(
                org.assertj.core.api.Assertions.entry("FR", 5), org.assertj.core.api.Assertions.entry("BE", 3));
    }
}

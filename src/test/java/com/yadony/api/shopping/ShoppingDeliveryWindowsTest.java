package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.ShoppingView;
import com.yadony.api.matching.dto.ShoppingDeliveryWindow;
import com.yadony.api.matching.dto.ShoppingShopDelay;
import com.yadony.api.shopping.dto.ShoppingMerchantResponse;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Fenêtre de livraison d'une commande (C2) : début = aujourd'hui + max(min), fin = aujourd'hui + max(max) ; lot 4 : date
 * au plus tôt à la fin pour TOUTES les boutiques (un jour de tolérance au changement de jour UTC), « Autre site » sur la
 * fourchette prudente 10-25 jours. La lenteur ne sert plus qu'à l'affichage.
 */
class ShoppingDeliveryWindowsTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
    private static final ShoppingMerchantCatalog CATALOG = new ShoppingMerchantCatalog(new DefaultResourceLoader());

    private static ShoppingDeliveryWindow window(Collection<String> codes) {
        return ShoppingDeliveryWindows.window(codes, CATALOG::byCode, 10, 25, TODAY);
    }

    private static void assertRefused(Runnable call, String code) {
        assertThatThrownBy(call::run).isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode()).isEqualTo(code));
    }

    @Test
    void singleMerchant() {
        ShoppingDeliveryWindow w = window(List.of("amazon"));

        assertThat(w.min()).isEqualTo(LocalDate.of(2026, 12, 17));
        assertThat(w.max()).isEqualTo(LocalDate.of(2026, 12, 20));
        assertThat(w.slow()).isFalse();
        assertThat(w.deliveryCountry()).isEqualTo("FR");
        assertThat(w.slowestMerchantCode()).isEqualTo("amazon");
    }

    @Test
    void mixedSelectionUsesSlowest() {
        ShoppingDeliveryWindow w = window(List.of("amazon", "shein"));

        assertThat(w.min()).isEqualTo(LocalDate.of(2026, 12, 22));
        assertThat(w.max()).isEqualTo(LocalDate.of(2026, 12, 29));
        assertThat(w.slow()).isFalse();
        assertThat(w.slowestMerchantCode()).isEqualTo("shein");
    }

    /** Égalité de fin de fourchette : la boutique la plus haute dans la vitrine (zara 3 avant hm 5). */
    @Test
    void tieOnMaxUsesCatalogOrder() {
        assertThat(window(List.of("hm", "zara")).slowestMerchantCode()).isEqualTo("zara");
    }

    /** Ruling du contrôleur : « Autre site » = 10-25 jours (prudent), donc lent et date figée. */
    @Test
    void unknownMerchantUsesDefaultRange() {
        for (Collection<String> codes : List.<Collection<String>>of(List.of("autre"), List.of())) {
            ShoppingDeliveryWindow w = window(codes);

            assertThat(w.min()).isEqualTo(LocalDate.of(2026, 12, 25));
            assertThat(w.max()).isEqualTo(LocalDate.of(2027, 1, 9));
            assertThat(w.slow()).isTrue();
            assertThat(w.deliveryCountry()).isEqualTo("FR");
            assertThat(w.slowestMerchantCode()).isNull();
        }
        assertThat(ShoppingDeliveryWindows.window(null, CATALOG::byCode, 10, 25, TODAY).max())
                .isEqualTo(LocalDate.of(2027, 1, 9));
    }

    /** Une boutique inconnue dans une commande connue compte avec la fourchette « Autre site ». */
    @Test
    void unknownCodeAmongKnownCountsWithDefaultRange() {
        ShoppingDeliveryWindow w = window(List.of("amazon", "autre"));

        assertThat(w.min()).isEqualTo(LocalDate.of(2026, 12, 25));
        assertThat(w.max()).isEqualTo(LocalDate.of(2027, 1, 9));
        assertThat(w.slowestMerchantCode()).isNull();
    }

    @Test
    void slowWhenAnyMaxAtLeastFifteen() {
        ShoppingDeliveryWindow w = window(List.of("zara", "temu"));

        assertThat(w.slow()).isTrue();
        assertThat(w.max()).isEqualTo(LocalDate.of(2027, 1, 9));
        assertThat(w.slowestMerchantCode()).isEqualTo("temu");
    }

    /** Lot 4 : boutique rapide (Amazon 2-5, fin le 20/12), une date avant la fin est refusée comme pour une lente. */
    @Test
    void anyMerchantRefusesADateBeforeTheEnd() {
        ShoppingDeliveryWindow w = window(List.of("amazon"));

        assertThat(w.slow()).isFalse();
        for (LocalDate early : List.of(LocalDate.of(2026, 12, 18), LocalDate.of(2026, 12, 17), TODAY)) {
            assertThatThrownBy(() -> ShoppingDeliveryWindows.check(w, early))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo("shopping-delivery-fixed");
                        assertThat(e.getProperties()).containsEntry("deliveryDate", "2026-12-20");
                    });
        }
    }

    /** La veille de la fin passe (vue des trajets juste avant minuit UTC, proposition juste après). */
    @Test
    void anyMerchantToleratesTheDayChange() {
        ShoppingDeliveryWindow w = window(List.of("amazon"));
        assertThat(ShoppingDeliveryWindows.check(w, LocalDate.of(2026, 12, 19))).isEqualTo(LocalDate.of(2026, 12, 19));

        ShoppingDeliveryWindow yesterday = window(List.of("amazon"));
        ShoppingDeliveryWindow afterMidnight = ShoppingDeliveryWindows.window(List.of("amazon"), CATALOG::byCode, 10,
                25, TODAY.plusDays(1));
        assertThat(ShoppingDeliveryWindows.check(afterMidnight, yesterday.max())).isEqualTo(yesterday.max());
        assertRefused(() -> ShoppingDeliveryWindows.check(afterMidnight, yesterday.max().minusDays(1)),
                "shopping-delivery-fixed");
    }

    @Test
    void endAndLaterAreAccepted() {
        ShoppingDeliveryWindow w = window(List.of("amazon"));

        assertThat(ShoppingDeliveryWindows.check(w, LocalDate.of(2026, 12, 20))).isEqualTo(LocalDate.of(2026, 12, 20));
        assertThat(ShoppingDeliveryWindows.check(w, LocalDate.of(2026, 12, 28))).isEqualTo(LocalDate.of(2026, 12, 28));
    }

    @Test
    void slowMerchantRefusesEarlierDate() {
        ShoppingDeliveryWindow w = window(List.of("aliexpress"));

        assertThat(w.max()).isEqualTo(LocalDate.of(2027, 1, 19));
        assertRefused(() -> ShoppingDeliveryWindows.check(w, w.max().minusDays(2)), "shopping-delivery-fixed");
        assertThat(ShoppingDeliveryWindows.check(w, w.max())).isEqualTo(w.max());
    }

    /** Boutique lente : égale ou plus tardive que la date fixe → acceptée (plus tard est sûr), jamais un 422. */
    @Test
    void slowMerchantAcceptsEqualOrLaterDate() {
        ShoppingDeliveryWindow w = window(List.of("temu"));

        assertThat(ShoppingDeliveryWindows.check(w, w.max())).isEqualTo(w.max());
        assertThat(ShoppingDeliveryWindows.check(w, w.max().plusDays(1))).isEqualTo(w.max().plusDays(1));
        assertThat(ShoppingDeliveryWindows.check(w, w.max().plusDays(30))).isEqualTo(w.max().plusDays(30));
    }

    /**
     * Passage de minuit UTC : fenêtre vue la veille (J), proposition envoyée à J+1. La date fixe d'hier (fin à J+25)
     * est un jour avant la nouvelle fin (J+26) : acceptée ; deux jours avant : refusée.
     */
    @Test
    void slowMerchantToleratesDayChange() {
        ShoppingDeliveryWindow yesterday = window(List.of("temu"));
        ShoppingDeliveryWindow afterMidnight = ShoppingDeliveryWindows.window(List.of("temu"), CATALOG::byCode, 10, 25,
                TODAY.plusDays(1));

        assertThat(afterMidnight.max()).isEqualTo(yesterday.max().plusDays(1));
        assertThat(ShoppingDeliveryWindows.check(afterMidnight, yesterday.max())).isEqualTo(yesterday.max());
        assertRefused(() -> ShoppingDeliveryWindows.check(afterMidnight, yesterday.max().minusDays(1)),
                "shopping-delivery-fixed");
    }

    /** Boutique lente, date sous le plancher : « date fixe » (contrôlé avant « trop tôt »), jamais « plus lointaine ». */
    @Test
    void slowMerchantBelowFloorAnswersFixedNotTooEarly() {
        ShoppingDeliveryWindow w = window(List.of("temu"));

        assertThat(w.slow()).isTrue();
        assertRefused(() -> ShoppingDeliveryWindows.check(w, w.min().minusDays(1)), "shopping-delivery-fixed");
        assertRefused(() -> ShoppingDeliveryWindows.check(w, TODAY), "shopping-delivery-fixed");
    }

    /** Seuil de lenteur (affichage) : fin à 14 jours = non lente, à 15 jours = lente ; même règle de date pour les deux. */
    @Test
    void slowThresholdIsFifteenDays() {
        ShoppingDeliveryWindow fourteen = ShoppingDeliveryWindows.window(List.of("autre"), CATALOG::byCode, 7, 14, TODAY);
        ShoppingDeliveryWindow fifteen = ShoppingDeliveryWindows.window(List.of("autre"), CATALOG::byCode, 7, 15, TODAY);

        assertThat(ShoppingMerchantCatalog.SLOW_DELIVERY_DAYS).isEqualTo(15);
        assertThat(fourteen.slow()).isFalse();
        assertThat(ShoppingDeliveryWindows.check(fourteen, fourteen.max().minusDays(1)))
                .isEqualTo(fourteen.max().minusDays(1));
        assertRefused(() -> ShoppingDeliveryWindows.check(fourteen, fourteen.max().minusDays(2)),
                "shopping-delivery-fixed");
        assertThat(fifteen.slow()).isTrue();
        assertRefused(() -> ShoppingDeliveryWindows.check(fifteen, fifteen.max().minusDays(2)),
                "shopping-delivery-fixed");
        assertRefused(() -> ShoppingDeliveryWindows.check(fifteen, fifteen.min().minusDays(1)),
                "shopping-delivery-fixed");
    }

    /** L'adaptateur du port délègue, avec la fourchette « Autre site » des réglages. */
    @Test
    void gateAdapterDelegatesWithConfiguredUnknownRange() {
        ShoppingGateAdapter gate = new ShoppingGateAdapter(new ShoppingProperties(true, 2, 60, 30, 7, 14, true, true),
                null, null, null, CATALOG, uid -> true);

        ShoppingDeliveryWindow unknown = gate.deliveryWindow(List.of("autre"), TODAY);
        assertThat(unknown.min()).isEqualTo(LocalDate.of(2026, 12, 22));
        assertThat(unknown.max()).isEqualTo(LocalDate.of(2026, 12, 29));
        assertThat(unknown.slow()).isFalse();
        assertThat(gate.deliveryWindow(List.of("temu"), TODAY).slowestMerchantCode()).isEqualTo("temu");
        assertThat(gate.checkDeliveryDate(unknown, null)).isEqualTo(unknown.max());
        assertRefused(() -> gate.checkDeliveryDate(unknown, TODAY), "shopping-delivery-fixed");
        assertRefused(() -> gate.checkDeliveryDate(unknown, unknown.min()), "shopping-delivery-fixed");
        // la veille de la fin : tolérance du changement de jour
        assertThat(gate.checkDeliveryDate(unknown, unknown.max().minusDays(1))).isEqualTo(unknown.max().minusDays(1));
    }

    // ── Dernier jour pour commander (lot 4) ──────────────────────────────────

    private static ShoppingView view(String merchantCode, String... itemCodes) {
        List<ShoppingView.ItemView> items = java.util.Arrays.stream(itemCodes)
                .map(code -> new ShoppingView.ItemView(java.util.UUID.randomUUID(), 0, "Article", null, null, null,
                        null, code))
                .toList();
        return new ShoppingView("REQUESTED", merchantCode, "Boutique", TODAY, false, null, List.of(), null, null, null,
                false, null, null, items);
    }

    /** Exemple de la spec : départ le 5 janvier, 2 jours de marge, Zara 7 jours, donc le 27 décembre. */
    @Test
    void orderBeforeIsTheDepartureMinusTheMarginMinusTheShopDelay() {
        ShoppingGateAdapter gate = new ShoppingGateAdapter(new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true),
                null, null, null, CATALOG, uid -> true);
        LocalDate departure = LocalDate.of(2027, 1, 5);

        assertThat(gate.orderBefore(view("zara"), departure)).isEqualTo(LocalDate.of(2026, 12, 27));
        assertThat(gate.orderBefore(view("zara", null, null), departure)).as("articles d'un ancien build")
                .isEqualTo(LocalDate.of(2026, 12, 27));
        assertThat(gate.orderBefore(view("zara", "zara", "temu"), departure)).as("la plus lente décide")
                .isEqualTo(departure.minusDays(2 + 25));
        assertThat(gate.orderBefore(view("zara", "zara", null), departure)).as("article d'un autre site")
                .isEqualTo(departure.minusDays(2 + 25));
        assertThat(gate.orderBefore(view(null), departure)).as("autre site").isEqualTo(departure.minusDays(27));
        assertThat(gate.orderBefore(view("zara"), null)).isNull();
        assertThat(gate.orderBefore(null, departure)).isNull();
    }

    @Test
    void nullRequestedGivesEnd() {
        ShoppingDeliveryWindow w = window(List.of("amazon"));

        assertThat(ShoppingDeliveryWindows.check(w, null)).isEqualTo(w.max());
    }

    /** Dates limites de l'accueil : chaque boutique active avec sa fin de fourchette, puis « Autre site ». */
    @Test
    void shopDelaysFollowTheCatalogThenOtherSite() {
        ShoppingGateAdapter gate = new ShoppingGateAdapter(new ShoppingProperties(true, 2, 60, 30, 7, 14, true, true),
                null, null, null, CATALOG, uid -> true);

        List<ShoppingShopDelay> delays = gate.shopDelays();

        assertThat(delays).hasSize(CATALOG.active().size() + 1);
        assertThat(delays).contains(new ShoppingShopDelay("zara", 7, "FR"), new ShoppingShopDelay("shein", 14, "FR"));
        assertThat(delays.getLast()).isEqualTo(new ShoppingShopDelay("other", 14, "FR"));
    }

    @Test
    void aShopWithoutRangeCountsAsOtherSite() {
        ShoppingMerchantResponse unknown = new ShoppingMerchantResponse("neuve", "Neuve", "https://neuve.fr/",
                List.of("fashion"), null, null, null, "BE", 1);

        assertThat(ShoppingDeliveryWindows.shopDelays(List.of(unknown), 25)).containsExactly(
                new ShoppingShopDelay("neuve", 25, "FR"), new ShoppingShopDelay("other", 25, "FR"));
    }
}

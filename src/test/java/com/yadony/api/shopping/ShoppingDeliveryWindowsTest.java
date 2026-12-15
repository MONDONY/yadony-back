package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.ShoppingDeliveryWindow;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Fenêtre de livraison d'une commande (C2) : plancher = aujourd'hui + max(min), fin = aujourd'hui + max(max), date
 * figée à la fin dès qu'une boutique est lente, « Autre site » sur la fourchette prudente 10-25 jours.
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

    @Test
    void requestedBelowFloorRefused() {
        ShoppingDeliveryWindow w = window(List.of("amazon"));

        assertRefused(() -> ShoppingDeliveryWindows.check(w, LocalDate.of(2026, 12, 16)),
                "shopping-delivery-too-early");
        assertThat(ShoppingDeliveryWindows.check(w, LocalDate.of(2026, 12, 17))).isEqualTo(LocalDate.of(2026, 12, 17));
        assertThat(ShoppingDeliveryWindows.check(w, LocalDate.of(2026, 12, 19))).isEqualTo(LocalDate.of(2026, 12, 19));
        // plus tard que la fin : sûr, accepté
        assertThat(ShoppingDeliveryWindows.check(w, LocalDate.of(2027, 1, 5))).isEqualTo(LocalDate.of(2027, 1, 5));
    }

    @Test
    void slowMerchantRefusesEarlierDate() {
        ShoppingDeliveryWindow w = window(List.of("aliexpress"));

        assertThat(w.max()).isEqualTo(LocalDate.of(2027, 1, 19));
        assertRefused(() -> ShoppingDeliveryWindows.check(w, w.max().minusDays(1)), "shopping-delivery-fixed");
        assertThat(ShoppingDeliveryWindows.check(w, w.max())).isEqualTo(w.max());
    }

    /** Boutique lente, date sous le plancher : « date fixe » (contrôlé avant « trop tôt »), jamais « plus lointaine ». */
    @Test
    void slowMerchantBelowFloorAnswersFixedNotTooEarly() {
        ShoppingDeliveryWindow w = window(List.of("temu"));

        assertThat(w.slow()).isTrue();
        assertRefused(() -> ShoppingDeliveryWindows.check(w, w.min().minusDays(1)), "shopping-delivery-fixed");
        assertRefused(() -> ShoppingDeliveryWindows.check(w, TODAY), "shopping-delivery-fixed");
        // après la fin aussi : la date d'une boutique lente est figée
        assertRefused(() -> ShoppingDeliveryWindows.check(w, w.max().plusDays(1)), "shopping-delivery-fixed");
    }

    /** Seuil de lenteur : fin de fourchette à 14 jours = non lente, à 15 jours = lente. */
    @Test
    void slowThresholdIsFifteenDays() {
        ShoppingDeliveryWindow fourteen = ShoppingDeliveryWindows.window(List.of("autre"), CATALOG::byCode, 7, 14, TODAY);
        ShoppingDeliveryWindow fifteen = ShoppingDeliveryWindows.window(List.of("autre"), CATALOG::byCode, 7, 15, TODAY);

        assertThat(ShoppingMerchantCatalog.SLOW_DELIVERY_DAYS).isEqualTo(15);
        assertThat(fourteen.slow()).isFalse();
        assertThat(ShoppingDeliveryWindows.check(fourteen, fourteen.max().minusDays(1)))
                .isEqualTo(fourteen.max().minusDays(1));
        assertThat(fifteen.slow()).isTrue();
        assertRefused(() -> ShoppingDeliveryWindows.check(fifteen, fifteen.max().minusDays(1)),
                "shopping-delivery-fixed");
        assertRefused(() -> ShoppingDeliveryWindows.check(fifteen, fifteen.min().minusDays(1)),
                "shopping-delivery-fixed");
    }

    /** L'adaptateur du port délègue, avec la fourchette « Autre site » des réglages. */
    @Test
    void gateAdapterDelegatesWithConfiguredUnknownRange() {
        ShoppingGateAdapter gate = new ShoppingGateAdapter(new ShoppingProperties(true, 2, 60, 30, 7, 14, true),
                null, null, null, CATALOG);

        ShoppingDeliveryWindow unknown = gate.deliveryWindow(List.of("autre"), TODAY);
        assertThat(unknown.min()).isEqualTo(LocalDate.of(2026, 12, 22));
        assertThat(unknown.max()).isEqualTo(LocalDate.of(2026, 12, 29));
        assertThat(unknown.slow()).isFalse();
        assertThat(gate.deliveryWindow(List.of("temu"), TODAY).slowestMerchantCode()).isEqualTo("temu");
        assertThat(gate.checkDeliveryDate(unknown, null)).isEqualTo(unknown.max());
        assertRefused(() -> gate.checkDeliveryDate(unknown, TODAY), "shopping-delivery-too-early");
    }

    @Test
    void nullRequestedGivesEnd() {
        ShoppingDeliveryWindow w = window(List.of("amazon"));

        assertThat(ShoppingDeliveryWindows.check(w, null)).isEqualTo(w.max());
    }
}

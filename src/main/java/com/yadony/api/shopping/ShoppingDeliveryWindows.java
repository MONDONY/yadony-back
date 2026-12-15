package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.ShoppingDeliveryWindow;
import com.yadony.api.shopping.dto.ShoppingMerchantResponse;
import org.springframework.http.HttpStatus;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Fenêtre de livraison d'une commande en ligne chez le voyageur (règle C2 du lot 3), logique pure : la boutique la plus
 * lente fixe tout. {@code plancher = aujourd'hui + max(deliveryDaysMin)}, {@code fin = aujourd'hui + max(deliveryDaysMax)},
 * lente si une fin de fourchette atteint {@link ShoppingMerchantCatalog#SLOW_DELIVERY_DAYS}. Un code hors vitrine (ou
 * une boutique sans fourchette, ou aucun code) compte avec la fourchette « Autre site » des réglages.
 */
final class ShoppingDeliveryWindows {

    static final String DEFAULT_COUNTRY = "FR";

    private ShoppingDeliveryWindows() {
    }

    /** Une boutique de la commande, avec sa fourchette effective ; {@code merchant} nul = « Autre site ». */
    private record Entry(ShoppingMerchantResponse merchant, int min, int max) {
    }

    static ShoppingDeliveryWindow window(Collection<String> merchantCodes,
                                         Function<String, Optional<ShoppingMerchantResponse>> lookup,
                                         int unknownDaysMin, int unknownDaysMax, LocalDate today) {
        List<Entry> entries = new ArrayList<>();
        if (merchantCodes != null) {
            for (String code : merchantCodes) {
                ShoppingMerchantResponse merchant = lookup.apply(code).orElse(null);
                if (merchant != null && merchant.deliveryDaysMax() != null) {
                    entries.add(new Entry(merchant, merchant.deliveryDaysMin(), merchant.deliveryDaysMax()));
                } else {
                    entries.add(new Entry(null, unknownDaysMin, unknownDaysMax));
                }
            }
        }
        if (entries.isEmpty()) {
            entries.add(new Entry(null, unknownDaysMin, unknownDaysMax));
        }
        int min = entries.stream().mapToInt(Entry::min).max().orElseThrow();
        int max = entries.stream().mapToInt(Entry::max).max().orElseThrow();
        // Plus grande fin de fourchette ; à égalité, la boutique la plus haute dans la vitrine, « Autre site » en dernier.
        Entry slowest = entries.stream()
                .filter(e -> e.max() == max)
                .min(Comparator.comparingInt(e -> e.merchant() == null ? Integer.MAX_VALUE : e.merchant().order()))
                .orElseThrow();
        boolean slow = max >= ShoppingMerchantCatalog.SLOW_DELIVERY_DAYS;
        String country = slowest.merchant() == null || slowest.merchant().deliveryCountry() == null
                ? DEFAULT_COUNTRY : slowest.merchant().deliveryCountry();
        String slowestCode = slowest.merchant() == null ? null : slowest.merchant().code();
        return new ShoppingDeliveryWindow(today.plusDays(min), today.plusDays(max), slow, country, slowestCode);
    }

    /**
     * Tolérance du changement de jour UTC : l'app calcule la fenêtre (vue des trajets) à J, l'expéditeur envoie sa
     * proposition juste après minuit, le back recalcule à J+1. La date de la veille, décalée d'un jour, doit passer :
     * le contrôle « livraison + marge ≤ départ » protège le trajet quoi qu'il arrive.
     */
    static final int DAY_CHANGE_GRACE_DAYS = 1;

    /**
     * Date de livraison retenue pour une date demandée : nulle → fin de fourchette ; boutique lente et date ANTÉRIEURE
     * à la fin (moins la tolérance du changement de jour) → 422 {@code shopping-delivery-fixed}, contrôlé EN PREMIER
     * (sous le plancher d'une boutique lente, le seul conseil juste est « cette date ou plus tard », pas le plancher) ;
     * avant le plancher (moins la même tolérance) → 422 {@code shopping-delivery-too-early} ; égale ou plus tardive →
     * acceptée telle quelle (plus tard est sûr).
     */
    static LocalDate check(ShoppingDeliveryWindow window, LocalDate requested) {
        if (requested == null) {
            return window.max();
        }
        if (window.slow() && requested.isBefore(window.max().minusDays(DAY_CHANGE_GRACE_DAYS))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-delivery-fixed",
                    "problem.shopping-delivery-fixed",
                    Map.of("deliveryDate", window.max().toString()), window.max().toString());
        }
        if (requested.isBefore(window.min().minusDays(DAY_CHANGE_GRACE_DAYS))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-delivery-too-early",
                    "problem.shopping-delivery-too-early",
                    Map.of("earliestDeliveryDate", window.min().toString()), window.min().toString());
        }
        return requested;
    }
}

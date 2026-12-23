package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.ShoppingGate;
import com.yadony.api.matching.dto.ShoppingDeliveryWindow;
import com.yadony.api.matching.dto.ShoppingShopDelay;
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
 * Fenêtre de livraison d'une commande en ligne chez le voyageur (règle C2 du lot 3, fin du délai retenue pour toutes
 * les boutiques au lot 4), logique pure : la boutique la plus lente fixe tout.
 * {@code début = aujourd'hui + max(deliveryDaysMin)} (affiché), {@code fin = aujourd'hui + max(deliveryDaysMax)},
 * lente si une fin de fourchette atteint {@link ShoppingMerchantCatalog#SLOW_DELIVERY_DAYS}. Un code hors vitrine (ou
 * une boutique sans fourchette, ou aucun code) compte avec la fourchette « Autre site » des réglages.
 */
final class ShoppingDeliveryWindows {

    static final String DEFAULT_COUNTRY = ShoppingGate.DEFAULT_DEPARTURE_COUNTRY;

    /** Code d'un site hors vitrine (« Autre site »), le même que dans l'app. */
    static final String OTHER_SITE_CODE = "other";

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
     * Délai maximum de chaque boutique, dans l'ordre reçu, puis « Autre site ». Une boutique sans fourchette compte comme
     * « Autre site », comme dans {@link #window}.
     */
    static List<ShoppingShopDelay> shopDelays(List<ShoppingMerchantResponse> merchants, int unknownDaysMax) {
        List<ShoppingShopDelay> delays = new ArrayList<>();
        for (ShoppingMerchantResponse merchant : merchants) {
            boolean known = merchant.deliveryDaysMax() != null;
            delays.add(new ShoppingShopDelay(merchant.code(), known ? merchant.deliveryDaysMax() : unknownDaysMax,
                    known && merchant.deliveryCountry() != null ? merchant.deliveryCountry() : DEFAULT_COUNTRY));
        }
        delays.add(new ShoppingShopDelay(OTHER_SITE_CODE, unknownDaysMax, DEFAULT_COUNTRY));
        return List.copyOf(delays);
    }

    /**
     * Tolérance du changement de jour UTC : l'app calcule la fenêtre (vue des trajets) à J, l'expéditeur envoie sa
     * proposition juste après minuit, le back recalcule à J+1. La date de la veille, décalée d'un jour, doit passer :
     * le contrôle « livraison + marge ≤ départ » protège le trajet quoi qu'il arrive.
     */
    static final int DAY_CHANGE_GRACE_DAYS = 1;

    /**
     * Date de livraison retenue pour une date demandée (lot 4 : la fin du délai pour TOUTES les boutiques) : nulle →
     * fin de fourchette ; antérieure à la fin (moins la tolérance du changement de jour) → 422
     * {@code shopping-delivery-fixed} (propriété {@code deliveryDate} = la fin), quelle que soit la boutique ; égale ou
     * plus tardive → acceptée telle quelle (plus tard est sûr). Personne ne connaît la date réelle : c'est la boutique
     * qui livre, et une date plus courte ferait manquer l'avion à l'achat (vue restée ouverte plusieurs jours). La
     * lenteur ({@code slow}) ne sert plus qu'à l'affichage ; l'ancien refus « trop tôt » (sous le début de fourchette)
     * n'existe plus.
     */
    static LocalDate check(ShoppingDeliveryWindow window, LocalDate requested) {
        if (requested == null) {
            return window.max();
        }
        if (requested.isBefore(window.max().minusDays(DAY_CHANGE_GRACE_DAYS))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-delivery-fixed",
                    "problem.shopping-delivery-fixed",
                    Map.of("deliveryDate", window.max().toString()), window.max().toString());
        }
        return requested;
    }
}

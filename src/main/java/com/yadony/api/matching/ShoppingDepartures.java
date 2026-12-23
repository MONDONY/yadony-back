package com.yadony.api.matching;

import com.yadony.api.matching.dto.ShoppingDeparturesResponse.Shop;
import com.yadony.api.matching.dto.ShoppingShopDelay;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Date limite de commande de chaque boutique pour un départ, logique pure : {@code départ - marge - délai maximum}.
 * C'est le contrôle de la création ({@code ShoppingGate#validateCreation} : livraison au plus tard + marge ≤ départ) lu
 * dans l'autre sens : une demande envoyée au plus tard ce jour-là n'est pas refusée pour sa date.
 */
final class ShoppingDepartures {

    private ShoppingDepartures() {
    }

    /** Boutiques d'un départ : à temps avec leur dernier jour, puis en retard, dans l'ordre reçu. */
    record Deadlines(List<Shop> onTime, List<String> late) {
    }

    /** Une boutique qui ne livre pas dans {@code departureCountry} n'est ni à temps ni en retard : elle est absente. */
    static Deadlines deadlines(List<ShoppingShopDelay> shops, String departureCountry, LocalDate departure,
                               int minDaysBeforeDeparture, LocalDate today) {
        List<Shop> onTime = new ArrayList<>();
        List<String> late = new ArrayList<>();
        for (ShoppingShopDelay shop : shops) {
            if (!shop.deliveryCountry().equalsIgnoreCase(departureCountry)) {
                continue;
            }
            LocalDate orderBefore = departure.minusDays((long) minDaysBeforeDeparture + shop.maxDays());
            if (orderBefore.isBefore(today)) {
                late.add(shop.merchantCode());
            } else {
                onTime.add(new Shop(shop.merchantCode(), orderBefore));
            }
        }
        return new Deadlines(List.copyOf(onTime), List.copyOf(late));
    }

    /** Délai de la boutique la plus rapide de chaque pays : un départ plus proche n'en a aucune à temps. */
    static Map<String, Integer> fastestByCountry(List<ShoppingShopDelay> shops) {
        Map<String, Integer> fastest = new TreeMap<>();
        shops.forEach(shop -> fastest.merge(shop.deliveryCountry().toUpperCase(Locale.ROOT), shop.maxDays(), Math::min));
        return fastest;
    }
}

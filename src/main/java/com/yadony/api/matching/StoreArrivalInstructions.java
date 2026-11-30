package com.yadony.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.yadony.api.company.dto.StoreView;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Instructions de retrait par défaut d'un trajet avec magasin d'arrivée (spec §6, passage 3) :
 * « {nom}, {adresse}. {horaires du jour} ». Écrites une fois dans {@code announcements.arrival_instructions}, champ
 * libre partagé par tous les lecteurs : en français, comme le texte qu'écrirait le voyageur. Le jour est celui du
 * magasin (son fuseau), lu dans la vue du magasin ({@code StoreService#view}) ; jamais d'heure UTC.
 */
final class StoreArrivalInstructions {

    private StoreArrivalInstructions() {
    }

    static String of(StoreView store, Instant now) {
        return store.name() + ", " + store.addressLabel() + ". " + todayHours(store, now);
    }

    private static String todayHours(StoreView store, Instant now) {
        DayOfWeek today;
        try {
            today = now.atZone(ZoneId.of(store.timezone())).getDayOfWeek();
        } catch (DateTimeException | NullPointerException e) {
            return "";
        }
        JsonNode ranges = store.openingHours() != null
                ? store.openingHours().get(today.name().toLowerCase(Locale.ROOT)) : null;
        List<String> parts = new ArrayList<>();
        if (ranges != null && ranges.isArray()) {
            for (JsonNode range : ranges) {
                parts.add("de " + range.path("open").asText() + " à " + range.path("close").asText());
            }
        }
        if (parts.isEmpty()) {
            return "Fermé aujourd'hui.";
        }
        String joined = parts.size() == 1 ? parts.get(0)
                : String.join(", ", parts.subList(0, parts.size() - 1)) + " et " + parts.get(parts.size() - 1);
        return "Ouvert aujourd'hui " + joined + ".";
    }
}

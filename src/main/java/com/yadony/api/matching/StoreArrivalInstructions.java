package com.yadony.api.matching;

import com.yadony.api.company.dto.StoreView;

/**
 * Instructions de retrait par défaut d'un trajet avec magasin d'arrivée (spec §6, passage 3) : « {nom}, {adresse}. ».
 * Écrites une fois dans {@code announcements.arrival_instructions}, champ libre partagé par tous les lecteurs. Les
 * horaires n'y sont jamais figés (ils changeraient le lendemain) : la vue du magasin d'arrivée les sert vivants
 * ({@code openNow}, {@code nextChange}).
 */
final class StoreArrivalInstructions {

    private StoreArrivalInstructions() {
    }

    static String of(StoreView store) {
        return store.name() + ", " + store.addressLabel() + ".";
    }
}

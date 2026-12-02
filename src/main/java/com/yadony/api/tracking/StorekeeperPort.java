package com.yadony.api.tracking;

import com.yadony.api.matching.AnnouncementEntity;

import java.util.List;
import java.util.UUID;

/**
 * Règles des magasins vues depuis {@code tracking/} : drapeau, magasins d'un trajet, liens de magasinier. Implémenté
 * dans {@code company/} ({@code StoreRules}), seule règle « magasinier de ce magasin », lue aussi par la liste des
 * colis du magasin. Même découpage que {@code matching/TripStorePort}.
 */
public interface StorekeeperPort {

    /** Drapeau {@code yadony.company.stores.enabled}. */
    boolean storesEnabled();

    /**
     * Règles du magasin de départ (spec §6, points tranchés 2 et 5) : drapeau allumé ET magasin de départ sur le
     * trajet ; sinon, règles d'avant.
     */
    boolean usesDepartureStore(AnnouncementEntity trip);

    /** Règles du magasin d'arrivée (spec §6, passage 3) : drapeau allumé ET magasin d'arrivée sur le trajet. */
    boolean usesArrivalStore(AnnouncementEntity trip);

    /**
     * Magasins où cette personne est magasinier : liens ACCEPTED de rôle STOREKEEPER dont le magasin est ACTIVE et
     * appartient à la société du lien ; vide drapeau éteint. Le KYC n'est pas regardé ici (chaque geste le vérifie).
     */
    List<KeeperStore> keeperStores(UUID memberId);

    /** Lien de magasinier cohérent : le magasin {@code storeId} appartient à la société {@code companyId}. */
    record KeeperStore(UUID companyId, UUID storeId) {}
}

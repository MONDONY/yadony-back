package com.yadony.api.matching;

import com.yadony.api.company.dto.StoreView;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Magasins d'un trajet de société, vus depuis {@code matching/} : le choix d'un magasin à la création ou à la
 * modification, et ce que montrent la fiche du trajet et la fiche colis. Implémenté dans {@code company/}
 * ({@code StoreViews}), même découpage que {@link TripCarrierPort}.
 */
public interface TripStorePort {

    /** Aucun magasin (port absent, tests construits à la main) : identifiants ignorés, réponses sans magasin. */
    TripStorePort NONE = new TripStorePort() {
        @Override
        public boolean enabled() {
            return false;
        }

        @Override
        public StoreAddress claim(UUID companyId, UUID storeId) {
            throw new IllegalStateException("Magasins indisponibles");
        }

        @Override
        public StoreView view(UUID storeId, boolean withPhone) {
            return null;
        }
    };

    /** Drapeau {@code yadony.company.stores.enabled} : éteint, les identifiants de magasin sont ignorés sans erreur. */
    boolean enabled();

    /**
     * Le magasin choisi pour un trajet de {@code companyId} : 403 {@code stores-company-only} si le créateur n'est
     * pas une société, 404 {@code store-not-found} si le magasin n'est pas un magasin ACTIVE de cette société. Prend
     * le verrou de la ligne société, le même que l'archivage d'un magasin : l'un des deux attend l'autre.
     */
    StoreAddress claim(UUID companyId, UUID storeId);

    /**
     * Le magasin tel qu'on le montre (horaires, ouvert ou fermé), téléphone seulement si {@code withPhone} ;
     * {@code null} sans magasin, drapeau éteint ou magasin introuvable.
     */
    StoreView view(UUID storeId, boolean withPhone);

    /** Adresse et coordonnées du magasin, copiées dans le trajet au choix. */
    record StoreAddress(UUID id, String addressLabel, BigDecimal lat, BigDecimal lng) {}
}

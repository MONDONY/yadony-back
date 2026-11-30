package com.yadony.api.auth;

import com.yadony.api.company.dto.PublicStoreView;

import java.util.List;
import java.util.UUID;

/**
 * Magasins montrés sur le profil public d'une société (section « Magasins »). Implémenté dans {@code company/}
 * ({@code StoreViews}) ; liste vide pour un compte qui n'est pas une société ou drapeau éteint. Jamais de téléphone.
 */
public interface PublicStoresPort {

    /** Aucun magasin (port absent). */
    PublicStoresPort NONE = userId -> List.of();

    List<PublicStoreView> forProfile(UUID userId);
}

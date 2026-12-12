package com.yadony.api.shopping;

import com.yadony.api.common.media.MediaKeyReferenceSource;
import com.yadony.api.common.media.MediaKeys;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Fichiers des colis d'achat en ligne pour le rapprochement R2 ↔ base : photos de réception
 * ({@code shopping_parcels.received_photo_keys}) et du carton arrivé après l'annulation ({@code stray_photo_keys}), sous
 * {@code tracking/}, captures de commande ({@code shopping_orders.capture_key}) et capture du panier
 * ({@code shopping_parcels.cart_capture_key}), sous {@code bids/}. Lignes supprimées logiquement comprises ; les fichiers
 * déjà purgés ne sont plus revendiqués.
 */
@Component
public class ShoppingPhotoReferenceSource implements MediaKeyReferenceSource {

    static final String RECEPTION_PREFIX = "tracking/";
    static final String CAPTURE_PREFIX = "bids/";

    private final ShoppingParcelRepository parcels;
    private final ShoppingOrderRepository orders;

    public ShoppingPhotoReferenceSource(ShoppingParcelRepository parcels, ShoppingOrderRepository orders) {
        this.parcels = parcels;
        this.orders = orders;
    }

    @Override
    public Set<String> prefixes() {
        return Set.of(RECEPTION_PREFIX, CAPTURE_PREFIX);
    }

    @Override
    public Set<String> referencedKeys(String prefix) {
        List<String> raw = new ArrayList<>(orders.findCaptureKeysUnderIncludingDeleted(prefix));
        raw.addAll(parcels.findCartCaptureKeysUnderIncludingDeleted(prefix));
        for (String list : parcels.findReceivedPhotoKeyListsIncludingDeleted()) {
            for (String key : list.split(",")) {
                raw.add(key.trim());
            }
        }
        for (String list : parcels.findStrayPhotoKeyListsIncludingDeleted()) {
            for (String key : list.split(",")) {
                raw.add(key.trim());
            }
        }
        return MediaKeys.keysUnder(prefix, raw);
    }
}

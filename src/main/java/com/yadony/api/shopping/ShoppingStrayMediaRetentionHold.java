package com.yadony.api.shopping;

import com.yadony.api.common.MessagingMediaRetentionHold;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.UUID;

/**
 * Carton orphelin signalé (déclaré par le voyageur ou signalé à la fin du colis) : tant que court le délai de retrait
 * ({@code yadony.shopping.stray-pickup-days} jours après {@code stray_arrival_at}), toutes les photos du colis sont des
 * preuves de l'objet resté chez le voyageur, et le support peut en avoir besoin pour trancher. Comme un litige ou un
 * signalement ouvert, cette retenue empêche chaque participant de la purge de les effacer : photos de suivi (dont la
 * photo DEPART, qui est aussi la première photo de la réception), photos de la fiche achat en ligne, messagerie.
 */
@Component
public class ShoppingStrayMediaRetentionHold implements MessagingMediaRetentionHold {

    private final ShoppingParcelRepository parcels;
    private final ShoppingProperties properties;

    public ShoppingStrayMediaRetentionHold(ShoppingParcelRepository parcels, ShoppingProperties properties) {
        this.parcels = parcels;
        this.properties = properties;
    }

    @Override
    public boolean holds(UUID bidId, Collection<UUID> conversationIds) {
        if (bidId == null) {
            return false;
        }
        LocalDateTime windowStart = LocalDateTime.now(ZoneOffset.UTC).minusDays(properties.strayPickupDays());
        return parcels.existsByBidIdAndStrayArrivalAtAfter(bidId, windowStart);
    }
}

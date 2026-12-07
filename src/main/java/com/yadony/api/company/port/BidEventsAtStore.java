package com.yadony.api.company.port;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Les étapes du suivi des colis Yadony faites à un magasin, pour le journal du jour du guichet : lecture seule.
 * Implémenté dans {@code tracking/} ({@code BidEventsAtStoreAdapter}), qui possède {@code tracking_events} et son
 * {@code store_id} (le magasin où le geste a eu lieu).
 */
public interface BidEventsAtStore {

    /** Une étape : {@code step} est le type d'étape ({@code DEPART}, {@code TRANSIT}, {@code STORE_ARRIVAL}, {@code ARRIVEE}). */
    record BidEventLine(Instant at, UUID bidId, String trackingNumber, String step, UUID actorId) {}

    /** Étapes faites à ce magasin entre {@code from} (inclus) et {@code to} (exclu), plus récentes d'abord, 500 au plus. */
    List<BidEventLine> eventsAtStore(UUID storeId, Instant from, Instant to);
}

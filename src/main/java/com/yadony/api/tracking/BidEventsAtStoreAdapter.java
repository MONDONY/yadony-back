package com.yadony.api.tracking;

import com.yadony.api.company.port.BidEventsAtStore;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Les étapes du suivi faites à un magasin ({@link BidEventsAtStore}, défini dans {@code company/}) : lecture seule de
 * {@code tracking_events}, par le {@code store_id} que chaque geste y a laissé (celui du magasin du magasinier, sinon
 * celui du côté du trajet). Une étape sans magasin n'est jamais rendue.
 */
@Component
public class BidEventsAtStoreAdapter implements BidEventsAtStore {

    /** Lignes lues au plus : le journal d'un jour n'en garde pas davantage. */
    static final int MAX_ROWS = 500;

    private final TrackingEventRepository events;

    BidEventsAtStoreAdapter(TrackingEventRepository events) {
        this.events = events;
    }

    @Override
    @Transactional(readOnly = true)
    public List<BidEventLine> eventsAtStore(UUID storeId, Instant from, Instant to) {
        if (storeId == null) {
            return List.of();
        }
        return events.findStoreJournal(storeId, LocalDateTime.ofInstant(from, ZoneOffset.UTC),
                        LocalDateTime.ofInstant(to, ZoneOffset.UTC), PageRequest.of(0, MAX_ROWS)).stream()
                .map(r -> new BidEventLine(r.getScannedAt().toInstant(ZoneOffset.UTC), r.getBidId(),
                        r.getTrackingNumber(), r.getStep().name(), r.getActorId()))
                .toList();
    }
}

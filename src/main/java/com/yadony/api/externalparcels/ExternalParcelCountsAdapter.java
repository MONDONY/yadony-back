package com.yadony.api.externalparcels;

import com.yadony.api.matching.port.ExternalParcelCounts;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Compteurs des colis hors Yadony d'un trajet ({@link ExternalParcelCounts}, défini dans {@code matching}) : les colis
 * ni annulés ni rendus à l'expéditeur. Le plafond par trajet ({@code maxPerTrip}) borne la liste lue : les kilos sont
 * sommés ici plutôt que par une agrégation SQL, sans risque de type selon la base.
 */
@Component
public class ExternalParcelCountsAdapter implements ExternalParcelCounts {

    /** Colis qui ne comptent plus sur le trajet : annulé avant le départ, rendu à l'expéditeur. */
    static final List<ExternalParcelStatus> NOT_COUNTED = List.of(ExternalParcelStatus.CANCELLED,
            ExternalParcelStatus.RETURNED);

    private final ExternalParcelRepository parcels;
    private final ExternalParcelsProperties properties;

    ExternalParcelCountsAdapter(ExternalParcelRepository parcels, ExternalParcelsProperties properties) {
        this.parcels = parcels;
        this.properties = properties;
    }

    @Override
    @Transactional(readOnly = true)
    public Counts forTrip(UUID announcementId) {
        if (!properties.enabled()) {
            return null;
        }
        List<BigDecimal> weights = parcels.findWeightsByAnnouncementIdAndStatusNotIn(announcementId, NOT_COUNTED);
        BigDecimal kg = weights.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Counts(weights.size(), kg);
    }
}

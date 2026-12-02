package com.yadony.api.cancellation;

import com.yadony.api.tracking.AbsenceReportLookup;
import com.yadony.api.tracking.declaration.DeclarationStage;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Réponse de {@code cancellation/} à {@link AbsenceReportLookup}.
 *
 * <p>Ouvert, par étape :
 * <ul>
 *   <li>{@code HANDOVER} : un {@code SENDER_NO_SHOW} en {@code PENDING_CONFIRMATION} (l'expéditeur
 *       peut encore le contester) ou {@code CONTESTED} (l'admin arbitre encore : la voie « absence »
 *       décide seule). {@code CONFIRMED} et {@code RESOLVED} ont clos la remise et ne bloquent pas ;</li>
 *   <li>{@code DELIVERY} : un {@code RECIPIENT_NO_SHOW} ou {@code TRAVELER_DELIVERY_NO_SHOW} dans
 *       tout statut sauf {@code RESOLVED}. {@code CONFIRMED} reste ouvert : la garde du colis court
 *       (ou le litige « non contesté » est en cours) jusqu'à la clôture qui pose {@code RESOLVED}.</li>
 * </ul>
 */
@Component
public class CancellationAbsenceReportLookup implements AbsenceReportLookup {

    private final CancellationRepository cancellationRepository;

    public CancellationAbsenceReportLookup(CancellationRepository cancellationRepository) {
        this.cancellationRepository = cancellationRepository;
    }

    @Override
    public boolean hasOpenAbsenceReport(UUID bidId, DeclarationStage stage) {
        return switch (stage) {
            case HANDOVER -> cancellationRepository.findByBidIdAndScope(bidId, CancellationScope.HANDOVER)
                    .filter(c -> NoShowReasons.SENDER_NO_SHOW.equals(c.getReason()))
                    .filter(c -> c.getNoShowStatus() == CancellationStatus.PENDING_CONFIRMATION
                            || c.getNoShowStatus() == CancellationStatus.CONTESTED)
                    .isPresent();
            case DELIVERY -> cancellationRepository.findByBidIdAndScope(bidId, CancellationScope.DELIVERY)
                    .filter(c -> DeliveryNoShowTypes.REASON_RECIPIENT_NO_SHOW.equals(c.getReason())
                            || DeliveryNoShowTypes.REASON_TRAVELER_DELIVERY_NO_SHOW.equals(c.getReason()))
                    .filter(c -> c.getNoShowStatus() != CancellationStatus.RESOLVED)
                    .isPresent();
        };
    }
}

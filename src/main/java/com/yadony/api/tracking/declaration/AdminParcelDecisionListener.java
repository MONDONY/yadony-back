package com.yadony.api.tracking.declaration;

import com.yadony.api.admin.events.AdminParcelDecisionEvent;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.DepartureRules;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.tracking.ParcelTransitions;
import com.yadony.api.tracking.ScanMethod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Décision de l'admin sur le colis d'un litige de déclaration ({@link AdminParcelDecisionEvent}), appliquée dans la
 * transaction de la décision : synchrone, tout refus levé ici annule la décision entière et revient à l'admin.
 * Colis verrouillé puis relu avant toute transition.
 * <ul>
 *   <li>{@code HANDED_OVER} : colis {@code ACCEPTED} seulement, mêmes gardes et mêmes effets qu'un scan DEPART
 *       ({@link ParcelTransitions#markHandedOver}, audit {@code source=ADMIN}) ; déclarations de remise
 *       {@code CONFIRMED}. Jamais pour un achat en ligne, remis par la réception du voyageur seulement : la décision
 *       est ignorée (WARN avec l'identifiant du colis).</li>
 *   <li>{@code DELIVERED} : colis en route seulement (un colis encore {@code ACCEPTED} doit d'abord être décidé
 *       remis), trajet parti ; mêmes effets que le code de retrait ({@link ParcelTransitions#markDelivered}, donc
 *       versement du voyageur) ; déclarations de livraison {@code CONFIRMED}.</li>
 *   <li>{@code NOT_HANDED_OVER} : colis {@code ACCEPTED} seulement ; déclarations de remise closes
 *       ({@code SUPERSEDED}). L'annulation et le remboursement sont faits ensuite par l'admin, dans la même
 *       transaction.</li>
 * </ul>
 * Les déclarations sont closes sans retirer le litige : l'admin le résout lui-même.
 */
@Component
public class AdminParcelDecisionListener {

    private static final Logger log = LoggerFactory.getLogger(AdminParcelDecisionListener.class);

    static final String INCOMPATIBLE = "parcel-decision-incompatible";
    static final String AUDIT_SOURCE = "ADMIN";
    static final String DELIVERY_AUDIT_ACTION = "DELIVERY_CONFIRMED_BY_ADMIN";

    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final ParcelTransitions parcelTransitions;
    private final HandoverDeclarationService declarations;

    public AdminParcelDecisionListener(BidRepository bidRepository, AnnouncementRepository announcementRepository,
                                       ParcelTransitions parcelTransitions, HandoverDeclarationService declarations) {
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.parcelTransitions = parcelTransitions;
        this.declarations = declarations;
    }

    @EventListener
    public void onDecision(AdminParcelDecisionEvent event) {
        bidRepository.lockForUpdate(event.bidId());
        BidEntity bid = bidRepository.findById(event.bidId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.bid-not-found.parcel"));
        switch (event.decision()) {
            case AdminParcelDecisionEvent.HANDED_OVER -> handedOver(bid, event);
            case AdminParcelDecisionEvent.DELIVERED -> delivered(bid, event);
            case AdminParcelDecisionEvent.NOT_HANDED_OVER -> notHandedOver(bid, event);
            default -> throw incompatible();
        }
    }

    private void handedOver(BidEntity bid, AdminParcelDecisionEvent event) {
        // Un achat en ligne ne passe HANDED_OVER que par la réception du voyageur (photos, poids, conformité) : la
        // décision « remis » de l'admin ne le remet pas. Ignorée sans refuser le reste de la décision, WARN pour l'équipe.
        if (bid.getParcelKind() == ParcelKind.SHOPPING) {
            log.warn("Décision admin « remis » ignorée sur le colis achat en ligne {} : la remise passe par la "
                    + "réception du voyageur", bid.getId());
            return;
        }
        requireStatus(AdminParcelDecisionEvent.isCompatible(AdminParcelDecisionEvent.HANDED_OVER, bid.getStatus()));
        parcelTransitions.assertHandoverNotBlocked(bid);
        AnnouncementEntity announcement = loadAnnouncement(bid);
        parcelTransitions.markHandedOver(new ParcelTransitions.HandoverInput(bid, announcement,
                announcement.getTravelerId(), ScanMethod.DECLARATION, null, null, null, null, null, AUDIT_SOURCE));
        declarations.closeByAdminDecision(bid.getId(), DeclarationStage.HANDOVER, DeclarationStatus.CONFIRMED,
                event.adminId());
    }

    private void delivered(BidEntity bid, AdminParcelDecisionEvent event) {
        requireStatus(AdminParcelDecisionEvent.isCompatible(AdminParcelDecisionEvent.DELIVERED, bid.getStatus()));
        AnnouncementEntity announcement = loadAnnouncement(bid);
        // Même règle que le code de retrait (FLUTTER-CB) : jamais de versement avant le départ du trajet.
        if (!DepartureRules.hasDeparted(announcement, Instant.now())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    ParcelTransitions.TRIP_NOT_DEPARTED, "problem.trip-not-departed");
        }
        parcelTransitions.markDelivered(new ParcelTransitions.DeliveryInput(bid, announcement.getTravelerId(),
                event.adminId(), ScanMethod.DECLARATION, null, null, null, null, DELIVERY_AUDIT_ACTION));
        declarations.closeByAdminDecision(bid.getId(), DeclarationStage.DELIVERY, DeclarationStatus.CONFIRMED,
                event.adminId());
    }

    private void notHandedOver(BidEntity bid, AdminParcelDecisionEvent event) {
        requireStatus(AdminParcelDecisionEvent.isCompatible(AdminParcelDecisionEvent.NOT_HANDED_OVER, bid.getStatus()));
        declarations.closeByAdminDecision(bid.getId(), DeclarationStage.HANDOVER, DeclarationStatus.SUPERSEDED,
                event.adminId());
    }

    private AnnouncementEntity loadAnnouncement(BidEntity bid) {
        return announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.announcement-not-found"));
    }

    private static void requireStatus(boolean compatible) {
        if (!compatible) {
            throw incompatible();
        }
    }

    private static YadonyBusinessException incompatible() {
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, INCOMPATIBLE,
                "problem.admin.parcel-decision-incompatible");
    }
}

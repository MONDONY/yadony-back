package com.yadony.api.signalements;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.CompanyProperties;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.signalements.events.StoreParcelIssueReportedEvent;
import com.yadony.api.tracking.TrackingActorPolicy;
import com.yadony.api.tracking.TrackingSide;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Signaler un problème sur un colis depuis le guichet d'un magasin (spec §9) : colis abîmé, ouvert, mauvais colis ou
 * manquant, photo facultative, aucun texte.
 *
 * <p>Le droit d'agir est celui d'un geste sur le colis du côté concerné ({@link TrackingActorPolicy#assertCanScan}) :
 * magasinier du bon magasin, société créatrice du trajet ou porteur ; un magasinier du mauvais côté reçoit 403
 * {@code wrong-store}. Le signalement lui-même est créé par {@link ReportService#createReport} (cible BID, motif,
 * photo, audit {@code REPORT_CREATED}) : la file « Signalements » de l'admin le lit comme les autres. Le statut du
 * colis ne change pas. Drapeau {@code yadony.company.stores.enabled} éteint : 404, comme les autres endpoints magasins.
 */
@Service
public class StoreParcelIssueService {

    /** Colis sous la garde de quelqu'un : accepté, remis, en route ou arrivé. Avant, rien de physique ; après, clos. */
    static final Set<BidStatus> IN_CUSTODY = EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER,
            BidStatus.IN_TRANSIT, BidStatus.ARRIVED);

    private final CompanyProperties properties;
    private final UserRepository users;
    private final BidRepository bids;
    private final AnnouncementRepository announcements;
    private final TrackingActorPolicy actors;
    private final ReportService reports;
    private final AuditService audit;
    private final ApplicationEventPublisher events;

    public StoreParcelIssueService(CompanyProperties properties, UserRepository users, BidRepository bids,
                                   AnnouncementRepository announcements, TrackingActorPolicy actors,
                                   ReportService reports, AuditService audit, ApplicationEventPublisher events) {
        this.properties = properties;
        this.users = users;
        this.bids = bids;
        this.announcements = announcements;
        this.actors = actors;
        this.reports = reports;
        this.audit = audit;
        this.events = events;
    }

    /**
     * @param side côté du trajet où se trouve le colis ; absent : l'arrivée si le colis est arrivé, sinon le départ
     *             (un magasinier d'arrivée qui signale avant la réception au magasin précise {@code ARRIVAL})
     */
    @Transactional
    public ReportEntity report(String firebaseUid, UUID bidId, ReportReason reason, String photoKey,
                               TrackingSide side) {
        if (!properties.storesEnabled()) {
            throw notFound();
        }
        UserEntity user = users.findByFirebaseUid(firebaseUid).orElseThrow(() -> YadonyBusinessException
                .localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.auth.user-not-found"));
        BidEntity bid = bids.findById(bidId).orElseThrow(StoreParcelIssueService::notFound);
        AnnouncementEntity trip = announcements.findById(bid.getAnnouncementId())
                .orElseThrow(StoreParcelIssueService::notFound);

        TrackingSide effectiveSide = side != null ? side
                : bid.getStatus() == BidStatus.ARRIVED ? TrackingSide.ARRIVAL : TrackingSide.DEPARTURE;
        TrackingActorPolicy.ScanActor actor = actors.assertCanScan(trip, user, effectiveSide,
                "parcel-issue-forbidden", "problem.parcel-issue-forbidden");

        if (reason == null || !reason.isParcelIssue()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "parcel-issue-reason-invalid",
                    "problem.parcel-issue-reason-invalid");
        }
        if (!IN_CUSTODY.contains(bid.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "parcel-issue-not-available",
                    "problem.parcel-issue-not-available");
        }

        List<String> photoKeys = photoKey == null || photoKey.isBlank() ? List.of() : List.of(photoKey);
        ReportEntity report = reports.createReport(firebaseUid, ReportTargetType.BID, bidId, reason, null, photoKeys);

        // Ni téléphone ni nom : l'audit ne garde que des identifiants et le motif.
        Map<String, Object> details = new HashMap<>();
        details.put("reportId", report.getId().toString());
        details.put("reason", reason.name());
        details.put("side", effectiveSide.name());
        details.put("actorKind", actor.kind().name());
        if (actor.storeIdOrNull() != null) {
            details.put("storeId", actor.storeIdOrNull().toString());
        }
        audit.log("BID", bidId, "STORE_PARCEL_ISSUE_REPORTED", user.getId(), Map.copyOf(details));

        events.publishEvent(new StoreParcelIssueReportedEvent(report.getId(), bidId, trip.getTravelerId(),
                bid.getSenderId(), user.getId(), reason));
        return report;
    }

    private static YadonyBusinessException notFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "target-not-found",
                "problem.target-not-found");
    }
}

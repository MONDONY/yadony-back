package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditLogRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.PickupCodes;
import com.yadony.api.tracking.dto.PickupCodeRequestResponse;
import com.yadony.api.tracking.events.ConfirmationCodeRequestedEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Le voyageur demande à l'expéditeur un nouveau code de retrait (FLUTTER-G2) : le code a
 * été bloqué après trois essais faux, ou a expiré, et seul l'expéditeur peut en générer un
 * ({@code POST /tracking/{bidId}/refresh-code}). Sans ce bouton, le voyageur devant le
 * destinataire n'avait que « Demandez à l'expéditeur » et aucun moyen de le prévenir.
 *
 * <p>Une demande au plus toutes les 15 minutes par colis, comptée dans {@code audit_log}
 * (aucune colonne dédiée) : l'expéditeur n'est pas relancé en boucle.
 */
@Service
public class PickupCodeRequestService {

    /** Entité et action journalisées, relues pour la limite de fréquence. */
    static final String AUDIT_ENTITY = "TRACKING_CONFIRMATION_CODE";
    static final String AUDIT_ACTION = "CODE_REQUESTED_BY_TRAVELER";

    /** Délai minimal entre deux demandes pour un même colis. */
    static final Duration COOLDOWN = Duration.ofMinutes(15);

    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final AuditLogRepository auditLogRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final MessagesResolver messagesResolver;
    private final Clock clock;

    @Autowired
    public PickupCodeRequestService(BidRepository bidRepository,
                                    AnnouncementRepository announcementRepository,
                                    UserRepository userRepository,
                                    AuditService auditService,
                                    AuditLogRepository auditLogRepository,
                                    ApplicationEventPublisher eventPublisher,
                                    MessagesResolver messagesResolver) {
        this(bidRepository, announcementRepository, userRepository, auditService, auditLogRepository,
                eventPublisher, messagesResolver, Clock.systemUTC());
    }

    PickupCodeRequestService(BidRepository bidRepository,
                             AnnouncementRepository announcementRepository,
                             UserRepository userRepository,
                             AuditService auditService,
                             AuditLogRepository auditLogRepository,
                             ApplicationEventPublisher eventPublisher,
                             MessagesResolver messagesResolver,
                             Clock clock) {
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.auditLogRepository = auditLogRepository;
        this.eventPublisher = eventPublisher;
        this.messagesResolver = messagesResolver;
        this.clock = clock;
    }

    /** Droits par côté ; sans magasins tant que Spring ne l'a pas injecté (tests construits à la main). */
    private TrackingActorPolicy actorPolicy = TrackingActorPolicy.withoutStores();

    @Autowired
    void setTrackingActorPolicy(TrackingActorPolicy actorPolicy) {
        this.actorPolicy = actorPolicy;
    }

    /**
     * Le verrou pessimiste sur le colis sérialise deux demandes simultanées : la seconde
     * lit la trace d'audit laissée par la première et tombe sous le délai.
     */
    @Transactional
    public PickupCodeRequestResponse requestNewCode(UUID bidId, String firebaseUid) {
        UserEntity caller = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.user-not-found"));
        BidEntity bid = bidRepository.findByIdForUpdate(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.transaction-introuvable"));
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId()).orElse(null);
        if (announcement == null) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.seul-le-voyageur-du-colis-peut-demander-un");
        }
        // Le nouveau code sert à la livraison : côté arrivée (créateur, porteur, magasinier du magasin d'arrivée).
        actorPolicy.assertCanScan(announcement, caller, TrackingSide.ARRIVAL, "forbidden",
                "problem.forbidden.seul-le-voyageur-du-colis-peut-demander-un");
        var m = messagesResolver.forRequest();
        if (!PickupCodes.IN_TRAVELER_HANDS.contains(bid.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "code-request-not-allowed",
                    "problem.code-request-not-allowed.resolved", m.get("problem.code-request-not-allowed"));
        }

        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
        if (!PickupCodes.renewalNeeded(bid, now)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "code-still-valid",
                    "problem.code-still-valid.resolved", m.get("problem.code-still-valid"));
        }

        Optional<LocalDateTime> last = auditLogRepository.findLastActionAt(AUDIT_ENTITY, bidId, AUDIT_ACTION);
        if (last.isPresent() && last.get().plus(COOLDOWN).isAfter(now)) {
            LocalDateTime nextAllowed = last.get().plus(COOLDOWN);
            long seconds = Math.max(1, Duration.between(now, nextAllowed).toSeconds());
            long minutes = (seconds + 59) / 60;
            throw YadonyBusinessException.localized(HttpStatus.TOO_MANY_REQUESTS, "code-request-too-soon",
                    "problem.code-request-too-soon.resolved",
                    Map.of("nextRequestAllowedAt", nextAllowed.atOffset(ZoneOffset.UTC).toString(),
                            "retryAfterSeconds", seconds),
                    m.get("problem.code-request-too-soon", minutes));
        }

        auditService.log(AUDIT_ENTITY, bidId, AUDIT_ACTION, caller.getId(),
                Map.of("bidId", bidId.toString(),
                        "bidStatus", bid.getStatus().name(),
                        "reason", bid.getConfirmationCode() == null ? "CODE_MISSING" : "CODE_EXPIRED"));
        eventPublisher.publishEvent(new ConfirmationCodeRequestedEvent(bidId, bid.getSenderId()));

        OffsetDateTime requestedAt = now.atOffset(ZoneOffset.UTC);
        return new PickupCodeRequestResponse(requestedAt, requestedAt.plus(COOLDOWN));
    }
}

package com.yadony.api.tracking.declaration;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.MatchingTextUtil;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.tracking.declaration.dto.PendingConfirmationDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Liste « à confirmer » de l'appelant : ce qui bloque son écran. Chaque ligne a un {@code kind}, et un {@code kind}
 * ouvre un seul écran de l'app. La lecture pose {@code users.pending_confirmations_seen_at} : c'est ce qui autorise
 * la validation d'office d'une livraison à 48 h (voir {@link HandoverDeclarationService#autoConfirmOrEscalate}).
 *
 * <p>Correspondance (étape, statut de la déclaration, partie de l'appelant) vers {@code kind} ; toute autre
 * combinaison n'est pas listée (attente de l'autre partie, litige tranché par l'admin) :
 * <table>
 *   <caption>Du statut au {@code kind}</caption>
 *   <tr><th>kind</th><th>étape</th><th>statut</th><th>appelant</th><th>écran</th></tr>
 *   <tr><td>{@code ASK_SENDER_HANDOVER}</td><td>HANDOVER</td><td>ASKED</td><td>expéditeur</td><td>1</td></tr>
 *   <tr><td>{@code CONFIRM_HANDOVER}</td><td>HANDOVER</td><td>PENDING</td><td>voyageur</td><td>2</td></tr>
 *   <tr><td>{@code HANDOVER_DENIED_NOTICE}</td><td>HANDOVER</td><td>DENIED, ou CONTESTED sur démenti
 *       ({@code disputeType} {@code HANDOVER_DENIED}, jamais {@code HANDOVER_UNCONFIRMED}), avis non acquitté
 *       ({@code noticeAcknowledgedAt} vide)</td><td>expéditeur</td><td>5</td></tr>
 *   <tr><td>{@code ASK_TRAVELER_DELIVERY}</td><td>DELIVERY</td><td>ASKED</td><td>voyageur</td><td>6</td></tr>
 *   <tr><td>{@code CONFIRM_DELIVERY}</td><td>DELIVERY</td><td>PENDING</td><td>expéditeur</td><td>7</td></tr>
 *   <tr><td>{@code DELIVERY_DENIED}</td><td>DELIVERY</td><td>DENIED</td><td>voyageur</td><td>8</td></tr>
 * </table>
 *
 * <p>Une déclaration remplacée, retirée ou confirmée n'est jamais listée. Le colis doit aussi être dans l'état où
 * l'écran sait agir : {@code ACCEPTED} pour une remise, en route pour une livraison. Un colis annulé ou livré par
 * un autre chemin (code, admin) retire donc sa ligne, sans attendre la tâche qui clôt la déclaration : un écran
 * bloquant ne doit jamais proposer une action que le serveur refuserait.
 *
 * <p>Une question reportée par « Pas encore » reste listée (relances, escalade et validation d'office inchangées) ;
 * {@code snoozedUntil} dit seulement à l'app de ne pas rouvrir la fenêtre avant la relance suivante.
 *
 * <p>Tri par date de déclaration croissante (date de création pour une question pas encore répondue).
 */
@Service
public class PendingConfirmationsService {

    private static final Logger log = LoggerFactory.getLogger(PendingConfirmationsService.class);

    static final String ASK_SENDER_HANDOVER = "ASK_SENDER_HANDOVER";
    static final String CONFIRM_HANDOVER = "CONFIRM_HANDOVER";
    static final String HANDOVER_DENIED_NOTICE = "HANDOVER_DENIED_NOTICE";
    static final String ASK_TRAVELER_DELIVERY = "ASK_TRAVELER_DELIVERY";
    static final String CONFIRM_DELIVERY = "CONFIRM_DELIVERY";
    static final String DELIVERY_DENIED = "DELIVERY_DENIED";

    /** Durée de l'URL présignée de la photo : le temps d'afficher l'écran, pas davantage. */
    static final Duration PHOTO_URL_EXPIRY = Duration.ofMinutes(15);

    private final HandoverDeclarationRepository declarations;
    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final StorageService storageService;
    private final DeclarationProperties properties;
    private final Clock clock;

    @Autowired
    public PendingConfirmationsService(HandoverDeclarationRepository declarations,
                                       BidRepository bidRepository,
                                       AnnouncementRepository announcementRepository,
                                       UserRepository userRepository,
                                       StorageService storageService,
                                       DeclarationProperties properties) {
        this(declarations, bidRepository, announcementRepository, userRepository, storageService, properties,
                Clock.systemUTC());
    }

    PendingConfirmationsService(HandoverDeclarationRepository declarations,
                                BidRepository bidRepository,
                                AnnouncementRepository announcementRepository,
                                UserRepository userRepository,
                                StorageService storageService,
                                DeclarationProperties properties,
                                Clock clock) {
        this.declarations = declarations;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.storageService = storageService;
        this.properties = properties;
        this.clock = clock;
    }

    /** Liste de l'appelant, et marque la liste comme consultée. */
    @Transactional
    public List<PendingConfirmationDto> listAndMarkSeen(String firebaseUid) {
        properties.requireEnabled();
        UUID userId = userRepository.findIdByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found",
                        "problem.user-not-found"));
        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
        userRepository.markPendingConfirmationsSeen(userId, now);

        List<HandoverDeclarationEntity> rows = declarations.findPendingFor(userId);
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<UUID, BidEntity> bids = byId(bidRepository.findAllById(ids(rows, HandoverDeclarationEntity::getBidId)),
                BidEntity::getId);
        Map<UUID, AnnouncementEntity> announcements = byId(announcementRepository.findAllById(
                bids.values().stream().map(BidEntity::getAnnouncementId).collect(Collectors.toSet())),
                AnnouncementEntity::getId);

        List<Row> listed = new ArrayList<>();
        for (HandoverDeclarationEntity d : rows) {
            BidEntity bid = bids.get(d.getBidId());
            AnnouncementEntity announcement = bid == null ? null : announcements.get(bid.getAnnouncementId());
            if (bid == null || announcement == null || !actionable(d, bid)) {
                continue;
            }
            boolean isSender = userId.equals(bid.getSenderId());
            kindOf(d, isSender).ifPresent(kind -> listed.add(new Row(d, kind, bid, announcement, isSender)));
        }
        listed.sort(Comparator.comparing(PendingConfirmationsService::sortKey,
                Comparator.nullsLast(Comparator.naturalOrder())));

        Set<UUID> counterpartIds = listed.stream().map(r -> r.counterpartId()).collect(Collectors.toSet());
        Map<UUID, UserEntity> counterparts = counterpartIds.isEmpty() ? Map.of()
                : byId(userRepository.findAllByIdIncludingDeleted(counterpartIds), UserEntity::getId);
        return listed.stream().map(r -> toDto(r, counterparts.get(r.counterpartId()), now)).toList();
    }

    /**
     * Fin du report d'une question après « Pas encore » : la prochaine relance ({@code nextReminderAt}), tant qu'elle
     * n'est pas passée. Le report est noté par {@code respondedAt} (posé par « Pas encore », effacé par la relance
     * suivante et par la déclaration) : sans lui, une relance planifiée ne dit rien, la question attend sa réponse et
     * doit s'afficher. Vide pour tout ce qui n'est pas une question {@code ASKED}.
     */
    static LocalDateTime snoozedUntil(HandoverDeclarationEntity d, LocalDateTime now) {
        LocalDateTime next = d.getNextReminderAt();
        if (d.getStatus() != DeclarationStatus.ASKED || d.getRespondedAt() == null || next == null
                || !next.isAfter(now)) {
            return null;
        }
        return next;
    }

    /** Écran de l'app pour cette déclaration vue par cette partie, vide si elle n'attend rien de l'appelant. */
    static Optional<String> kindOf(HandoverDeclarationEntity d, boolean isSender) {
        DeclarationStatus status = d.getStatus();
        if (d.getStage() == DeclarationStage.HANDOVER) {
            if (isSender) {
                if (status == DeclarationStatus.ASKED) {
                    return Optional.of(ASK_SENDER_HANDOVER);
                }
                return deniedByTraveler(d) && d.getNoticeAcknowledgedAt() == null
                        ? Optional.of(HANDOVER_DENIED_NOTICE) : Optional.empty();
            }
            return status == DeclarationStatus.PENDING ? Optional.of(CONFIRM_HANDOVER) : Optional.empty();
        }
        if (isSender) {
            return status == DeclarationStatus.PENDING ? Optional.of(CONFIRM_DELIVERY) : Optional.empty();
        }
        return switch (status) {
            case ASKED -> Optional.of(ASK_TRAVELER_DELIVERY);
            case DENIED -> Optional.of(DELIVERY_DENIED);
            default -> Optional.empty();
        };
    }

    /**
     * La remise a été démentie par le voyageur : déclaration {@code DENIED}, ou {@code CONTESTED} dont le litige est un
     * démenti ({@code HANDOVER_DENIED}). Une remise escaladée faute de confirmation ({@code HANDOVER_UNCONFIRMED}) n'a
     * été démentie par personne : l'écran 5 (« X dit ne pas avoir reçu ») y serait faux, et « Je me suis trompé »
     * renverrait 409.
     */
    private static boolean deniedByTraveler(HandoverDeclarationEntity d) {
        return d.getStatus() == DeclarationStatus.DENIED
                || (d.getStatus() == DeclarationStatus.CONTESTED
                        && DisputeTypes.HANDOVER_DENIED.equals(d.getDisputeType()));
    }

    private static boolean actionable(HandoverDeclarationEntity d, BidEntity bid) {
        return d.getStage() == DeclarationStage.HANDOVER
                ? bid.getStatus() == BidStatus.ACCEPTED
                : BidStatus.EN_ROUTE.contains(bid.getStatus());
    }

    private static LocalDateTime sortKey(Row r) {
        return r.declaration().getDeclaredAt() != null ? r.declaration().getDeclaredAt()
                : r.declaration().getCreatedAt();
    }

    private PendingConfirmationDto toDto(Row r, UserEntity counterpart, LocalDateTime now) {
        HandoverDeclarationEntity d = r.declaration();
        AnnouncementEntity a = r.announcement();
        return new PendingConfirmationDto(d.getId(), r.kind(), d.getBidId(), d.getAnnouncementId(),
                MatchingTextUtil.corridorLabel(a.getDepartureCity(), a.getArrivalCity()),
                nameOf(counterpart), counterpart == null ? "?" : initialsOf(counterpart),
                parcelSummary(r.bid()), r.bid().getTrackingNumber(), d.getDeclaredAt(), d.getAutoConfirmAt(),
                photoUrl(d), snoozedUntil(d, now));
    }

    /** « Vêtements &amp; tissus · 5 kg » : contenu déclaré et poids, ce que le voyageur a devant lui. */
    static String parcelSummary(BidEntity bid) {
        String category = bid.getContentCategory() == null ? "" : bid.getContentCategory().replace(",", ", ").trim();
        String weight = bid.getWeightKg() == null ? ""
                : bid.getWeightKg().stripTrailingZeros().toPlainString() + " kg";
        if (category.isEmpty() || weight.isEmpty()) {
            return category + weight;
        }
        return category + " · " + weight;
    }

    private static String nameOf(UserEntity counterpart) {
        String name = counterpart == null ? null : MatchingTextUtil.buildPublicName(counterpart);
        return name == null || name.isBlank() ? UserEntity.UNKNOWN_DISPLAY_NAME : name;
    }

    private static String initialsOf(UserEntity user) {
        String initials = MatchingTextUtil.buildInitials(user);
        if (!initials.contains("?")) {
            return initials;
        }
        String name = MatchingTextUtil.buildPublicName(user);
        return name == null || name.isBlank() ? "?" : name.substring(0, name.offsetByCodePoints(0, 1)).toUpperCase();
    }

    /** URL présignée de courte durée ; jamais la clé. Une clé inutilisable ne doit pas faire échouer la liste. */
    private String photoUrl(HandoverDeclarationEntity d) {
        String key = d.getDeclarationPhotoKey();
        if (key == null || key.isBlank()) {
            return null;
        }
        try {
            return storageService.generatePresignedUrl(key, PHOTO_URL_EXPIRY);
        } catch (RuntimeException e) {
            log.warn("Photo de la déclaration {} sans URL présignée : {}", d.getId(), e.toString());
            return null;
        }
    }

    private static <T> Set<UUID> ids(Collection<T> items, java.util.function.Function<T, UUID> id) {
        return items.stream().map(id).collect(Collectors.toSet());
    }

    private static <T> Map<UUID, T> byId(Collection<T> items, java.util.function.Function<T, UUID> id) {
        Map<UUID, T> map = new HashMap<>();
        items.forEach(i -> map.put(id.apply(i), i));
        return map;
    }

    private record Row(HandoverDeclarationEntity declaration, String kind, BidEntity bid,
                       AnnouncementEntity announcement, boolean isSender) {
        UUID counterpartId() {
            return isSender ? announcement.getTravelerId() : bid.getSenderId();
        }
    }
}

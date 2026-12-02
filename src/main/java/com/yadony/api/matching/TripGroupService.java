package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.AnnouncementRequest;
import com.yadony.api.matching.dto.AnnouncementResponse;
import com.yadony.api.matching.dto.TripLegSummary;
import com.yadony.api.matching.dto.TripLegsResponse;
import com.yadony.api.matching.dto.TripRequest;
import com.yadony.api.matching.dto.TripResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Voyage à plusieurs étapes (FLUTTER-4D, option 1 : annonces chaînées).
 *
 * <p>Un voyage n'est pas une entité : c'est N annonces ordinaires qui partagent un
 * {@code trip_group_id}. Recherche, alertes, bids, QR, suivi et paiement restent par
 * annonce ; chaque étape a ses kilos, son prix et ses colis, et aucun colis ne passe
 * d'une étape à l'autre. Annuler une étape n'annule pas les autres.
 */
@Service
public class TripGroupService {

    /** Statuts d'étape cachés aux tiers dans la liste des étapes sœurs. */
    private static final Set<AnnouncementStatus> HIDDEN_FROM_OTHERS =
            EnumSet.of(AnnouncementStatus.DRAFT, AnnouncementStatus.REMOVED_BY_ADMIN);

    private final AnnouncementService announcementService;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final BlockVisibility blockVisibility;
    private final AuditService auditService;

    /** Garde « limite mensuelle de trajets », injecté par setter (constructeur inchangé). */
    private com.yadony.api.travelerstatus.PublishingLimitGate publishingLimitGate;

    @org.springframework.beans.factory.annotation.Autowired
    void setPublishingLimitGate(com.yadony.api.travelerstatus.PublishingLimitGate publishingLimitGate) {
        this.publishingLimitGate = publishingLimitGate;
    }

    public TripGroupService(AnnouncementService announcementService,
                            AnnouncementRepository announcementRepository,
                            UserRepository userRepository,
                            BlockVisibility blockVisibility,
                            AuditService auditService) {
        this.announcementService = announcementService;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.blockVisibility = blockVisibility;
        this.auditService = auditService;
    }

    /**
     * Crée toutes les étapes en une transaction : si une seule est refusée (chaînage,
     * prix, date, quota, KYC…), aucune n'est créée. Le refus porte {@code legIndex}.
     */
    @Transactional
    public TripResponse createTrip(String firebaseUid, TripRequest request) {
        return createTrip(firebaseUid, request, null);
    }

    /**
     * Comme {@link #createTrip(String, TripRequest)}, la clé {@code Idempotency-Key} portée par la première
     * étape seulement. Le rejeu (même clé déjà vue) est traité AVANT, par {@link TripCreationIdempotency}.
     */
    @Transactional
    public TripResponse createIdempotentTrip(String firebaseUid, TripRequest request, String idempotencyKey) {
        return createTrip(firebaseUid, request, idempotencyKey);
    }

    /**
     * Voyage déjà créé par ce voyageur sous cette clé : ses étapes non supprimées, dans l'ordre du voyage,
     * relues comme à la création. Lecture seule, sans contrôle ni effet de bord. 409 si la clé a servi à
     * un trajet direct ({@code POST /announcements}).
     */
    @Transactional(readOnly = true)
    public Optional<TripResponse> findIdempotentTrip(String firebaseUid, String idempotencyKey) {
        return userRepository.findByFirebaseUid(firebaseUid)
                .flatMap(user -> announcementRepository.findByTravelerIdAndIdempotencyKey(user.getId(), idempotencyKey))
                .map(first -> {
                    if (first.getTripGroupId() == null) {
                        throw TripCreationIdempotency.keyReused();
                    }
                    List<UUID> legIds = announcementRepository
                            .findByTripGroupIdOrderByTripLegIndexAsc(first.getTripGroupId())
                            .stream().map(AnnouncementEntity::getId).toList();
                    return new TripResponse(first.getTripGroupId(), announcementService.toResponses(legIds));
                });
    }

    private TripResponse createTrip(String firebaseUid, TripRequest request, String idempotencyKey) {
        List<AnnouncementRequest> legs = sameCarrierForAllLegs(request.legs());
        TripLegRules.validate(legs);
        assertMonthlyLimitForAllLegs(firebaseUid, legs);

        UUID tripGroupId = UUID.randomUUID();
        List<UUID> legIds = new ArrayList<>(legs.size());
        UUID travelerId = null;
        for (int i = 0; i < legs.size(); i++) {
            int legIndex = i + 1;
            AnnouncementResponse created;
            try {
                created = idempotencyKey == null
                        ? announcementService.createTripLeg(firebaseUid, legs.get(i), tripGroupId, legIndex)
                        : announcementService.createTripLeg(firebaseUid, legs.get(i), tripGroupId, legIndex,
                                legIndex == 1 ? idempotencyKey : null);
            } catch (YadonyBusinessException e) {
                throw TripLegRules.withLegIndex(e, legIndex);
            }
            legIds.add(created.id());
            travelerId = created.travelerId();
        }

        auditService.log("TRIP_GROUP", tripGroupId, "TRIP_GROUP_CREATED", travelerId, Map.of(
                "legCount", legIds.size(),
                "announcementIds", String.join(",", legIds.stream().map(UUID::toString).toList()),
                "draft", legs.get(0).isDraft()));

        return new TripResponse(tripGroupId, announcementService.toResponses(legIds));
    }

    /**
     * Un voyage à étapes a un seul porteur : le premier indiqué (une étape suffit) vaut pour toutes les étapes.
     * Sans porteur, les étapes passent telles quelles.
     */
    static List<AnnouncementRequest> sameCarrierForAllLegs(List<AnnouncementRequest> legs) {
        if (legs == null) {
            return null;
        }
        UUID carrierId = legs.stream().map(AnnouncementRequest::carrierId)
                .filter(java.util.Objects::nonNull).findFirst().orElse(null);
        return carrierId == null ? legs : legs.stream().map(leg -> leg.withCarrierId(carrierId)).toList();
    }

    /**
     * Chaque étape publiée compte pour un trajet : la limite mensuelle et le plafond hebdomadaire (une place dans la
     * semaine du départ de chaque étape) sont évalués UNE fois, en amont, pour toutes les étapes. Refus (403
     * {@code monthly-limit-reached}, {@code weekly-limit-reached} ou apparentés) avant la première création : rien
     * n'est créé et aucun événement n'est émis par une étape qui serait ensuite annulée. Brouillons exclus.
     */
    private void assertMonthlyLimitForAllLegs(String firebaseUid, List<AnnouncementRequest> legs) {
        if (publishingLimitGate == null || legs.get(0).isDraft()) {
            return;
        }
        List<java.time.LocalDate> departures = legs.stream().map(AnnouncementRequest::departureDate).toList();
        userRepository.findByFirebaseUid(firebaseUid)
                .ifPresent(user -> publishingLimitGate.assertCanPublish(user, departures));
    }

    /**
     * Étapes du voyage d'une annonce, avec les mêmes règles de visibilité que sa fiche :
     * 404 si l'annonce est un brouillon d'un autre ou si son voyageur est bloqué. Les
     * étapes en brouillon ou retirées par la modération ne sont montrées qu'au voyageur.
     */
    @Transactional(readOnly = true)
    public TripLegsResponse getTripLegs(UUID announcementId, String firebaseUid) {
        AnnouncementEntity announcement = announcementRepository.findById(announcementId)
                .orElseThrow(TripGroupService::notFound);
        UUID viewerId = firebaseUid == null ? null
                : userRepository.findByFirebaseUid(firebaseUid).map(UserEntity::getId).orElse(null);
        boolean owner = viewerId != null && viewerId.equals(announcement.getTravelerId());
        if (blockVisibility.isHidden(viewerId, announcement.getTravelerId())) {
            throw notFound();
        }
        if (announcement.getStatus() == AnnouncementStatus.DRAFT && !owner) {
            throw notFound();
        }
        if (announcement.getTripGroupId() == null) {
            return TripLegsResponse.none();
        }
        List<AnnouncementEntity> siblings =
                announcementRepository.findByTripGroupIdOrderByTripLegIndexAsc(announcement.getTripGroupId());
        List<TripLegSummary> visible = siblings.stream()
                .filter(a -> owner || !HIDDEN_FROM_OTHERS.contains(a.getStatus()))
                .map(TripGroupService::toSummary)
                .toList();
        return new TripLegsResponse(announcement.getTripGroupId(), siblings.size(), visible);
    }

    static TripLegSummary toSummary(AnnouncementEntity a) {
        return new TripLegSummary(
                a.getId(),
                a.getTripLegIndex() != null ? a.getTripLegIndex() : 0,
                a.getDepartureCity(),
                a.getArrivalCity(),
                a.getDepartureCountryCode(),
                a.getArrivalCountryCode(),
                a.getDepartureDate(),
                a.getArrivalDate(),
                a.getStatus().name());
    }

    private static YadonyBusinessException notFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found");
    }
}

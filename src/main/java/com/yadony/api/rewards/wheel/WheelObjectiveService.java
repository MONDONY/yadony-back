package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.promo.PromoService;
import com.yadony.api.rewards.wheel.config.ObjectiveConfig;
import com.yadony.api.rewards.wheel.config.ObjectiveType;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Objectifs qui donnent des chances à la roue normale, et leur annulation. Le réglage (roue, objectif, nombre de
 * chances) est lu au moment du fait : roue éteinte, pays fermé ou mineur, rien n'est donné ni gardé en réserve.
 *
 * <p>Références : le colis pour {@code PARCEL_SENT} ; {@code trajet:colis} pour {@code TRIP_FIRST_PARCEL}, afin
 * que l'annulation de ce colis, et de lui seul, rende l'objectif au trajet ; {@value #ONCE} pour les autres.
 */
@Service
public class WheelObjectiveService {

    static final String ONCE = "once";
    /** Une ligne verrouillée ailleurs ne retient jamais longtemps la requête qui a accepté ou annulé le colis. */
    private static final int TIMEOUT_SECONDS = 10;

    private final WheelConfigService config;
    private final WheelEligibility eligibility;
    private final WheelSeriesService seriesService;
    private final WheelSeriesRepository seriesRepository;
    private final WheelSpinRepository spinRepository;
    private final RewardGrantRepository grantRepository;
    private final WheelParcels parcels;
    private final UserRepository userRepository;
    private final PromoService promoService;
    private final AuditService auditService;
    private final WheelClock clock;
    private final TransactionTemplate newTransaction;

    public WheelObjectiveService(WheelConfigService config, WheelEligibility eligibility,
                                 WheelSeriesService seriesService, WheelSeriesRepository seriesRepository,
                                 WheelSpinRepository spinRepository, RewardGrantRepository grantRepository,
                                 WheelParcels parcels, UserRepository userRepository, PromoService promoService,
                                 AuditService auditService, WheelClock clock,
                                 PlatformTransactionManager transactionManager) {
        this.config = config;
        this.eligibility = eligibility;
        this.seriesService = seriesService;
        this.seriesRepository = seriesRepository;
        this.spinRepository = spinRepository;
        this.grantRepository = grantRepository;
        this.parcels = parcels;
        this.userRepository = userRepository;
        this.promoService = promoService;
        this.auditService = auditService;
        this.clock = clock;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.newTransaction.setTimeout(TIMEOUT_SECONDS);
    }

    // ── Gagner ───────────────────────────────────────────────────────────────────

    /** Colis confirmé : une série pour l'expéditeur. */
    public void parcelSent(UUID bidId) {
        objective(ObjectiveType.PARCEL_SENT).ifPresent(o -> confirmed(bidId)
                .filter(p -> mayEarn(p.senderId()))
                .ifPresent(p -> newTransaction.executeWithoutResult(tx -> seriesService.grant(p.senderId(),
                        WheelKind.NORMAL, WheelSeriesSource.PARCEL_SENT, bidId.toString(), WheelAudience.SENDER,
                        o.chances()))));
    }

    /** Colis confirmé : une série pour le voyageur si c'est le premier de son trajet. */
    public void tripFirstParcel(UUID bidId) {
        objective(ObjectiveType.TRIP_FIRST_PARCEL).ifPresent(o -> confirmed(bidId)
                .filter(p -> mayEarn(p.travelerId()))
                .ifPresent(p -> newTransaction.executeWithoutResult(tx -> {
                    // Le verrou du compte sérialise deux colis du même trajet confirmés en même temps.
                    userRepository.lockForUpdate(p.travelerId());
                    if (!seriesRepository.existsNotCancelled(p.travelerId(), WheelSeriesSource.TRIP_FIRST_PARCEL,
                            p.tripId() + ":")) {
                        seriesService.grant(p.travelerId(), WheelKind.NORMAL, WheelSeriesSource.TRIP_FIRST_PARCEL,
                                tripReference(p), WheelAudience.TRAVELER, o.chances());
                    }
                })));
    }

    /** Premier moyen de paiement ou de versement enregistré pendant que l'objectif est actif. */
    public void paymentMethodAdded(UUID userId) {
        objective(ObjectiveType.PAYMENT_METHOD_ADDED).filter(o -> mayEarn(userId))
                .ifPresent(o -> newTransaction.executeWithoutResult(tx -> seriesService.grant(userId,
                        WheelKind.NORMAL, WheelSeriesSource.PAYMENT_METHOD_ADDED, ONCE, WheelAudience.ALL,
                        o.chances())));
    }

    /**
     * Évalué à la lecture de la roue, une seule fois par compte : identité vérifiée, prénom et nom renseignés. Le
     * contact vérifié est déjà acquis : sans numéro vérifié, {@link WheelEligibility#player} ferme la roue.
     */
    void accountCompleted(UserEntity user, WheelPlayer player, LocalDateTime now) {
        if (user.getKycStatus() != KycStatus.VERIFIED || blank(user.getFirstName()) || blank(user.getLastName())
                || WheelEligibility.gate(player, config.normal(), now) != WheelStatus.READY) {
            return;
        }
        objective(ObjectiveType.ACCOUNT_COMPLETED)
                .filter(o -> !seriesRepository.existsByUserIdAndWheelAndSource(user.getId(), WheelKind.NORMAL,
                        WheelSeriesSource.ACCOUNT_COMPLETED))
                .ifPresent(o -> seriesService.grant(user.getId(), WheelKind.NORMAL,
                        WheelSeriesSource.ACCOUNT_COMPLETED, ONCE, WheelAudience.ALL, o.chances()));
    }

    private Optional<ObjectiveConfig> objective(ObjectiveType type) {
        if (!Boolean.TRUE.equals(config.normal().active())) {
            return Optional.empty();
        }
        return config.objectives().stream()
                .filter(o -> o.type() == type && Boolean.TRUE.equals(o.active())).findFirst();
    }

    /** Relu en base : un événement rejoué après une annulation ne donne rien. Jamais de chance avec soi-même. */
    private Optional<WheelParcels.Parcel> confirmed(UUID bidId) {
        return parcels.find(bidId).filter(p -> p.confirmed() && !p.senderId().equals(p.travelerId()));
    }

    /** Appel Firebase possible, donc toujours hors de la nouvelle transaction. */
    private boolean mayEarn(UUID userId) {
        return userRepository.findById(userId)
                .map(u -> WheelEligibility.gate(eligibility.playerStrict(u), config.normal(), clock.now()))
                .filter(gate -> gate != WheelStatus.CLOSED).isPresent();
    }

    private static String tripReference(WheelParcels.Parcel p) {
        return p.tripId() + ":" + p.bidId();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    // ── Annuler ──────────────────────────────────────────────────────────────────

    /**
     * Colis terminé sans livraison : ses chances non jouées sont annulées, et le code gagné avec elles est désactivé
     * s'il n'a jamais servi. Vaut même roue éteinte depuis. Rejouable sans effet.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = TIMEOUT_SECONDS)
    public void parcelCancelled(UUID bidId) {
        cancel(WheelSeriesSource.PARCEL_SENT, bidId.toString());
        parcels.find(bidId).ifPresent(p -> cancel(WheelSeriesSource.TRIP_FIRST_PARCEL, tripReference(p)));
    }

    private void cancel(WheelSeriesSource source, String reference) {
        seriesService.cancelUnplayed(source, reference);
        // Lu après le verrou ci-dessus : un tour en cours est alors terminé, et son gain visible.
        for (WheelSeriesEntity series : seriesRepository.lockWon(source, reference)) {
            spinRepository.findBySeriesIdAndWonTrue(series.getId())
                    .flatMap(spin -> grantRepository.findByReference(spin.getId().toString()))
                    .filter(grant -> grant.getPromoCodeId() != null
                            && promoService.disableIfUnused(grant.getPromoCodeId()))
                    .ifPresent(grant -> {
                        series.end(WheelSeriesStatus.CANCELLED, clock.now());
                        auditService.log("REWARD_GRANT", grant.getId(), "WHEEL_REWARD_REVOKED", series.getUserId(),
                                Map.of("seriesId", series.getId().toString(), "objective", source.name(),
                                        "reference", reference, "promoCodeId", grant.getPromoCodeId().toString()));
                    });
        }
    }
}

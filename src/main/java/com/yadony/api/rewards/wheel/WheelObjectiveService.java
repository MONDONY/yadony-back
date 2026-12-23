package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.AuditService;
import com.yadony.api.promo.PromoService;
import com.yadony.api.rewards.wheel.WheelParcels.Parcel;
import com.yadony.api.rewards.wheel.config.ObjectiveConfig;
import com.yadony.api.rewards.wheel.config.ObjectiveType;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Objectifs qui donnent des chances à la roue normale, et leur annulation. Le réglage (roue, objectif, nombre de
 * chances) est lu au moment du fait : roue éteinte, compte bloqué ou mineur, rien n'est donné ni gardé en réserve. Le
 * pays n'est pas vérifié ici mais à chaque tour : l'acceptation d'un colis n'attend jamais Firebase, et des chances
 * données dans un pays fermé restent injouables puis expirent.
 *
 * <p>Références : le colis pour {@code PARCEL_SENT} ; {@code trajet:colis} pour {@code TRIP_FIRST_PARCEL}, afin
 * que l'annulation de ce colis, et de lui seul, rende l'objectif au trajet ; {@value #ONCE} pour les autres.
 *
 * <p>{@link PromoService} est injecté directement, même exception que {@link RewardGrantService} : le retrait du
 * code et l'annulation de sa série doivent être validés ensemble.
 */
@Service
public class WheelObjectiveService {

    static final String ONCE = "once";

    private static final Logger log = LoggerFactory.getLogger(WheelObjectiveService.class);

    private final WheelConfigService config;
    private final WheelSeriesService seriesService;
    private final WheelSeriesRepository seriesRepository;
    private final WheelSpinRepository spinRepository;
    private final RewardGrantRepository grantRepository;
    private final WheelParcels parcels;
    private final WheelEligibility eligibility;
    private final WheelTransactions transactions;
    private final PromoService promoService;
    private final AuditService auditService;
    private final WheelClock clock;

    public WheelObjectiveService(WheelConfigService config, WheelSeriesService seriesService,
                                 WheelSeriesRepository seriesRepository,
                                 WheelSpinRepository spinRepository, RewardGrantRepository grantRepository,
                                 WheelParcels parcels, WheelEligibility eligibility, WheelTransactions transactions,
                                 PromoService promoService, AuditService auditService, WheelClock clock) {
        this.config = config;
        this.seriesService = seriesService;
        this.seriesRepository = seriesRepository;
        this.spinRepository = spinRepository;
        this.grantRepository = grantRepository;
        this.parcels = parcels;
        this.eligibility = eligibility;
        this.transactions = transactions;
        this.promoService = promoService;
        this.auditService = auditService;
        this.clock = clock;
    }

    // ── Gagner ───────────────────────────────────────────────────────────────────

    /** Colis confirmé : une série pour l'expéditeur. */
    public void parcelSent(UUID bidId) {
        objective(ObjectiveType.PARCEL_SENT).ifPresent(o -> whenConfirmed(bidId, Parcel::senderId,
                p -> seriesService.grant(p.senderId(), WheelKind.NORMAL, WheelSeriesSource.PARCEL_SENT,
                        bidId.toString(), WheelAudience.SENDER, o.chances())));
    }

    /** Colis confirmé : une série pour le voyageur si c'est le premier de son trajet. */
    public void tripFirstParcel(UUID bidId) {
        objective(ObjectiveType.TRIP_FIRST_PARCEL).ifPresent(o -> whenConfirmed(bidId, Parcel::travelerId, p -> {
            if (!seriesRepository.existsNotGivenBack(p.travelerId(), WheelSeriesSource.TRIP_FIRST_PARCEL,
                    p.tripId() + ":")) {
                seriesService.grant(p.travelerId(), WheelKind.NORMAL, WheelSeriesSource.TRIP_FIRST_PARCEL,
                        tripReference(p), WheelAudience.TRAVELER, o.chances());
            }
        }));
    }

    /** Premier moyen de paiement ou de versement enregistré pendant que l'objectif est actif. */
    public void paymentMethodAdded(UUID userId) {
        objective(ObjectiveType.PAYMENT_METHOD_ADDED).ifPresent(o -> transactions.run(() -> {
            if (eligibility.lockIfMayEarn(userId, WheelKind.NORMAL)) {
                seriesService.grant(userId, WheelKind.NORMAL, WheelSeriesSource.PAYMENT_METHOD_ADDED, ONCE,
                        WheelAudience.ALL, o.chances());
            }
        }));
    }

    /**
     * Évalué à la lecture de la roue, une seule fois par compte : identité vérifiée, prénom et nom renseignés. Le
     * contact vérifié est déjà acquis : sans numéro vérifié, {@link WheelEligibility#player} ferme la roue. Un échec
     * est journalisé, jamais rendu à la lecture en cours ; la suivante réessaie.
     */
    void accountCompleted(UserEntity user, WheelPlayer player, LocalDateTime now) {
        try {
            if (user.getKycStatus() != KycStatus.VERIFIED || blank(user.getFirstName()) || blank(user.getLastName())
                    || WheelEligibility.gate(player, config.normal(), now) != WheelStatus.READY) {
                return;
            }
            objective(ObjectiveType.ACCOUNT_COMPLETED)
                    .filter(o -> !seriesRepository.existsByUserIdAndWheelAndSource(user.getId(), WheelKind.NORMAL,
                            WheelSeriesSource.ACCOUNT_COMPLETED))
                    .ifPresent(o -> transactions.run(() -> seriesService.grant(user.getId(),
                            WheelKind.NORMAL, WheelSeriesSource.ACCOUNT_COMPLETED, ONCE, WheelAudience.ALL,
                            o.chances())));
        } catch (RuntimeException e) {
            log.error("Roue : objectif « compte complété » non donné pour {} : {}", user.getId(), e.getMessage(), e);
        }
    }

    private Optional<ObjectiveConfig> objective(ObjectiveType type) {
        if (!Boolean.TRUE.equals(config.normal().active())) {
            return Optional.empty();
        }
        return config.objectives().stream()
                .filter(o -> o.type() == type && Boolean.TRUE.equals(o.active())).findFirst();
    }

    /**
     * Donne si le colis est toujours confirmé, relu et tenu en partage, puis sous le verrou du compte
     * ({@link WheelParcels#lock}). Jamais de chance avec soi-même.
     */
    private void whenConfirmed(UUID bidId, Function<Parcel, UUID> person, Consumer<Parcel> grant) {
        transactions.runRetrying(() -> parcels.lock(bidId)
                .filter(p -> p.confirmed() && !p.senderId().equals(p.travelerId())
                        && eligibility.lockIfMayEarn(person.apply(p), WheelKind.NORMAL))
                .ifPresent(grant));
    }

    private static String tripReference(Parcel p) {
        return p.tripId() + ":" + p.bidId();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    // ── Annuler ──────────────────────────────────────────────────────────────────

    /**
     * Colis terminé sans livraison, ou remboursé après : ses chances non jouées sont annulées, et le code gagné avec
     * elles est désactivé. S'il servait déjà à un autre envoi, celui-ci garde sa remise et la série reste gagnée ; le
     * code ne pourra simplement plus resservir. Un solde gagné, crédité ou en attente de l'être, n'est jamais repris.
     * Vaut même roue éteinte depuis. Rejouable sans effet.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = WheelTransactions.TIMEOUT_SECONDS)
    public void parcelCancelled(UUID bidId) {
        cancel(WheelSeriesSource.PARCEL_SENT, bidId.toString());
        parcels.find(bidId).ifPresent(p -> cancel(WheelSeriesSource.TRIP_FIRST_PARCEL, tripReference(p)));
        // Remboursé après la livraison : les chances de la roue en or aussi.
        GoldWheelService.SOURCES.forEach(source -> cancel(source, bidId.toString()));
    }

    /** À appeler dans une transaction. */
    void cancel(WheelSeriesSource source, String reference) {
        seriesService.cancelUnplayed(source, reference);
        // Lu après le verrou ci-dessus : un tour en cours est alors terminé, et son gain visible.
        for (WheelSeriesEntity series : seriesRepository.lockWon(source, reference)) {
            spinRepository.findBySeriesIdAndWonTrue(series.getId())
                    .flatMap(spin -> grantRepository.findByReference(spin.getId().toString()))
                    .filter(grant -> grant.getPromoCodeId() != null
                            && promoService.disable(grant.getPromoCodeId(), "WHEEL_PARCEL_CANCELLED"))
                    .ifPresent(grant -> {
                        series.end(WheelSeriesStatus.CANCELLED, clock.now());
                        auditService.log("REWARD_GRANT", grant.getId(), "WHEEL_REWARD_REVOKED", series.getUserId(),
                                Map.of("seriesId", series.getId().toString(), "objective", source.name(),
                                        "reference", reference, "promoCodeId", grant.getPromoCodeId().toString()));
                    });
        }
    }
}

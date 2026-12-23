package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.WheelParcels.Parcel;
import com.yadony.api.rewards.wheel.WheelParcels.Standing;
import com.yadony.api.rewards.wheel.config.GoldSourceConfig;
import com.yadony.api.rewards.wheel.config.GoldSourceType;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * Chances de la roue en or : gagnées à la livraison, gelées pendant un litige. Le réglage est lu au moment du fait :
 * roue ou source éteinte, rien n'est donné ni gardé en réserve. Comme pour les objectifs, le pays n'est vérifié qu'au
 * tour : une livraison n'attend jamais Firebase.
 *
 * <p>Toutes les séries nées d'un colis portent son id, celle du parrain comprise : un litige ou un remboursement de ce
 * colis les atteint ensemble. Un gain déjà joué n'est pas repris : le solde crédité reste au compte.
 */
@Service
public class GoldWheelService {

    static final List<WheelSeriesSource> SOURCES =
            List.of(WheelSeriesSource.PARCEL_DELIVERED, WheelSeriesSource.REFEREE_DELIVERED);

    private final WheelConfigService config;
    private final WheelSeriesService seriesService;
    private final WheelObjectiveService objectives;
    private final WheelEligibility eligibility;
    private final WheelParcels parcels;
    private final WheelTransactions transactions;

    public GoldWheelService(WheelConfigService config, WheelSeriesService seriesService,
                            WheelObjectiveService objectives, WheelEligibility eligibility, WheelParcels parcels,
                            WheelTransactions transactions) {
        this.config = config;
        this.seriesService = seriesService;
        this.objectives = objectives;
        this.eligibility = eligibility;
        this.parcels = parcels;
        this.transactions = transactions;
    }

    public void deliveredForSender(UUID bidId) {
        give(GoldSourceType.PARCEL_DELIVERED, bidId, Parcel::senderId, id -> WheelAudience.SENDER);
    }

    public void deliveredForTraveler(UUID bidId) {
        give(GoldSourceType.PARCEL_DELIVERED, bidId, Parcel::travelerId, id -> WheelAudience.TRAVELER);
    }

    /** Premier envoi livré d'un filleul. Le solde ne sert qu'à un voyageur : le public dépend de ses trajets. */
    public void refereeDelivered(UUID bidId, UUID referrerId) {
        give(GoldSourceType.REFEREE_DELIVERED, bidId, p -> referrerId,
                id -> parcels.hasPublishedTrip(id) ? WheelAudience.TRAVELER : WheelAudience.SENDER);
    }

    private void give(GoldSourceType type, UUID bidId, Function<Parcel, UUID> person,
                      Function<UUID, WheelAudience> audience) {
        if (!Boolean.TRUE.equals(config.gold().active())) {
            return;
        }
        config.goldSources().stream().filter(s -> s.type() == type && Boolean.TRUE.equals(s.active())).findFirst()
                .ifPresent(source -> transactions.runRetrying(() -> parcels.lock(bidId)
                        .filter(p -> p.delivered() && !p.senderId().equals(p.travelerId()) 
                                && parcels.standing(bidId).filter(s -> s != Standing.LOST).isPresent())
                        .ifPresent(p -> give(source, bidId, person.apply(p), audience))));
    }

    private void give(GoldSourceConfig source, UUID bidId, UUID userId, Function<UUID, WheelAudience> audience) {
        if (!eligibility.lockIfMayEarn(userId, WheelKind.GOLD)) {
            return;
        }
        WheelSeriesSource origin = WheelSeriesSource.of(source.type());
        seriesService.grant(userId, WheelKind.GOLD, origin, bidId.toString(), audience.apply(userId), source.chances());
        // Litige déjà ouvert : la série naît gelée.
        seriesService.align(List.of(origin), bidId);
    }

    /**
     * Litige ouvert : les chances non jouées de ce colis sont gelées. Un événement republié pour un litige déjà clos ne
     * gèle rien. Un litige de déclaration peut n'être enregistré qu'après cette annonce, par un autre écouteur : quand
     * aucun litige de ce type n'existe encore, on gèle sans attendre. Le cas restant (un ancien litige du même type
     * masque le nouveau) est rattrapé à la lecture et au tour, qui relisent l'état du colis.
     */
    public void disputeOpened(UUID bidId, String type) {
        if (!parcels.hasGoldSeries(bidId)) {
            return;
        }
        transactions.runRetrying(() -> {
            boolean clear = seriesService.align(SOURCES, bidId).filter(s -> s == Standing.CLEAR).isPresent();
            if (clear && !parcels.hasDispute(bidId, type)) {
                seriesService.suspend(SOURCES, bidId.toString());
            }
        });
    }

    /**
     * Litige clos. Issue contraire à la livraison ({@link Standing#LOST}) : comme un remboursement, les chances sont
     * annulées et un code jamais utilisé est désactivé. Sinon les chances sont rendues, sauf si un autre litige est
     * déjà enregistré comme ouvert. Un litige enregistré juste après n'est pas vu ici ; aucun tour ne passe pour
     * autant, l'état du colis est relu dans la transaction de chaque tour ({@link WheelSeriesService#refresh}).
     */
    public void disputeClosed(UUID bidId) {
        if (!parcels.hasGoldSeries(bidId)) {
            return;
        }
        transactions.runRetrying(() -> {
            if (seriesService.align(SOURCES, bidId).filter(s -> s == Standing.LOST).isPresent()) {
                objectives.cancel(SOURCES, bidId.toString());
            }
        });
    }
}

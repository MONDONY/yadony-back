package com.yadony.api.rewards;

import com.yadony.api.admin.AdminBidAmounts;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.CommissionRateResolver;
import com.yadony.api.common.commission.CommissionCalculator;
import com.yadony.api.common.commission.CommissionGridService;
import com.yadony.api.common.commission.CommissionReductions;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidGridItemRepository;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.payments.currency.ExchangeRateService;
import com.yadony.api.payments.currency.SupportedCurrency;
import com.yadony.api.payments.wallet.WalletTransactionRepository;
import com.yadony.api.payments.wallet.WalletTransactionType;
import com.yadony.api.promo.PromoCodeOrigin;
import com.yadony.api.promo.PromoRedemptionEntity;
import com.yadony.api.promo.PromoRedemptionRepository;
import com.yadony.api.rewards.wheel.RewardGrantRepository;
import com.yadony.api.voucher.CommissionVoucherEntity;
import com.yadony.api.voucher.CommissionVoucherRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Budget mensuel des récompenses, parrainage et roue réunis. Une seule définition de la dépense, partagée par la
 * page Récompenses de l'admin, l'alerte de budget et le tirage de la roue : soldes du parrainage + soldes de la
 * roue + frais Yadony abandonnés par les codes utilisés, sur le mois de Paris.
 *
 * <p>Un solde de roue compte dès le gain ({@code reward_grants}), pas à son crédit : deux tours qui se suivent ne
 * peuvent pas dépenser deux fois le même reste, même si le crédit tarde.
 *
 * <p>Dépendances : ce calcul croise des dépôts de plusieurs paquets (colis, trajets, comptes, bons, portefeuille) et
 * {@link AdminBidAmounts}, en lecture seule, comme le suivi admin dont il est issu. Aucun service qui écrit n'est
 * injecté ; le crédit de solde, lui, passe par un événement.
 *
 * <p>Le calcul est volontairement SANS {@code @Transactional}, et n'appelle aucun bean transactionnel qui lève une
 * erreur métier : un colis incalculable est ignoré, alors qu'une exception levée à travers un tel bean marquerait la
 * transaction du tour à annuler malgré le {@code catch}.
 */
@Service
public class RewardBudgetService {

    private static final Logger log = LoggerFactory.getLogger(RewardBudgetService.class);
    private static final String EUR = "EUR";
    /** Codes dont la remise est une récompense : tous sauf ceux de l'admin. */
    private static final List<String> REWARD_ORIGINS = Stream.of(PromoCodeOrigin.values())
            .filter(o -> o != PromoCodeOrigin.ADMIN).map(Enum::name).toList();

    /** Codes gagnés à la roue, normale ou en or. */
    public static final List<String> WHEEL_ORIGINS =
            List.of(PromoCodeOrigin.WHEEL.name(), PromoCodeOrigin.WHEEL_GOLD.name());

    private final RewardSettingsRepository settings;
    private final WalletTransactionRepository walletTransactions;
    private final RewardGrantRepository grants;
    private final PromoRedemptionRepository redemptions;
    private final BidRepository bids;
    private final BidGridItemRepository gridItems;
    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final CommissionVoucherRepository vouchers;
    private final CommissionGridService grids;
    private final CommissionRateResolver rates;
    private final ExchangeRateService exchangeRates;

    public RewardBudgetService(RewardSettingsRepository settings, WalletTransactionRepository walletTransactions,
                               RewardGrantRepository grants, PromoRedemptionRepository redemptions, BidRepository bids,
                               BidGridItemRepository gridItems, AnnouncementRepository announcements,
                               UserRepository users, CommissionVoucherRepository vouchers, CommissionGridService grids,
                               CommissionRateResolver rates, ExchangeRateService exchangeRates) {
        this.settings = settings;
        this.walletTransactions = walletTransactions;
        this.grants = grants;
        this.redemptions = redemptions;
        this.bids = bids;
        this.gridItems = gridItems;
        this.announcements = announcements;
        this.users = users;
        this.vouchers = vouchers;
        this.grids = grids;
        this.rates = rates;
        this.exchangeRates = exchangeRates;
    }

    /**
     * Verrouille les réglages jusqu'à la fin de la transaction : les tours qui peuvent donner du solde passent l'un
     * après l'autre, et {@link #remaining} relu ensuite voit les gains déjà validés. Toujours le DERNIER verrou pris
     * (ordre dans {@code WheelSpinService}).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lock() {
        settings.findForUpdate(RewardSettingsEntity.SINGLETON_ID);
    }

    /**
     * Budget du mois moins sa dépense, négatif s'il est dépassé ; vide sans budget (aucune limite). Zéro si la dépense
     * n'est pas connue en entier (taux de change absent) : dans le doute, la roue n'offre plus de solde.
     */
    public Optional<BigDecimal> remaining(ParisMonth month) {
        return settings.findMonthlyBudgetEur().map(budget -> {
            RewardSpending spending = spending(month);
            return spending.complete() ? budget.subtract(spending.total()) : BigDecimal.ZERO;
        });
    }

    public RewardSpending spending(ParisMonth month) {
        // Le solde des récompenses est toujours en euros (ReferralService#REWARD_WALLET_CURRENCY, PrizeConfig).
        BigDecimal wallet = walletTransactions.sumByTypeAndCurrency(WalletTransactionType.REFERRAL_REWARD, EUR,
                month.start(), month.end()).add(grants.sumWalletGranted(month.startUtc(), month.endUtc()));
        WaivedFees waived = waivedFees(
                redemptions.findActiveRedemptions(REWARD_ORIGINS, month.startUtc(), month.endUtc()));
        return new RewardSpending(wallet.setScale(2, RoundingMode.HALF_UP), waived.eur(), waived.failure());
    }

    /** Part de {@link RewardSpending#waivedFees} qui vient des codes de la roue. */
    public BigDecimal wheelWaivedFees(ParisMonth month) {
        return waivedFees(redemptions.findActiveRedemptions(WHEEL_ORIGINS, month.startUtc(), month.endUtc())).eur();
    }

    private record WaivedFees(BigDecimal eur, RewardSpending.Failure failure) {
    }

    private WaivedFees waivedFees(List<PromoRedemptionEntity> used) {
        if (used.isEmpty()) {
            return new WaivedFees(BigDecimal.ZERO.setScale(2), null);
        }
        List<UUID> bidIds = used.stream().map(PromoRedemptionEntity::getBidId).distinct().toList();
        Map<UUID, BidEntity> bidById = byId(bids.findAllById(bidIds), BidEntity::getId);
        Map<UUID, AnnouncementEntity> tripById = byId(announcements.findAllById(bidById.values().stream()
                .map(BidEntity::getAnnouncementId).distinct().toList()), AnnouncementEntity::getId);
        Map<UUID, UserEntity> userById = byId(users.findAllById(Stream.concat(
                        bidById.values().stream().map(BidEntity::getSenderId),
                        tripById.values().stream().map(AnnouncementEntity::getTravelerId))
                .filter(Objects::nonNull).distinct().toList()), UserEntity::getId);
        Map<UUID, BigDecimal> gridNets = AdminBidAmounts.gridNetByBid(gridItems.findByBidIdIn(bidIds));
        List<CommissionVoucherEntity> consumed = vouchers.findByConsumedOnBidIdIn(bidIds);

        BigDecimal total = BigDecimal.ZERO;
        List<UUID> skipped = new ArrayList<>();
        List<UUID> failed = new ArrayList<>();
        RuntimeException firstFailure = null;
        for (UUID bidId : bidIds) {
            try {
                BidEntity bid = bidById.get(bidId);
                AnnouncementEntity trip = bid == null ? null : tripById.get(bid.getAnnouncementId());
                BigDecimal net = bid == null ? null : AdminBidAmounts.netOf(bid, trip, gridNets.get(bidId));
                if (net == null || bid.getCommissionRate() == null) {
                    skipped.add(bidId);
                    continue;
                }
                BigDecimal override = overrideRate(bid, trip, userById);
                total = total.add(waivedEur(bid, net, override, voucherFactor(bid, consumed)));
            } catch (RuntimeException e) {
                skipped.add(bidId);
                failed.add(bidId);
                if (firstFailure == null) {
                    firstFailure = e;
                }
            }
        }
        if (!skipped.isEmpty()) {
            // Lu à chaque affichage de la roue : pas de WARN ici, admin/RewardBudgetAlertJob alerte une fois par jour.
            log.debug("Budget des récompenses : frais abandonnés incalculables pour {} colis, ignorés : {}",
                    skipped.size(), skipped, firstFailure);
        }
        // Un colis sans prix calculable ne donne aucune remise ; un calcul en échec, si : la dépense est alors inconnue.
        return new WaivedFees(total.setScale(2, RoundingMode.HALF_UP),
                firstFailure == null ? null : new RewardSpending.Failure(List.copyOf(failed), firstFailure));
    }

    /** Commission sans le code moins commission facturée, jamais négative, en euros. */
    private BigDecimal waivedEur(BidEntity bid, BigDecimal net, BigDecimal override, BigDecimal voucher) {
        SupportedCurrency currency = SupportedCurrency.fromCodeOrDefault(bid.getCurrency());
        BigDecimal withoutCode;
        if (bid.getCommissionGridId() != null) {
            withoutCode = CommissionCalculator.compute(net, currency, grids.require(bid.getCommissionGridId()),
                    CommissionReductions.frozen(override, voucher)).commission();
        } else {
            BigDecimal rate = override == null ? rates.globalRate() : override.min(rates.globalRate());
            BigDecimal commission = net.multiply(rate);
            withoutCode = (voucher == null ? commission : commission.multiply(voucher))
                    .setScale(currency.minorUnit(), RoundingMode.HALF_UP);
        }
        BigDecimal charged = net.multiply(bid.getCommissionRate()).setScale(currency.minorUnit(), RoundingMode.HALF_UP);
        return exchangeRates.convert(withoutCode.subtract(charged).max(BigDecimal.ZERO), bid.getCurrency(), EUR);
    }

    /** Taux spécial figé sur le colis, sinon le plus bas des taux spéciaux du voyageur et de l'expéditeur. */
    private static BigDecimal overrideRate(BidEntity bid, AnnouncementEntity trip, Map<UUID, UserEntity> userById) {
        if (bid.getCommissionOverrideRate() != null) {
            return bid.getCommissionOverrideRate();
        }
        return Stream.of(bid.getSenderId(), trip == null ? null : trip.getTravelerId())
                .filter(Objects::nonNull)
                .map(userById::get).filter(Objects::nonNull)
                .map(UserEntity::getCommissionRateOverride).filter(Objects::nonNull)
                .min(BigDecimal::compareTo).orElse(null);
    }

    /**
     * Bon de l'expéditeur figé sur le colis, sinon celui réellement consommé pour lui. Jamais un bon encore
     * disponible : il n'a rien retiré à ce colis.
     */
    private static BigDecimal voucherFactor(BidEntity bid, List<CommissionVoucherEntity> consumed) {
        if (bid.getCommissionVoucherFactor() != null) {
            return bid.getCommissionVoucherFactor();
        }
        return consumed.stream().filter(v -> bid.getId().equals(v.getConsumedOnBidId())
                && v.getUserId().equals(bid.getSenderId())).map(CommissionVoucherEntity::getFactor)
                .findFirst().orElse(null);
    }

    private static <T> Map<UUID, T> byId(List<T> rows, Function<T, UUID> id) {
        return rows.stream().collect(Collectors.toMap(id, Function.identity()));
    }
}

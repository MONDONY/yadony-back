package com.yadony.api.admin;

import com.yadony.api.admin.dto.RewardStatsResponse;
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
import com.yadony.api.promo.PromoCodeRepository;
import com.yadony.api.promo.PromoRedemptionEntity;
import com.yadony.api.promo.PromoRedemptionRepository;
import com.yadony.api.referral.ReferralInvitationRepository;
import com.yadony.api.rewards.RewardSettingsService;
import com.yadony.api.voucher.CommissionVoucherEntity;
import com.yadony.api.voucher.CommissionVoucherRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Suivi mensuel des récompenses de parrainage (page Récompenses de la console, alerte de budget).
 *
 * <p>Volontairement SANS {@code @Transactional} : un colis dont le calcul échoue est ignoré, alors qu'une
 * exception levée par un bean transactionnel marquerait toute la transaction à annuler malgré le {@code catch}.
 */
@Service
public class AdminRewardStatsService {

    private static final Logger log = LoggerFactory.getLogger(AdminRewardStatsService.class);
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final String EUR = "EUR";

    private final RewardSettingsService settings;
    private final WalletTransactionRepository walletTransactions;
    private final PromoCodeRepository promoCodes;
    private final PromoRedemptionRepository redemptions;
    private final ReferralInvitationRepository invitations;
    private final BidRepository bids;
    private final BidGridItemRepository gridItems;
    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final CommissionVoucherRepository vouchers;
    private final CommissionGridService grids;
    private final CommissionRateResolver rates;
    private final ExchangeRateService exchangeRates;

    public AdminRewardStatsService(RewardSettingsService settings, WalletTransactionRepository walletTransactions,
                                   PromoCodeRepository promoCodes, PromoRedemptionRepository redemptions,
                                   ReferralInvitationRepository invitations, BidRepository bids,
                                   BidGridItemRepository gridItems, AnnouncementRepository announcements,
                                   UserRepository users, CommissionVoucherRepository vouchers,
                                   CommissionGridService grids, CommissionRateResolver rates,
                                   ExchangeRateService exchangeRates) {
        this.settings = settings;
        this.walletTransactions = walletTransactions;
        this.promoCodes = promoCodes;
        this.redemptions = redemptions;
        this.invitations = invitations;
        this.bids = bids;
        this.gridItems = gridItems;
        this.announcements = announcements;
        this.users = users;
        this.vouchers = vouchers;
        this.grids = grids;
        this.rates = rates;
        this.exchangeRates = exchangeRates;
    }

    /** Suivi du mois calendaire {@code month}, heure de Paris ; {@code null} = le mois en cours. */
    public RewardStatsResponse stats(YearMonth month) {
        YearMonth m = month != null ? month : YearMonth.now(PARIS);
        Instant fromInstant = m.atDay(1).atStartOfDay(PARIS).toInstant();
        Instant toInstant = m.plusMonths(1).atDay(1).atStartOfDay(PARIS).toInstant();
        // Horodatages stockés en UTC, sans fuseau.
        LocalDateTime from = LocalDateTime.ofInstant(fromInstant, ZoneOffset.UTC);
        LocalDateTime to = LocalDateTime.ofInstant(toInstant, ZoneOffset.UTC);

        List<PromoRedemptionEntity> used = redemptions.findActiveReferralRedemptions(from, to);
        // Le crédit de parrainage est toujours en euros (ReferralService#REWARD_WALLET_CURRENCY).
        BigDecimal walletGranted = walletTransactions.sumByTypeAndCurrency(
                WalletTransactionType.REFERRAL_REWARD, EUR, fromInstant, toInstant).setScale(2, RoundingMode.HALF_UP);
        BigDecimal waived = waivedFeesEur(used);

        return new RewardStatsResponse(m.toString(), settings.get().getMonthlyBudgetEur(),
                walletGranted.add(waived), walletGranted, waived,
                (int) promoCodes.countReferralCodesCreated(from, to), used.size(),
                (int) invitations.countRefereesSignedUp(from, to),
                (int) invitations.countFirstDeliveries(from, to));
    }

    // ── Frais abandonnés ─────────────────────────────────────────────────────

    private BigDecimal waivedFeesEur(List<PromoRedemptionEntity> used) {
        List<UUID> bidIds = used.stream().map(PromoRedemptionEntity::getBidId).distinct().toList();
        Map<UUID, BidEntity> bidById = byId(bids.findAllById(bidIds), BidEntity::getId);
        Map<UUID, AnnouncementEntity> tripById = byId(announcements.findAllById(bidById.values().stream()
                .map(BidEntity::getAnnouncementId).distinct().toList()), AnnouncementEntity::getId);
        Map<UUID, UserEntity> userById = byId(users.findAllById(Stream.concat(
                        bidById.values().stream().map(BidEntity::getSenderId),
                        tripById.values().stream().map(AnnouncementEntity::getTravelerId))
                .filter(Objects::nonNull).distinct().toList()), UserEntity::getId);
        Map<UUID, BigDecimal> gridNets = AdminBidAmounts.gridNetByBid(gridItems.findByBidIdIn(bidIds));

        BigDecimal total = BigDecimal.ZERO;
        List<UUID> skipped = new ArrayList<>();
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
                total = total.add(waivedEur(bid, net, override));
            } catch (RuntimeException e) {
                skipped.add(bidId);
                if (firstFailure == null) {
                    firstFailure = e;
                }
            }
        }
        if (!skipped.isEmpty()) {
            log.warn("Suivi des récompenses : frais abandonnés incalculables pour {} colis, ignorés : {}",
                    skipped.size(), skipped, firstFailure);
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    /** Commission sans le code moins commission facturée, jamais négative, en euros. */
    private BigDecimal waivedEur(BidEntity bid, BigDecimal net, BigDecimal override) {
        SupportedCurrency currency = SupportedCurrency.fromCodeOrDefault(bid.getCurrency());
        BigDecimal voucher = voucherFactor(bid);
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
    private BigDecimal voucherFactor(BidEntity bid) {
        if (bid.getCommissionVoucherFactor() != null) {
            return bid.getCommissionVoucherFactor();
        }
        return vouchers.findByConsumedOnBidIdAndUserId(bid.getId(), bid.getSenderId())
                .map(CommissionVoucherEntity::getFactor).orElse(null);
    }

    private static <T> Map<UUID, T> byId(List<T> rows, Function<T, UUID> id) {
        return rows.stream().collect(Collectors.toMap(id, Function.identity()));
    }
}

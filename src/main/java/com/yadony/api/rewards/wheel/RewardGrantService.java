package com.yadony.api.rewards.wheel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.common.rewards.WheelWalletRewardWonEvent;
import com.yadony.api.payments.currency.SupportedCurrency;
import com.yadony.api.promo.PromoCodeEntity;
import com.yadony.api.promo.PromoCodeOrigin;
import com.yadony.api.promo.PromoDiscount;
import com.yadony.api.promo.PromoService;
import com.yadony.api.rewards.wheel.config.PrizeConfig;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Écrit les gains de la roue, dans la transaction du tour. {@link PromoService} est injecté directement, comme
 * dans {@code referral/ReferralService} : l'id et le code doivent être connus dans la même transaction.
 */
@Service
public class RewardGrantService {

    private static final String CODE_LABEL = "ROUE";

    /** Un gain et le code à montrer. */
    public record GrantedCode(RewardGrantEntity grant, String code) {
    }

    private final RewardGrantRepository repository;
    private final PromoService promoService;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper mapper;

    public RewardGrantService(RewardGrantRepository repository, PromoService promoService,
                              ApplicationEventPublisher eventPublisher, ObjectMapper mapper) {
        this.repository = repository;
        this.promoService = promoService;
        this.eventPublisher = eventPublisher;
        this.mapper = mapper;
    }

    /**
     * Crée le code personnel d'un lot {@code FEE_CODE} et son gain. {@code (source, reference)} est unique en
     * base : le même tour ne paie jamais deux fois.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public GrantedCode grantCode(UUID userId, String firstName, PromoCodeOrigin source, String reference,
                                 PrizeConfig prize, LocalDateTime now) {
        LocalDateTime expiresAt = now.plusDays(prize.validityDays());
        PromoCodeEntity promo = promoService.createPersonalCode(userId,
                PromoService.personalCodePrefix(CODE_LABEL, firstName),
                PromoDiscount.commissionPercent(BigDecimal.valueOf(prize.percent()).movePointLeft(2)), expiresAt,
                source);
        RewardGrantEntity grant = repository.save(RewardGrantEntity.code(userId, source, reference, prize.percent(),
                promo.getId(), snapshot(prize), now, expiresAt));
        return new GrantedCode(grant, promo.getCode());
    }

    /**
     * Enregistre un gain en solde et annonce son crédit ({@link WheelWalletRewardWonEvent}, traité après le commit
     * par {@code payments/wallet}). Le gain ne dépend pas du crédit : s'il échoue, il est rattrapé.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public RewardGrantEntity grantWallet(UUID userId, PromoCodeOrigin source, String reference, PrizeConfig prize,
                                         LocalDateTime now) {
        RewardGrantEntity grant = repository.save(RewardGrantEntity.wallet(userId, source, reference,
                prize.amount().setScale(2, RoundingMode.HALF_UP), SupportedCurrency.EUR.name(), snapshot(prize), now));
        eventPublisher.publishEvent(new WheelWalletRewardWonEvent(grant.getId(), userId, grant.getAmount(),
                grant.getCurrency()));
        return grant;
    }

    /** Le lot tel que réglé au moment du tirage. */
    String snapshot(PrizeConfig prize) {
        try {
            return mapper.writeValueAsString(prize);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Lot non sérialisable", e);
        }
    }
}

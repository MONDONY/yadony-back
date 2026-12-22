package com.yadony.api.referral;

import com.yadony.api.promo.PromoDiscountKind;

import java.math.BigDecimal;

/**
 * Conditions de la récompense d'une invitation, telles que figées quand elle est devenue disponible.
 *
 * <p>Une récompense rendue disponible par la version précédente de l'application (déploiement en
 * continu) n'a pas de colonnes figées : elle retombe sur les conditions historiques, celles qui valaient
 * avant les réglages en base. C'est le seul endroit où elles sont écrites.
 */
record FrozenRewardTerms(BigDecimal walletAmount, PromoDiscountKind discountKind, int discountPercent,
                         int validityMonths) {

    static final BigDecimal HISTORICAL_WALLET_AMOUNT = new BigDecimal("5.00");
    static final PromoDiscountKind HISTORICAL_DISCOUNT_KIND = PromoDiscountKind.PRICE_PERCENT;
    static final int HISTORICAL_DISCOUNT_PERCENT = 5;
    static final int HISTORICAL_VALIDITY_MONTHS = 6;

    static FrozenRewardTerms of(ReferralInvitationEntity invitation) {
        return new FrozenRewardTerms(
                invitation.getRewardWalletAmount() != null ? invitation.getRewardWalletAmount() : HISTORICAL_WALLET_AMOUNT,
                invitation.getRewardDiscountKind() != null ? invitation.getRewardDiscountKind() : HISTORICAL_DISCOUNT_KIND,
                invitation.getRewardDiscountPercent() != null ? invitation.getRewardDiscountPercent() : HISTORICAL_DISCOUNT_PERCENT,
                invitation.getRewardValidityMonths() != null ? invitation.getRewardValidityMonths() : HISTORICAL_VALIDITY_MONTHS);
    }
}

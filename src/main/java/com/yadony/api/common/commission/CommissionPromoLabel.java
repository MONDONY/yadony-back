package com.yadony.api.common.commission;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.promo.PromoDiscountKind;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Libellé du code promo des devis (bids, demandes, fils) : source unique, pour que
 * les écrans annoncent la même remise, sous grille comme sans grille.
 *
 * <p>Un code {@link PromoDiscountKind#COMMISSION_PERCENT} annonce la part des frais Yadony qu'il fait
 * économiser (« n % de réduction sur les frais Yadony »), pas des points de commission : « 80 % » des
 * frais de 5 % ne valent pas « 4 % de réduction ». Les autres types gardent le libellé historique.
 */
public final class CommissionPromoLabel {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private CommissionPromoLabel() { }

    /**
     * Sous grille : mesuré sur l'écart réel de commission en montant, car le code ne retranche pas des
     * points fixes (minimum, tranches). Arrondi vers le bas.
     * <ul>
     *   <li>{@link PromoDiscountKind#COMMISSION_PERCENT} : écart rapporté à la commission sans code ;</li>
     *   <li>autres types : écart rapporté au net (« Code X : n % de réduction », en points de commission).</li>
     * </ul>
     *
     * @param kind     sens du code ({@code null} traité comme les points historiques).
     * @param base     devis sans le code (mêmes autres réductions).
     * @param withCode devis avec le code.
     * @return {@code null} quand le code n'a pas d'effet ({@link CommissionResult#promoEffective()} faux).
     */
    public static String of(Messages messages, String code, PromoDiscountKind kind, CommissionResult base,
                            CommissionResult withCode) {
        if (!withCode.promoEffective()) {
            return null;
        }
        BigDecimal saved = base.commission().subtract(withCode.commission());
        if (kind == PromoDiscountKind.COMMISSION_PERCENT) {
            return feeLabel(messages, code, share(saved, base.commission()));
        }
        return messages.get("quote.promo-label", code.toUpperCase(), share(saved, withCode.net()));
    }

    /**
     * Sans grille (taux unique) : mêmes règles, à partir du taux de base et du taux final.
     * {@link PromoDiscountKind#COMMISSION_PERCENT} : écart rapporté au taux de base ; autres types : écart
     * en points de commission.
     */
    public static String ofRates(Messages messages, String code, PromoDiscountKind kind, BigDecimal baseRate,
                                 BigDecimal finalRate) {
        BigDecimal saved = baseRate.subtract(finalRate).max(BigDecimal.ZERO);
        if (kind == PromoDiscountKind.COMMISSION_PERCENT) {
            return feeLabel(messages, code, share(saved, baseRate));
        }
        return messages.get("quote.promo-label", code.toUpperCase(), saved.multiply(HUNDRED).longValue());
    }

    private static String feeLabel(Messages messages, String code, long percent) {
        return messages.get("quote.promo-label-fee", code.toUpperCase(), percent);
    }

    /** {@code part / whole} en pourcentage entier, arrondi vers le bas ; 0 si {@code whole} est nul. */
    private static long share(BigDecimal part, BigDecimal whole) {
        if (whole.signum() == 0) {
            return 0;
        }
        return part.multiply(HUNDRED).divide(whole, 0, RoundingMode.DOWN).longValue();
    }
}

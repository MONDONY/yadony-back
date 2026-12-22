package com.yadony.api.referral;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Un filleul du parrain connecté (GET /me/referral/referees, POST .../choose).
 * Jamais de téléphone : seulement le prénom et l'initiale du nom.
 *
 * @param invitationId     identifiant à passer à {@code POST /me/referral/rewards/{id}/choose}.
 * @param displayName      « Awa D. », {@code null} si le filleul n'a pas de prénom.
 * @param signedUpAt       date d'utilisation du code (inscription du filleul).
 * @param status           {@code SIGNED_UP}, {@code FIRST_DELIVERY} ou {@code REWARDED}.
 * @param rewardStatus     {@code NONE}, {@code AVAILABLE} ou {@code CHOSEN}.
 * @param rewardChoice     {@code WALLET_CREDIT}, {@code DISCOUNT_CODE}, {@code COMMISSION_VOUCHER}
 *                         (historique) ou {@code null} tant que rien n'est choisi.
 * @param rewardAvailableAt date à laquelle la récompense est devenue disponible.
 * @param rewardChosenAt   date du choix.
 * @param walletAmount     montant crédité si {@code WALLET_CREDIT}, sinon {@code null}.
 * @param walletCurrency   devise du crédit si {@code WALLET_CREDIT}, sinon {@code null}.
 * @param discountCode     code personnel si {@code DISCOUNT_CODE}, sinon {@code null}.
 * @param offeredFeeDiscountPercent part des frais offerte par la récompense « code » promise (conditions
 *                         figées), seulement pour {@code AVAILABLE} et en remise sur les frais, sinon {@code null}.
 * @param offeredWalletAmount montant de la récompense « solde » promise (conditions figées), seulement
 *                         pour {@code AVAILABLE}, sinon {@code null}. Ne remplace pas {@code walletAmount},
 *                         qui n'est rempli qu'une fois le solde choisi.
 * @param capped           {@code true} si le premier envoi est livré mais que le parrain avait atteint son
 *                         plafond de filleuls : aucune récompense. {@code rewardStatus} vaut alors
 *                         {@code NONE} (les versions publiées de l'app ne connaissent pas {@code CAPPED}).
 * @param offeredDiscountPercent remise du code « récompense » promise, en pourcentage du prix (équivalent
 *                         honnête en remise sur les frais), depuis les conditions figées ; seulement pour
 *                         {@code AVAILABLE}, sinon {@code null}.
 * @param offeredValidityMonths validité du code promis, en mois (conditions figées) ; seulement pour
 *                         {@code AVAILABLE}, sinon {@code null}.
 */
public record ReferralRefereeResponse(
        UUID invitationId,
        String displayName,
        LocalDateTime signedUpAt,
        String status,
        ReferralRewardStatus rewardStatus,
        ReferralRewardChoice rewardChoice,
        LocalDateTime rewardAvailableAt,
        LocalDateTime rewardChosenAt,
        BigDecimal walletAmount,
        String walletCurrency,
        DiscountCode discountCode,
        Integer offeredFeeDiscountPercent,
        BigDecimal offeredWalletAmount,
        boolean capped,
        Integer offeredDiscountPercent,
        Integer offeredValidityMonths
) {

    /**
     * @param code      code à saisir au paiement (ex. {@code MERCI-ABOU-7K2F}).
     * @param percent   remise en pourcentage du prix payé (5 = 5 %). Pour un code en remise sur les frais :
     *                  l'équivalent en pourcentage du prix (arrondi vers le bas, au moins 1), seul sens que
     *                  les versions publiées de l'app savent afficher.
     * @param expiresAt fin de validité (UTC).
     * @param used      déjà utilisé sur un envoi (rendu s'il est annulé sans livraison).
     * @param expired   validité dépassée.
     * @param feePercent part des frais Yadony offerte (80 = 80 %), seulement pour un code en remise sur les
     *                  frais, sinon {@code null}.
     */
    public record DiscountCode(String code, int percent, LocalDateTime expiresAt, boolean used, boolean expired,
                               Integer feePercent) {}
}

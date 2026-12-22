package com.yadony.api.referral;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Response DTO for GET /me/referral.
 *
 * <p>Les conditions annoncées (montant du solde, remise, plafond de filleuls) sont les réglages en base
 * (admin, {@code reward_settings}), relus à chaque appel : elles peuvent changer entre deux écrans.
 * Remise sur les frais Yadony : {@code rewardDiscountPercent} reste un « % du prix », seul sens connu des
 * versions publiées de l'app, et porte alors l'équivalent honnête en prix
 * ({@link FeeDiscountEquivalent}, indicatif) ; le vrai pourcentage des frais est dans
 * {@code rewardFeeDiscountPercent}, absent en mode prix. Les champs absents ne sont pas sérialisés.
 *
 * <p>Compteurs (V321) : {@code totalInvited} compte toutes les invitations,
 * {@code signedUp} celles dont le filleul a un compte (cumulatif : un filleul qui a
 * déjà envoyé reste inscrit), {@code firstDelivery} celles dont le filleul a eu un
 * premier envoi livré, {@code rewarded} celles dont le parrain a reçu sa récompense et
 * {@code pendingRewardCount} celles dont la récompense attend son choix
 * ({@code firstDelivery = rewarded + pendingRewardCount}).
 *
 * <p>Les champs de bon ({@code activeVoucherCount}, {@code voucherFactor},
 * {@code nextVoucherExpiresAt}) sont gardés pour les versions de l'app qui les lisent :
 * le parrainage n'octroie plus de bon, mais ceux déjà octroyés restent consommables.
 */
public record MyReferralResponse(
        String code,
        String shareUrl,
        int totalInvited,
        int signedUp,
        int rewarded,
        boolean hasBeenReferred,
        /** Nombre de bons octroyés (avant V321) et pas encore consommés ni expirés. */
        int activeVoucherCount,
        /** Facteur des bons de commission ({@code yadony.voucher.factor}). */
        BigDecimal voucherFactor,
        /** Expiration du bon actif le plus proche, {@code null} si aucun bon actif. */
        LocalDateTime nextVoucherExpiresAt,
        /** Filleuls dont le premier envoi a été livré (récompense choisie ou à choisir). */
        int firstDelivery,
        /** Récompenses disponibles, en attente du choix du parrain. */
        int pendingRewardCount,
        /** Montant de la récompense « solde » en vigueur (réglage admin). */
        BigDecimal rewardWalletAmount,
        /** Devise du crédit de solde (EUR). */
        String rewardWalletCurrency,
        /**
         * Remise du code personnel, en pourcentage du prix payé (5 = 5 %). En mode « frais » : l'équivalent
         * en pourcentage du prix de la remise sur les frais, arrondi vers le bas, au moins 1.
         */
        int rewardDiscountPercent,
        /** Part des frais Yadony offerte par le code du parrain (80 = 80 %) ; {@code null} en mode prix. */
        Integer rewardFeeDiscountPercent,
        /** Part des frais Yadony offerte par le code de bienvenue du filleul ; {@code null} en mode prix. */
        Integer welcomeFeeDiscountPercent,
        /** Nombre maximal de filleuls récompensés par parrain (réglage admin). */
        Integer maxRewardedReferees,
        /** Validité des codes (parrain et filleul) du barème courant, en mois. */
        Integer codeValidityMonths,
        /**
         * Remise du code de bienvenue du filleul, en pourcentage du prix payé (même lecture que
         * {@code rewardDiscountPercent} : équivalent honnête en mode « frais »).
         */
        Integer welcomeDiscountPercent
) {}

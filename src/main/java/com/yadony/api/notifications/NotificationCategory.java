package com.yadony.api.notifications;

import java.util.Set;

/**
 * Famille d'une notification, telle que l'app la range.
 *
 * <p>Le critère est le comportement, pas le domaine : colis, trajets et paiements
 * sont urgents et actionnables, donc fusionnés par date dans le feed. Seule
 * {@link #ANNONCE} en sort, dans une boîte à part : une annonce plateforme n'est
 * ni urgente ni courte, et son texte n'existe nulle part ailleurs que dans la
 * notification elle-même (d'où {@code fullBody}).
 *
 * <p>Un type inconnu retombe sur {@link #COLIS} : il reste visible dans le feed.
 * Le pire serait qu'un nouveau type disparaisse dans la boîte des annonces.
 *
 * <p>La migration {@code V238} porte la même table, en SQL, pour le backfill.
 * Toute modification ici doit y être reportée pour les lignes déjà en base.
 */
public enum NotificationCategory {

    COLIS("colis"),
    TRAJETS("trajets"),
    PAIEMENTS("paiements"),
    ANNONCE("annonce");

    private static final Set<String> ANNONCES = Set.of(
            "ADMIN_BROADCAST", "SYSTEM", "ADMIN_WARNING", "MESSAGING_MUTED",
            "ACCOUNT_DELETION_CANCELLED", "REPORT_RESOLVED",
            "GP_PRO_APPROVED", "GP_PRO_REJECTED", "GP_PRO_REVOKED", "TRAVELER_STATUS_CONFIRMATION",
            // Justificatif de société : décision et rappels, rangés avec les décisions GP Pro.
            "COMPANY_PROOF_ACCEPTED", "COMPANY_PROOF_REFUSED", "COMPANY_PROOF_REMINDER",
            // DAC7 (lot 3b) : demande du numéro fiscal et récapitulatif annuel, gardés en entier (fullBody).
            "TAX_INFO_REQUEST", "TAX_STATEMENT");

    private static final Set<String> PAIEMENTS_TYPES = Set.of(
            "PAYMENT_RELEASED", "MM_PAYMENT_PENDING", "MOBILE_MONEY_PAYMENT_CONFIRMED",
            "MOBILE_MONEY_PAYMENT_FAILED", "MM_PAYMENT_EXPIRED",
            "KYC_VERIFIED", "KYC_ACTION_REQUIRED", "KYC_RESET",
            "STRIPE_ONBOARDING_INCOMPLETE", "CARD_EXPIRING", "WALLET_ADJUSTED", "REFERRAL_REWARD_AVAILABLE", "REFERRAL_WELCOME",
            "BANK_PAYOUT_PAID", "BANK_PAYOUT_FAILED",
            // Frais d'annulation : retenue réglée (expéditeur), dédommagement versé (voyageur).
            "CANCELLATION_FEE_RETAINED", "CANCELLATION_FEE_PAID_OUT",
            "wallet_topup_confirmed", "wallet_topup_failed",
            "negotiation_awaiting_payment", "negotiation_commission_pending",
            "negotiation_commission_declined", "negotiation_commission_expired",
            "BID_NEGOTIATION_COMMISSION_DUE",
            // Supplément de prix à la remise (V338).
            "BID_SUPPLEMENT_REQUESTED", "BID_SUPPLEMENT_PAID", "BID_SUPPLEMENT_DECLINED",
            "BID_SUPPLEMENT_EXPIRED", "BID_SUPPLEMENT_WITHDRAWN", "BID_SUPPLEMENT_REFUNDED",
            "BID_SUPPLEMENT_PAID_OUT",
            // Modification d'un colis accepté (V347).
            "BID_AMENDMENT_REQUESTED", "BID_AMENDMENT_REMINDER", "BID_AMENDMENT_CANCELLED",
            "BID_AMENDMENT_ACCEPTED", "BID_AMENDMENT_DECLINED", "BID_AMENDMENT_EXPIRED",
            "BID_AMENDMENT_NOT_BROUGHT", "BID_AMENDMENT_REFUNDED");

    private static final Set<String> TRAJETS_TYPES = Set.of(
            "TRIP_IN_PROGRESS", "TRIP_DEPARTURE_PROMPT", "TRIP_ARRIVAL_PROMPT", "CORRIDOR_ALERT", "FLIGHT_PRICE_ALERT", "TRIP_SPACE_FREED", "TRAVELER_NEW_ANNOUNCEMENT",
            "SEARCH_SUGGESTION",
            "PACKAGE_MATCH", "TRAVELER_INVITE", "SENDER_INVITE", "ANNOUNCEMENT_REMOVED",
            "automation_capacity_free", "automation_loyal_sender",
            "negotiation", "negotiation_started", "negotiation_counter",
            "negotiation_expired", "negotiation_awaiting_trip", "negotiation_trip_changed",
            "request_accepted", "request_expired");

    private final String code;

    NotificationCategory(String code) {
        this.code = code;
    }

    /** Valeur servie par l'API ({@code colis}, {@code trajets}, {@code paiements}, {@code annonce}). */
    public String code() {
        return code;
    }

    public static NotificationCategory fromType(String type) {
        if (type == null || type.isBlank()) return COLIS;
        if (ANNONCES.contains(type)) return ANNONCE;
        if (PAIEMENTS_TYPES.contains(type)) return PAIEMENTS;
        if (TRAJETS_TYPES.contains(type)) return TRAJETS;
        return COLIS;
    }
}

package com.yadony.api.admin.account;

/**
 * Admin permissions enum (Task 2).
 * 37 granular permissions for role-based access control.
 */
public enum AdminPermission {
    // Account management
    ADMIN_MANAGE,

    // Metrics & reporting
    METRICS_VIEW,

    // User management (8 permissions)
    USER_VIEW,
    USER_SUSPEND,
    USER_BAN,
    USER_KYC,
    /**
     * Valider, refuser ou revoquer une verification d'identite depuis la file KYC. Jamais
     * accordee au support : un compte verifie ouvre les paiements et la publication. Le
     * support garde la lecture de la file via {@link #USER_KYC}.
     */
    KYC_DECIDE,
    USER_GDPR_DELETE,
    /** Suppression d'un compte décidée par l'administrateur, distincte d'une demande RGPD reçue. */
    USER_DELETE,
    USER_COMMISSION,
    /**
     * Offrir ou révoquer un accès PRO gratuit — geste commercial de même portée que
     * {@link #USER_COMMISSION}, donc accordée aux mêmes rôles.
     */
    USER_PRO_GRANT,
    /**
     * Valider à la main le numéro déclaré sans SMS d'un utilisateur (« Vérifié par Yadony »). Même
     * portée que {@link #USER_SUSPEND} : ADMIN et SUPER_ADMIN, jamais le support. Le numéro validé
     * rattache les colis et résout les invitations, mais ne sert jamais à la connexion ni aux paiements.
     */
    USER_PHONE_VERIFY,

    // Payment management
    PAYMENT_VIEW,
    PAYMENT_RELEASE,
    PAYMENT_REFUND,
    /**
     * Corriger a la main le solde wallet d'un utilisateur (credit ou debit, plafonne a
     * 500 EUR d'equivalent par operation). Jamais accordee au support : c'est ecrire de
     * l'argent.
     */
    WALLET_ADJUST,

    // Bid management
    BID_VIEW,

    // Dispute management
    DISPUTE_VIEW,
    DISPUTE_RESOLVE,

    // Alerts & moderation
    ALERT_VIEW,
    ALERT_RESOLVE,
    MODERATION_VIEW,
    MESSAGE_DELETE,
    CONTENT_REMOVE,
    USER_MESSAGE_MUTE,

    // Reporting & ratings
    REPORT_VIEW,
    REPORT_RESOLVE,
    /** Supprimer (soft delete) un ou plusieurs signalements : ADMIN et SUPER_ADMIN. */
    REPORT_DELETE,
    RATING_MODERATE,
    /**
     * Lot C — suppression definitive d'un avis, detachee de RATING_MODERATE.
     * Le support consulte et exclut ; effacer pour de bon reste a ADMIN et SUPER_ADMIN.
     */
    RATING_DELETE,

    /**
     * Lot D — envoi d'un broadcast de notifications (push + in-app) a un segment
     * d'utilisateurs. Jamais accordee au support : un envoi de masse est irreversible.
     */
    NOTIFICATION_SEND,

    /**
     * Lot D — modification des parametres plateforme (commission globale, seuil
     * d'urgence, plafond de remboursement, activation des SMS). Jamais accordee au
     * support : couper les SMS coupe aussi l'authentification par OTP.
     */
    CONFIG_MANAGE,

    /**
     * Lecture de la file des tickets support et du fil d'un ticket. Accordee au
     * support : c'est son metier.
     */
    SUPPORT_TICKET_VIEW,

    /**
     * S'assigner un ticket, le reassigner, y repondre, le resoudre. Separee de
     * {@link #SUPPORT_TICKET_VIEW} pour qu'un profil lecture seule (audit,
     * direction) puisse consulter la file sans jamais ecrire a un utilisateur.
     */
    SUPPORT_TICKET_MANAGE,

    // Content & operations
    PROMO_MANAGE,
    /**
     * Créer et révoquer des codes de recharge du solde (crédit non remboursable, plafonné à
     * 500 EUR d'équivalent par code). Jamais accordée au support : c'est créer de l'argent.
     */
    TOPUP_CODE_MANAGE,
    /**
     * Régler les récompenses de parrainage (montants, pourcentages, budget) et lire leur suivi. Jamais
     * accordée au support : ces réglages décident de ce que Yadony offre.
     */
    REWARD_MANAGE,
    /**
     * Gérer les fournisseurs d'IA de l'assistant (clés d'API, ordre, test). Accordée à ADMIN,
     * jamais au support : une clé d'API est un secret.
     */
    ASSISTANT_MANAGE,
    /**
     * Examiner les demandes du badge GP Pro, l'attribuer et le retirer. Jamais accordée au
     * support : le badge est un signal de confiance affiché aux expéditeurs.
     */
    GP_PRO_REVIEW,
    /**
     * Déclaration DAC7 (lot 3b) : vue d'ensemble, voyageurs, registre des diligences, relance, décision de l'équipe,
     * export du fichier pour la DGFiP et CSV de contrôle, récapitulatifs annuels. Jamais accordée au support : l'export
     * porte les NIF en clair.
     */
    DAC7_REPORT,
    AUDIT_VIEW,
    EXPORT_RUN
}

package com.yadony.api.admin.dto;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.billing.ProSubscriptionEntity;
import com.yadony.api.billing.dto.AdminProSubscriptionView;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import com.yadony.api.payments.hold.PayoutHoldSummary;

public record AdminUserDetailResponse(
        UUID id,
        String firstName,
        String lastName,
        String phoneNumber,
        String city,
        String country,
        String status,
        String kycStatus,
        boolean isProAccount,
        BigDecimal averageRating,
        int totalTrips,
        int totalShipments,
        LocalDateTime createdAt,
        String email,
        List<String> roles,
        String stripeAccountStatus,
        BigDecimal commissionRateOverride,
        boolean publishingSuspended,
        boolean kiloPro,
        boolean gpPro,
        LocalDateTime gpProGrantedAt,
        int cancellationCount,
        int noShowCount,
        int refusedCount,
        int senderHandoverIncidentCount,
        int ratingCount,
        LocalDateTime deletionRequestedAt,
        LocalDateTime messagingMutedUntil,
        AdminProSubscriptionView proSubscription,
        /** Compte de versement mobile money (pawaPay) : le rail de paiement des voyageurs en zone CFA. */
        String mobileMoneyStatus,
        String mobileMoneyProvider,
        String mobileMoneyCurrency,
        String mobileMoneyCountry,
        String mobileMoneyMsisdnMasked,
        /** Debut du plus ancien gel actif des versements (V270) ; {@code null} si non gele. */
        LocalDateTime payoutsHeldSince,
        /** Motif principal du gel : {@code BANNED} ou {@code KYC_REVOKED} ; {@code null} si non gele. */
        String payoutsHeldReason,
        /** Tous les motifs actifs (les deux peuvent coexister) ; vide si non gele. */
        List<String> payoutsHeldReasons,
        /** Paiements ESCROW retenus a la livraison pour ce voyageur, a liberer a la main. */
        long heldPaymentsCount,
        /**
         * Finalisation prevue d'une demande de suppression ({@code deletionRequestedAt} + delai de
         * grace) ; {@code null} sans demande en cours. Le scheduler tourne a 2 h : la finalisation
         * effective survient au premier passage apres cette date.
         */
        LocalDateTime deletionScheduledFor,
        /**
         * UID Firebase du compte, pour que l'admin le copie (support, recherche
         * {@code GET /admin/users?query=}). Détail seulement : la liste ne l'expose pas.
         */
        String firebaseUid,
        /**
         * Statut légal déclaré par le voyageur ({@code INDIVIDUAL} ou {@code PROFESSIONAL}), {@code null}
         * s'il n'a rien déclaré. Sans rapport avec {@code isProAccount} (abonnement PRO).
         */
        String travelerStatus,
        LocalDateTime travelerStatusDeclaredAt,
        /** Raison sociale, numéro et pays d'un professionnel ; {@code null} sinon. L'admin voit le numéro (droit USER_VIEW). */
        String businessName,
        String businessRegistrationNumber,
        String businessCountry,
        /** Limite mensuelle de trajets publiés ({@code null} = aucune limite). Un GP Pro validé n'est jamais limité. */
        Integer monthlyTripLimit,
        /** Trajets publiés (hors brouillons) ce mois-ci, la même mesure que la limite. */
        int monthlyTripsUsed,
        /**
         * Lot 4 : particulier qui voyage comme un professionnel, signalement ouvert (ni résolu ni écarté).
         * {@code null}, donc omis du JSON (NON_NULL), sans signalement ouvert.
         */
        com.yadony.api.travelerstatus.dto.IndividualFrequencyAlert individualFrequencyAlert,
        /**
         * Numéro déclaré sans SMS (claim Firebase), visible de l'admin ; {@code null} sans déclaration ou
         * quand un numéro vérifié par SMS existe. Jamais un numéro de connexion ni de paiement.
         */
        String declaredPhone,
        /** {@code DECLARED} ou {@code YADONY_VERIFIED} (jamais fiable sans empreinte concordante) ; {@code null} sans numéro. */
        String declaredPhoneLevel,
        /** Magasins de la société (actifs et archivés) ; {@code null}, donc omis du JSON, hors société. */
        List<AdminCompanyView.StoreView> stores,
        /** Équipe de la société avec rôle et magasin ; {@code null} hors société. */
        List<AdminCompanyView.MemberView> members,
        /** Liens d'invitation encore actifs, sans jeton ; {@code null} hors société. */
        List<AdminCompanyView.InviteLinkView> activeInviteLinks
) {
    /**
     * Téléphone et email proviennent de Firebase : ils ne sont plus stockés en base.
     * Charge en plus l'état d'abonnement PRO pour l'administration.
     */
    public static AdminUserDetailResponse from(UserEntity u, FirebaseContactService.Contact contact,
                                                ProSubscriptionEntity sub) {
        return from(u, contact, sub, PayoutHoldSummary.NONE);
    }

    public static AdminUserDetailResponse from(UserEntity u, FirebaseContactService.Contact contact,
                                                ProSubscriptionEntity sub, PayoutHoldSummary payoutHold) {
        return from(u, contact, sub, payoutHold, 0);
    }

    public static AdminUserDetailResponse from(UserEntity u, FirebaseContactService.Contact contact,
                                                ProSubscriptionEntity sub, PayoutHoldSummary payoutHold,
                                                int monthlyTripsUsed) {
        return from(u, contact, sub, payoutHold, monthlyTripsUsed, null);
    }

    public static AdminUserDetailResponse from(UserEntity u, FirebaseContactService.Contact contact,
                                                ProSubscriptionEntity sub, PayoutHoldSummary payoutHold,
                                                int monthlyTripsUsed,
                                                com.yadony.api.travelerstatus.dto.IndividualFrequencyAlert
                                                        individualFrequencyAlert) {
        return from(u, contact, sub, payoutHold, monthlyTripsUsed, individualFrequencyAlert,
                com.yadony.api.auth.DeclaredPhoneResolver.Resolved.NONE);
    }

    public static AdminUserDetailResponse from(UserEntity u, FirebaseContactService.Contact contact,
                                                ProSubscriptionEntity sub, PayoutHoldSummary payoutHold,
                                                int monthlyTripsUsed,
                                                com.yadony.api.travelerstatus.dto.IndividualFrequencyAlert
                                                        individualFrequencyAlert,
                                                com.yadony.api.auth.DeclaredPhoneResolver.Resolved declared) {
        return from(u, contact, sub, payoutHold, monthlyTripsUsed, individualFrequencyAlert, declared, null);
    }

    public static AdminUserDetailResponse from(UserEntity u, FirebaseContactService.Contact contact,
                                                ProSubscriptionEntity sub, PayoutHoldSummary payoutHold,
                                                int monthlyTripsUsed,
                                                com.yadony.api.travelerstatus.dto.IndividualFrequencyAlert
                                                        individualFrequencyAlert,
                                                com.yadony.api.auth.DeclaredPhoneResolver.Resolved declared,
                                                AdminCompanyView company) {
        PayoutHoldSummary hold = payoutHold != null ? payoutHold : PayoutHoldSummary.NONE;
        return new AdminUserDetailResponse(
                u.getId(),
                u.getFirstName(),
                u.getLastName(),
                contact.phoneNumber(),
                u.getCity(),
                u.getCountry(),
                u.getStatus().name(),
                u.getKycStatus().name(),
                u.isProAccount(),
                u.getAverageRating(),
                u.getTotalTrips(),
                u.getTotalShipments(),
                u.getCreatedAt(),
                contact.email(),
                u.getRoles().stream().map(Enum::name).toList(),
                u.getStripeAccountStatus() != null ? u.getStripeAccountStatus().name() : null,
                u.getCommissionRateOverride(),
                u.isPublishingSuspended(),
                // Déprécié : apps et admin antérieurs à GP Pro ; le badge actif est gpPro.
                false,
                u.isGpPro(),
                u.getGpProGrantedAt(),
                u.getCancellationCount(),
                u.getNoShowCount(),
                u.getRefusedCount(),
                u.getSenderHandoverIncidentCount(),
                u.getRatingCount(),
                u.getDeletionRequestedAt() != null
                        ? java.time.LocalDateTime.ofInstant(u.getDeletionRequestedAt(), java.time.ZoneOffset.UTC)
                        : null,
                u.getMessagingMutedUntil() != null
                        ? java.time.LocalDateTime.ofInstant(u.getMessagingMutedUntil(), java.time.ZoneOffset.UTC)
                        : null,
                AdminProSubscriptionView.from(sub),
                u.getMobileMoneyStatus() != null ? u.getMobileMoneyStatus().name() : null,
                u.getMobileMoneyProvider(),
                u.getMobileMoneyCurrency(),
                u.getMobileMoneyCountry(),
                u.getMobileMoneyMsisdnMasked(),
                hold.heldSince(),
                hold.primaryReason() != null ? hold.primaryReason().name() : null,
                hold.reasons() == null ? List.of() : hold.reasons().stream().map(Enum::name).toList(),
                hold.heldPaymentsCount(),
                toUtc(com.yadony.api.auth.AccountDeletionScheduler.scheduledFinalization(u.getDeletionRequestedAt())),
                u.getFirebaseUid(),
                u.getTravelerStatus() != null ? u.getTravelerStatus().name() : null,
                toUtc(u.getTravelerStatusDeclaredAt()),
                u.getBusinessName(),
                u.getBusinessRegistrationNumber(),
                u.getBusinessCountry(),
                u.getMonthlyTripLimit(),
                monthlyTripsUsed,
                individualFrequencyAlert,
                declared != null ? declared.number() : null,
                declared != null && declared.level() != null ? declared.level().name() : null,
                company != null ? company.stores() : null,
                company != null ? company.members() : null,
                company != null ? company.activeInviteLinks() : null
        );
    }

    private static LocalDateTime toUtc(java.time.Instant instant) {
        return instant != null ? LocalDateTime.ofInstant(instant, java.time.ZoneOffset.UTC) : null;
    }
}

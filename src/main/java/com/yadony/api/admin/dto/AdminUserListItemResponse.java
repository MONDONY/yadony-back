package com.yadony.api.admin.dto;

import com.yadony.api.admin.userview.dto.AdminUserOverviewResponse.MoneyAmount;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.UserEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public record AdminUserListItemResponse(
        UUID id,
        String firstName,
        String lastName,
        String phoneNumber,
        String email,
        String city,
        String country,
        String status,
        String kycStatus,
        boolean isProAccount,
        BigDecimal averageRating,
        int totalTrips,
        int totalShipments,
        LocalDateTime createdAt,
        /** Demande de suppression en cours ; {@code null} sinon. */
        LocalDateTime deletionRequestedAt,
        /** Finalisation prevue de cette demande (demande + delai de grace) ; {@code null} sinon. */
        LocalDateTime deletionScheduledFor,
        /** Compte testeur du mode recette (colonne {@code users.recette_tester}, V303). */
        boolean recetteTester,
        /**
         * Parcours d'identite quitte : session ouverte, jamais soumise, compte repasse a
         * {@code NOT_STARTED}. {@code kycStatus} seul ne le distingue pas d'un compte qui n'a rien
         * commence.
         */
        boolean kycAbandoned,
        /**
         * Soldes du portefeuille, un par compte ouvert (centièmes, jamais additionnés entre devises) ; liste
         * vide = aucun compte, {@code null} (absent du JSON) = l'appelant n'a pas {@code PAYMENT_VIEW}.
         */
        List<MoneyAmount> walletBalances
) {
    /** Le téléphone et l'email proviennent de Firebase : ils ne sont plus stockés en base. */
    public static AdminUserListItemResponse from(UserEntity u, FirebaseContactService.Contact contact) {
        return from(u, contact, false);
    }

    public static AdminUserListItemResponse from(UserEntity u, FirebaseContactService.Contact contact,
                                                 boolean kycAbandoned) {
        return from(u, contact, kycAbandoned, null);
    }

    public static AdminUserListItemResponse from(UserEntity u, FirebaseContactService.Contact contact,
                                                 boolean kycAbandoned, List<MoneyAmount> walletBalances) {
        return new AdminUserListItemResponse(
                u.getId(),
                u.getFirstName(),
                u.getLastName(),
                contact.phoneNumber(),
                contact.email(),
                u.getCity(),
                u.getCountry(),
                u.getStatus().name(),
                u.getKycStatus().name(),
                u.isProAccount(),
                u.getAverageRating(),
                u.getTotalTrips(),
                u.getTotalShipments(),
                u.getCreatedAt(),
                toUtc(u.getDeletionRequestedAt()),
                toUtc(com.yadony.api.auth.AccountDeletionScheduler.scheduledFinalization(u.getDeletionRequestedAt())),
                u.isRecetteTester(),
                kycAbandoned,
                walletBalances
        );
    }

    private static LocalDateTime toUtc(java.time.Instant instant) {
        return instant != null ? LocalDateTime.ofInstant(instant, java.time.ZoneOffset.UTC) : null;
    }
}

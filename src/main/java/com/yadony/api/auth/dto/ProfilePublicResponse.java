package com.yadony.api.auth.dto;

import java.math.BigDecimal;
import java.util.List;

public record ProfilePublicResponse(
        String userId,
        String displayName,
        String avatarUrl,
        boolean kycVerified,
        boolean isProAccount,
        /** Déprécié : apps antérieures à GP Pro, à retirer. Toujours {@code false}. */
        boolean isKiloPro,
        boolean gpPro,
        int completedBidsCount,
        BigDecimal averageRating,
        int ratingCount,
        String memberSince,
        List<String> badges,
        String contactMode,
        Integer responseDelayHours,
        String bio,
        List<String> languages,
        /** Numéro de téléphone rattaché au compte (jamais le numéro lui-même). */
        boolean phoneVerified,
        /** E-mail rattaché au compte, toujours vérifié par code ou fournisseur. */
        boolean emailVerified,
        /** Code ISO2, seulement si l'utilisateur a choisi de l'afficher ; sinon null. */
        String residenceCountry,
        /** Temps de réponse mesuré (médiane, minutes) sur 90 jours ; null sous 3 décisions. */
        Integer measuredResponseMinutes,
        /** Jours depuis la dernière ouverture de l'app (0 = aujourd'hui) ; null si masquée ou inconnue. */
        Integer lastSeenDaysAgo,
        /** Statut légal déclaré (INDIVIDUAL ou PROFESSIONAL) ; null si non déclaré ou ancien back. */
        String travelerStatus,
        /** Raison sociale, seulement pour un professionnel. */
        String businessName,
        /** Numéro d'immatriculation, seulement pour un professionnel (profil réservé aux connectés). */
        String businessRegistrationNumber,
        /** Pays d'immatriculation, seulement pour un professionnel. */
        String businessCountry,
        /** Numéro déclaré sans SMS puis vérifié par l'équipe (jamais le numéro) ; faux si un SMS vérifie déjà le compte. */
        boolean phoneYadonyVerified,
        /** Section « Magasins » d'une société : ses magasins ACTIVE (horaires, ouvert ou fermé), jamais de
         * téléphone. Vide pour un compte qui n'est pas une société ou drapeau des magasins éteint. */
        List<com.yadony.api.company.dto.PublicStoreView> stores,
        /** Trajets réalisés comme voyageur (colis livrés comptés une fois par trajet), sans les envois. */
        int completedTripsCount,
        /** Affiche de couverture validée par l'équipe, GP Pro seulement ; null sinon (jamais une affiche en attente). */
        String posterUrl,
        /** Bande de l'affiche à montrer dans le bandeau : 0 = haut, 1 = bas ; null sans affiche. */
        Double posterFocalY,
        /** Phrase d'accroche, GP Pro seulement ; null sinon. */
        String tagline
) {
    public ProfilePublicResponse {
        stores = stores == null ? List.of() : List.copyOf(stores);
    }

    /** Arité d'avant les magasins : aucun magasin. */
    public ProfilePublicResponse(String userId, String displayName, String avatarUrl,
                                 boolean kycVerified, boolean isProAccount, boolean isKiloPro, boolean gpPro,
                                 int completedBidsCount, BigDecimal averageRating, int ratingCount,
                                 String memberSince, List<String> badges, String contactMode,
                                 Integer responseDelayHours, String bio, List<String> languages,
                                 boolean phoneVerified, boolean emailVerified, String residenceCountry,
                                 Integer measuredResponseMinutes, Integer lastSeenDaysAgo, String travelerStatus,
                                 String businessName, String businessRegistrationNumber, String businessCountry,
                                 boolean phoneYadonyVerified) {
        this(userId, displayName, avatarUrl, kycVerified, isProAccount, isKiloPro, gpPro,
                completedBidsCount, averageRating, ratingCount, memberSince, badges, contactMode,
                responseDelayHours, bio, languages, phoneVerified, emailVerified, residenceCountry,
                measuredResponseMinutes, lastSeenDaysAgo, travelerStatus, businessName,
                businessRegistrationNumber, businessCountry, phoneYadonyVerified, List.of(), 0, null, null, null);
    }

    /** Copie portant les magasins de la société. */
    public ProfilePublicResponse withStores(List<com.yadony.api.company.dto.PublicStoreView> stores) {
        return new ProfilePublicResponse(userId, displayName, avatarUrl, kycVerified, isProAccount, isKiloPro,
                gpPro, completedBidsCount, averageRating, ratingCount, memberSince, badges, contactMode,
                responseDelayHours, bio, languages, phoneVerified, emailVerified, residenceCountry,
                measuredResponseMinutes, lastSeenDaysAgo, travelerStatus, businessName,
                businessRegistrationNumber, businessCountry, phoneYadonyVerified, stores, completedTripsCount,
                posterUrl, posterFocalY, tagline);
    }

    /** Copie portant l'affiche validée du GP Pro ({@code null} : aucune affiche). */
    public ProfilePublicResponse withPoster(com.yadony.api.auth.PublicPosterPort.PublicPoster poster) {
        return new ProfilePublicResponse(userId, displayName, avatarUrl, kycVerified, isProAccount, isKiloPro,
                gpPro, completedBidsCount, averageRating, ratingCount, memberSince, badges, contactMode,
                responseDelayHours, bio, languages, phoneVerified, emailVerified, residenceCountry,
                measuredResponseMinutes, lastSeenDaysAgo, travelerStatus, businessName,
                businessRegistrationNumber, businessCountry, phoneYadonyVerified, stores, completedTripsCount,
                poster == null ? null : poster.url(), poster == null ? null : poster.focalY(), tagline);
    }

    /** Forme d'avant le statut légal du voyageur (lot 2) : aucun statut. */
    public ProfilePublicResponse(String userId, String displayName, String avatarUrl,
                                 boolean kycVerified, boolean isProAccount, boolean isKiloPro, boolean gpPro,
                                 int completedBidsCount, BigDecimal averageRating, int ratingCount,
                                 String memberSince, List<String> badges, String contactMode,
                                 Integer responseDelayHours, String bio, List<String> languages,
                                 boolean phoneVerified, boolean emailVerified, String residenceCountry,
                                 Integer measuredResponseMinutes, Integer lastSeenDaysAgo) {
        this(userId, displayName, avatarUrl, kycVerified, isProAccount, isKiloPro, gpPro,
                completedBidsCount, averageRating, ratingCount, memberSince, badges, contactMode,
                responseDelayHours, bio, languages, phoneVerified, emailVerified, residenceCountry,
                measuredResponseMinutes, lastSeenDaysAgo, null, null, null, null, false, List.of(), 0, null, null, null);
    }

    public ProfilePublicResponse(String userId, String displayName, String avatarUrl,
                                 boolean kycVerified, boolean isProAccount, boolean isKiloPro, boolean gpPro,
                                 int completedBidsCount, BigDecimal averageRating, int ratingCount,
                                 String memberSince, List<String> badges, String contactMode,
                                 Integer responseDelayHours, String bio, List<String> languages) {
        this(userId, displayName, avatarUrl, kycVerified, isProAccount, isKiloPro, gpPro,
                completedBidsCount, averageRating, ratingCount, memberSince, badges, contactMode,
                responseDelayHours, bio, languages, false, false, null, null, null,
                null, null, null, null, false, List.of(), 0, null, null, null);
    }
}

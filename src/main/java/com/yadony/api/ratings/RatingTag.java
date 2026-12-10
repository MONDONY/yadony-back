package com.yadony.api.ratings;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/**
 * Catalogue des cases d'un avis. Un code partagé par les deux rôles (« ON_TIME », « VERY_LATE »...) est une seule
 * constante qui liste les rôles où il s'applique : la paire (rôle, code) donne son sens, positif ou négatif.
 * {@link RatingRaterRole#TRAVELER} note l'expéditeur, {@link RatingRaterRole#SENDER} note le voyageur.
 */
public enum RatingTag {
    // Partagés
    ON_TIME(false, RatingRaterRole.TRAVELER, RatingRaterRole.SENDER),
    REACHABLE(false, RatingRaterRole.TRAVELER, RatingRaterRole.SENDER),
    PLEASANT(false, RatingRaterRole.TRAVELER, RatingRaterRole.SENDER),
    UNREACHABLE(true, RatingRaterRole.TRAVELER, RatingRaterRole.SENDER),
    VERY_LATE(true, RatingRaterRole.TRAVELER, RatingRaterRole.SENDER),
    BEHAVIOUR(true, RatingRaterRole.TRAVELER, RatingRaterRole.SENDER),
    // Le voyageur note l'expéditeur
    PARCEL_AS_DESCRIBED(false, RatingRaterRole.TRAVELER),
    WELL_PACKED(false, RatingRaterRole.TRAVELER),
    NO_SHOW(true, RatingRaterRole.TRAVELER),
    PARCEL_NOT_AS_DESCRIBED(true, RatingRaterRole.TRAVELER),
    BADLY_PACKED(true, RatingRaterRole.TRAVELER),
    // L'expéditeur note le voyageur
    GOOD_CONDITION(false, RatingRaterRole.SENDER),
    KEPT_INFORMED(false, RatingRaterRole.SENDER),
    PARCEL_DAMAGED(true, RatingRaterRole.SENDER),
    NOT_DELIVERED(true, RatingRaterRole.SENDER),
    NO_NEWS(true, RatingRaterRole.SENDER);

    private final boolean negative;
    private final Set<RatingRaterRole> roles;

    RatingTag(boolean negative, RatingRaterRole first, RatingRaterRole... others) {
        this.negative = negative;
        this.roles = EnumSet.of(first, others);
    }

    public boolean isNegative() { return negative; }

    public boolean appliesTo(RatingRaterRole role) { return roles.contains(role); }

    /** La case de ce code pour ce rôle ; vide si le code est inconnu ou appartient à l'autre rôle. */
    public static Optional<RatingTag> lookup(RatingRaterRole role, String code) {
        if (code == null) {
            return Optional.empty();
        }
        return Arrays.stream(values())
                .filter(t -> t.name().equals(code) && t.appliesTo(role))
                .findFirst();
    }
}

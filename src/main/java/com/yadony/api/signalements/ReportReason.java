package com.yadony.api.signalements;

import java.util.EnumSet;
import java.util.Set;

/**
 * Motifs catalogués d'un signalement, avec les types de cible auxquels ils s'appliquent.
 *
 * <p>Un champ libre ne permettait ni filtrage ni agrégation côté modération, et proposait
 * les mêmes motifs pour signaler un utilisateur ou un bug de l'application. Le catalogue
 * est vérifié contre le {@link ReportTargetType} à la création — voir
 * {@link ReportService#createReport}.
 */
public enum ReportReason {

    HARASSMENT("Harcèlement ou comportement abusif", ReportTargetType.USER),
    FAKE_PROFILE("Faux profil", ReportTargetType.USER),
    SCAM_ATTEMPT("Tentative d'arnaque",
            ReportTargetType.USER, ReportTargetType.ANNOUNCEMENT, ReportTargetType.BID,
            ReportTargetType.PACKAGE_REQUEST),
    PROHIBITED_ITEM("Objet interdit au transport",
            ReportTargetType.ANNOUNCEMENT, ReportTargetType.BID, ReportTargetType.PACKAGE_REQUEST),
    FALSE_INFORMATION("Informations fausses ou trompeuses",
            ReportTargetType.ANNOUNCEMENT, ReportTargetType.BID, ReportTargetType.PACKAGE_REQUEST),
    INAPPROPRIATE_CONTENT("Contenu inapproprié",
            ReportTargetType.USER, ReportTargetType.ANNOUNCEMENT,
            ReportTargetType.MESSAGE, ReportTargetType.RATING, ReportTargetType.PACKAGE_REQUEST),
    SPAM("Spam", ReportTargetType.MESSAGE, ReportTargetType.RATING),
    PAYMENT_ISSUE("Problème de paiement", ReportTargetType.APP, ReportTargetType.BID),
    APP_BUG("Bug de l'application", ReportTargetType.APP),
    /** Rapport envoyé depuis le scarabée d'un écran (route jointe, captures). */
    SCREEN_BUG("Bug signalé depuis un écran", ReportTargetType.APP),
    /**
     * Problèmes constatés au guichet d'un magasin (spec §9), cible BID seulement. Ils ne se créent que par
     * {@code POST /reports/parcel-issue}, qui vérifie le droit d'agir sur le colis : le point d'entrée générique les
     * refuse ({@link #isParcelIssue()}).
     */
    PARCEL_DAMAGED("Colis abîmé", ReportTargetType.BID),
    PARCEL_OPENED("Colis ouvert", ReportTargetType.BID),
    WRONG_PARCEL("Mauvais colis", ReportTargetType.BID),
    PARCEL_MISSING("Colis manquant", ReportTargetType.BID),
    OTHER("Autre",
            ReportTargetType.USER, ReportTargetType.ANNOUNCEMENT, ReportTargetType.BID,
            ReportTargetType.MESSAGE, ReportTargetType.RATING, ReportTargetType.APP,
            ReportTargetType.PACKAGE_REQUEST);

    private final String label;
    private final Set<ReportTargetType> applicableTargets;

    ReportReason(String label, ReportTargetType... applicableTargets) {
        this.label = label;
        this.applicableTargets = EnumSet.copyOf(Set.of(applicableTargets));
    }

    public String label() {
        return label;
    }

    /** Un des quatre motifs du guichet d'un magasin (colis abîmé, ouvert, mauvais colis, manquant). */
    public boolean isParcelIssue() {
        return this == PARCEL_DAMAGED || this == PARCEL_OPENED || this == WRONG_PARCEL || this == PARCEL_MISSING;
    }

    public boolean appliesTo(ReportTargetType targetType) {
        return applicableTargets.contains(targetType);
    }
}

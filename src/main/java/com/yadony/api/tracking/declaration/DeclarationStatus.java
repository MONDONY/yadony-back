package com.yadony.api.tracking.declaration;

import java.util.EnumSet;
import java.util.Set;

/** Cycle de vie d'une déclaration de remise ou de livraison. */
public enum DeclarationStatus {
    /** Question posée au déclarant, pas encore de réponse. */
    ASKED,
    /** Déclarée, en attente de l'autre partie. */
    PENDING,
    /** Confirmée par l'autre partie. */
    CONFIRMED,
    /** Confirmée d'office faute de réponse dans le délai (livraison seulement). */
    AUTO_CONFIRMED,
    /** L'autre partie dit « pas reçu ». */
    DENIED,
    /** Litige ouvert à la suite d'un désaccord. */
    CONTESTED,
    /** Retirée par son auteur. */
    WITHDRAWN,
    /** Remplacée par une déclaration plus récente. */
    SUPERSEDED;

    /** Statuts d'une déclaration encore en cours : une seule à la fois par colis et par étape. */
    public static final Set<DeclarationStatus> OPEN = EnumSet.of(ASKED, PENDING, DENIED);
}

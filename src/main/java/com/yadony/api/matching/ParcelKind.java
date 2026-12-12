package com.yadony.api.matching;

/** Nature d'un colis (offre) : ordinaire, ou achat en ligne livré chez le voyageur (colonne {@code bids.parcel_kind}, V430). */
public enum ParcelKind {
    /** Colis ordinaire, remis par l'expéditeur au voyageur. Valeur de tous les colis antérieurs à V430. */
    STANDARD,
    /** Achat en ligne livré chez le voyageur, qui le réceptionne puis le transporte. */
    SHOPPING
}

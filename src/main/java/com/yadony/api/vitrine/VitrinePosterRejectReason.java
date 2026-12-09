package com.yadony.api.vitrine;

/**
 * Motif du refus d'une affiche par l'équipe, montré au GP Pro dans sa langue. Un numéro de téléphone est permis sur
 * l'affiche (décision du 09/12) : {@code PHONE_NUMBER} reste accepté pour compatibilité, l'admin ne le propose plus.
 * La phrase d'accroche, elle, refuse toujours numéros et liens ({@link TaglinePolicy}).
 */
public enum VitrinePosterRejectReason {
    PHONE_NUMBER, LINK, INAPPROPRIATE, BLURRY, OTHER
}

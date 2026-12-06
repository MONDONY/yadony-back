package com.yadony.api.externalparcels.dto;

/** Réponse à la question « Avez-vous livré le colis ? » d'un colis hors Yadony arrivé. */
public enum DeliveryAnswer {
    /** Livré : comme « J'ai livré ». */
    DELIVERED,
    /** Pas encore : la question revient {@code deliveryQuestionDelay} plus tard. */
    NOT_YET,
    /** Rendu à l'expéditeur : comme « Rendu à l'expéditeur ». */
    RETURNED
}

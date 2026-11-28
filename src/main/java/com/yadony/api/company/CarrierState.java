package com.yadony.api.company;

/** Qui porte un trajet de société, pour l'affichage : voir {@link CarrierStates#of}. */
public enum CarrierState {
    /** Un porteur est associé. */
    ASSIGNED,
    /** Pas encore de porteur, l'échéance n'est pas atteinte : « voyageur à confirmer ». */
    PENDING,
    /** Pas de porteur à l'échéance (ou trajet commencé) : la société est elle-même le voyageur. */
    COMPANY_FALLBACK
}

package com.yadony.api.gppro.events;

import java.util.UUID;

/**
 * Un GP Pro validé devient une société sans justificatif ({@code CompanyPolicy#hasProof} faux) : ses versements
 * sont gelés jusqu'à l'acceptation d'un justificatif ({@code PayoutHoldEventListener}).
 */
public record CompanyStatusGrantedEvent(UUID userId) {
}

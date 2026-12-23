package com.yadony.api.payments.events;

import java.util.UUID;

/**
 * Un compte a enregistré une carte (commission espèces) ou un compte mobile money de versement. Peut être publié
 * plusieurs fois pour le même moyen (retour dans l'app puis webhook Stripe) : les écouteurs sont idempotents. Le
 * compte de versement Stripe a déjà le sien, {@link StripeOnboardingCompletedEvent}.
 */
public record PaymentMethodAddedEvent(UUID userId) {
}

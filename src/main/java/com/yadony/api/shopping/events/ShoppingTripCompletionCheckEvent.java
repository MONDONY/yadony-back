package com.yadony.api.shopping.events;

import java.util.UUID;

/**
 * Le rattrapage du report ({@code ShoppingDeferralCatchUpJob}) a trouvé un trajet en cours dont les seuls colis en vol
 * sont des achats en ligne reportés : {@code matching/} relance le contrôle de fin du trajet. Distinct de
 * {@link ShoppingParcelDeferredEvent}, qui déclenche aussi les pushs : rien n'est renvoyé aux utilisateurs.
 */
public record ShoppingTripCompletionCheckEvent(UUID announcementId) {
}

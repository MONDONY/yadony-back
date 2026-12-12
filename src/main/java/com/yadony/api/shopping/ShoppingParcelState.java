package com.yadony.api.shopping;

/** Étape d'un colis d'achat en ligne ({@code shopping_parcels.state}, V430). */
public enum ShoppingParcelState {
    /** Offre créée, l'accord de réception du voyageur n'est pas encore donné. */
    AWAITING_CONSENT,
    /** Le voyageur a accepté de réceptionner l'achat chez lui. */
    CONSENTED,
    /** Colis reçu conforme par le voyageur. */
    RECEIVED,
    /** Réception non conforme : un problème est signalé. */
    PROBLEM,
    /** Colis pas encore reçu au départ du trajet : reporté. */
    DEFERRED,
    /** Colis reçu alors qu'il était reporté (ou le trajet parti) : sans remise au transport. */
    RECEIVED_DEFERRED,
    /** Dossier terminé (livré, annulé ou expiré). */
    CLOSED
}

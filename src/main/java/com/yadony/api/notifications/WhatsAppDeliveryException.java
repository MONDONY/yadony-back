package com.yadony.api.notifications;

/**
 * Meta n'a pas accepté le code pour une raison qui ne tient pas au numéro : jeton expiré, paiement
 * manquant, modèle suspendu, débit dépassé, panne réseau. L'appelant propose un autre moyen de
 * connexion, jamais un SMS de secours.
 *
 * <p>Le message ne porte que la cause technique, jamais le numéro ni le code : il finit dans les
 * logs et dans Sentry.
 */
public class WhatsAppDeliveryException extends RuntimeException {

    public WhatsAppDeliveryException(String deliveryFailure) {
        super("Code non envoyé par WhatsApp (" + deliveryFailure + ")");
    }
}

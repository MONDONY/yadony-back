package com.yadony.api.notifications;

/**
 * Meta refuse le destinataire lui-même (131026 : numéro sans WhatsApp, application trop ancienne ou
 * conditions non acceptées). Sans le numéro : le message finit dans les logs.
 */
public class WhatsAppRecipientException extends RuntimeException {

    public WhatsAppRecipientException(int metaErrorCode) {
        super("Destinataire refusé par WhatsApp (code " + metaErrorCode + ")");
    }
}

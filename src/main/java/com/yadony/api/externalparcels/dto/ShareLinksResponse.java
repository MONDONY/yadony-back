package com.yadony.api.externalparcels.dto;

/**
 * Liens et textes à envoyer aux deux parties, dans la langue de l'appelant. {@code senderPhone} et
 * {@code recipientPhone} (E.164) servent à ouvrir {@code wa.me} ou {@code sms:} côté app : le message part du
 * téléphone du voyageur ou de la société, jamais du serveur.
 */
public record ShareLinksResponse(String trackingUrl, String appUrl, String senderMessage,
                                 String recipientArrivalMessage, String senderPhone, String recipientPhone) {
}

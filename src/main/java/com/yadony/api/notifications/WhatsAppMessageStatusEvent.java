package com.yadony.api.notifications;

/**
 * Avis de Meta sur un message WhatsApp envoyé.
 *
 * @param messageId identifiant rendu à l'envoi ({@code wamid…})
 * @param status    {@code sent}, {@code delivered}, {@code read}, {@code failed} ou autre
 * @param errorCode code d'erreur de Meta, {@code null} si aucun
 */
public record WhatsAppMessageStatusEvent(String messageId, String status, Integer errorCode) {}

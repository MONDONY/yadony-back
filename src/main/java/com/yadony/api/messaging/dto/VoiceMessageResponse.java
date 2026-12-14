package com.yadony.api.messaging.dto;

/** Réponse de {@code POST /conversations/{id}/voice} : identifiant du message Firestore écrit. */
public record VoiceMessageResponse(String messageId) {}

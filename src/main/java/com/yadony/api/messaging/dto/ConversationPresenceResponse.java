package com.yadony.api.messaging.dto;

import java.util.List;
import java.util.UUID;

/**
 * Présence des interlocuteurs, par conversation. Un fil sans présence à montrer (connexion
 * masquée, blocage, fil fermé…) est absent, sans dire pourquoi : un blocage reste indétectable.
 */
public record ConversationPresenceResponse(List<Item> items) {

    /**
     * @param lastSeenSecondsAgo durée et non date : l'horloge du téléphone ne fausse rien.
     */
    public record Item(UUID conversationId, boolean online, long lastSeenSecondsAgo) {}
}

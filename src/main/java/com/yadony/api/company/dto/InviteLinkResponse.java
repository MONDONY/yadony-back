package com.yadony.api.company.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Lien d'invitation tout juste créé. {@code url} porte le jeton : elle n'est renvoyée qu'ici, une seule fois, pour que
 * l'app ouvre WhatsApp avec le message prêt. Le serveur ne garde que l'empreinte du jeton.
 */
public record InviteLinkResponse(String url, OffsetDateTime expiresAt, UUID linkId) {}

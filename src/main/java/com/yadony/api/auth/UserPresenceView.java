package com.yadony.api.auth;

import java.time.LocalDateTime;
import java.util.UUID;

/** Dernière connexion (UTC) d'un utilisateur qui accepte de la montrer. */
public interface UserPresenceView {

    UUID getId();

    LocalDateTime getLastSeenAt();
}

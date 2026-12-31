package com.yadony.api.smsotp;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Sort d'un code envoyé par WhatsApp, d'après les avis de Meta. Ils arrivent en double et dans le
 * désordre : {@link #replaceable()} dit quels états un avis peut remplacer, pour ne jamais reculer.
 */
public enum CodeDeliveryStatus {
    SENT, DELIVERED, READ, FAILED;

    /** États que celui-ci remplace, lui compris : un avis en double ne change rien. */
    Set<CodeDeliveryStatus> replaceable() {
        return switch (this) {
            case SENT -> EnumSet.of(SENT);
            case DELIVERED -> EnumSet.of(SENT, DELIVERED);
            case READ -> EnumSet.of(SENT, DELIVERED, READ);
            case FAILED -> EnumSet.of(SENT, FAILED);
        };
    }

    /** Statut de Meta (« delivered »), vide s'il ne nous concerne pas (« played », « deleted »). */
    static Optional<CodeDeliveryStatus> fromMeta(String status) {
        try {
            return status == null ? Optional.empty() : Optional.of(valueOf(status.toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}

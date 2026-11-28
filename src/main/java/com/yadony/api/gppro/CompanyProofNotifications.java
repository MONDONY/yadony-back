package com.yadony.api.gppro;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.notifications.NotificationDispatcher;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/**
 * Notifications du justificatif de société, dans la langue de la société. Jamais le numéro d'entreprise ni le motif
 * d'un refus dans le texte (le motif reste côté administration).
 */
@Component
class CompanyProofNotifications {

    /** Justificatif accepté : décision de l'admin sur les versements, toujours envoyée. */
    public static final String ACCEPTED = "COMPANY_PROOF_ACCEPTED";
    /** Justificatif refusé : décision de l'admin, les versements restent retenus ; toujours envoyée. */
    public static final String REFUSED = "COMPANY_PROOF_REFUSED";
    /** Rappel (hebdomadaire, après une livraison en espèces, ou envoyé par l'admin) : suit « Rappels et conseils ». */
    public static final String REMINDER = "COMPANY_PROOF_REMINDER";

    private final NotificationDispatcher dispatcher;

    CompanyProofNotifications(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    void accepted(UUID userId) {
        send(userId, "company-proof-accepted", ACCEPTED);
    }

    void refused(UUID userId) {
        send(userId, "company-proof-refused", REFUSED);
    }

    void reminder(UUID userId) {
        send(userId, "company-proof-reminder", REMINDER);
    }

    private void send(UUID userId, String key, String type) {
        Messages m = dispatcher.messagesFor(userId);
        dispatcher.notifyUser(userId, m.get("notification." + key + ".title"), m.get("notification." + key + ".body"),
                Map.of("type", type));
    }
}

package com.yadony.api.notifications;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationTypesTest {

    /**
     * Garde-fou de synchronisation : le client Flutter tient la même liste dans
     * {@code notification_service.dart} pour décider quels pushes accuser depuis
     * l'arrière-plan. Un type ajouté ici sans être ajouté là-bas deviendrait
     * critique côté serveur sans jamais être accusé — donc doublé par un SMS à
     * chaque envoi. Ce test force à traiter les deux côtés dans le même geste.
     */
    @Test
    void criticalSet_isExactlySharedWithTheFlutterClient() {
        assertThat(NotificationTypes.CRITICAL)
                .containsExactlyInAnyOrder(
                        "PAYMENT_RELEASED", "DELIVERY_CONFIRMED", "DISPUTE_OPENED",
                        "HANDOVER_REMINDER_H2", "TRIP_RESCHEDULED");
    }

    @Test
    void isCritical_criticalTypes_returnTrue() {
        assertThat(NotificationTypes.isCritical("PAYMENT_RELEASED")).isTrue();
        assertThat(NotificationTypes.isCritical("DELIVERY_CONFIRMED")).isTrue();
        assertThat(NotificationTypes.isCritical("DISPUTE_OPENED")).isTrue();
        assertThat(NotificationTypes.isCritical("HANDOVER_REMINDER_H2")).isTrue();
    }

    @Test
    void isCritical_nullOrOtherType_returnsFalse() {
        assertThat(NotificationTypes.isCritical(null)).isFalse();
        assertThat(NotificationTypes.isCritical("BID_CREATED")).isFalse();
        // Supplément de prix : jamais de SMS de repli (décision du 19/10/2026).
        assertThat(NotificationTypes.isCritical("BID_SUPPLEMENT_REQUESTED")).isFalse();
        assertThat(NotificationTypes.isCritical("BID_SUPPLEMENT_PAID")).isFalse();
        // Modification d'un colis : jamais de SMS de repli (voir BidAmendmentNotificationListenerTest#notCritical).
        assertThat(NotificationTypes.isCritical("BID_AMENDMENT_REQUESTED")).isFalse();
        assertThat(NotificationTypes.isCritical("")).isFalse();
    }

    // ── Relance de vérification d'identité ────────────────────────────────────
    // Le push et le feed gardent KYC_ACTION_REQUIRED (l'app ouvre l'écran de vérification) ;
    // seules les règles internes (réglages, plafonds, e-mail) suivent le type effectif.

    @Test
    void effectiveType_drapeauReminder_donneTypeRelance() {
        assertThat(NotificationTypes.effectiveType("KYC_ACTION_REQUIRED",
                Map.of("type", "KYC_ACTION_REQUIRED", "reminder", "true")))
                .isEqualTo(NotificationTypes.KYC_VERIFICATION_REMINDER)
                .isEqualTo("KYC_VERIFICATION_REMINDER");
    }

    @Test
    void effectiveType_sansDrapeau_inchange() {
        assertThat(NotificationTypes.effectiveType("KYC_ACTION_REQUIRED", Map.of("type", "KYC_ACTION_REQUIRED")))
                .isEqualTo("KYC_ACTION_REQUIRED");
        assertThat(NotificationTypes.effectiveType("KYC_ACTION_REQUIRED", Map.of("reminder", "false")))
                .isEqualTo("KYC_ACTION_REQUIRED");
        // Le drapeau ne vaut que pour la vérification d'identité.
        assertThat(NotificationTypes.effectiveType("BID_CREATED", Map.of("reminder", "true")))
                .isEqualTo("BID_CREATED");
        assertThat(NotificationTypes.effectiveType(null, Map.of("reminder", "true"))).isNull();
    }

    @Test
    void effectiveType_dataNull_inchange() {
        assertThat(NotificationTypes.effectiveType("KYC_ACTION_REQUIRED", null)).isEqualTo("KYC_ACTION_REQUIRED");
        assertThat(NotificationTypes.effectiveType("bid_negotiation_message", null)).isEqualTo("bid_negotiation_message");
    }

    // ── Transport payé dans le fil d'un trajet ────────────────────────────────
    // Le push et le feed gardent bid_negotiation_message (l'app ouvre et relit le fil) ; les règles
    // du serveur suivent le type effectif, un paiement et non un message du fil.

    @Test
    void effectiveType_paiementRecuDuFil_donneTypePaiement() {
        assertThat(NotificationTypes.effectiveType("bid_negotiation_message",
                Map.of("type", "bid_negotiation_message", "bidId", "b", "event", "PAYMENT_RECEIVED")))
                .isEqualTo(NotificationTypes.BID_NEGOTIATION_PAYMENT_RECEIVED)
                .isEqualTo("BID_NEGOTIATION_PAYMENT_RECEIVED");
    }

    @Test
    void effectiveType_messageDuFil_inchange() {
        assertThat(NotificationTypes.effectiveType("bid_negotiation_message",
                Map.of("type", "bid_negotiation_message", "kind", "ACCEPT")))
                .isEqualTo("bid_negotiation_message");
        assertThat(NotificationTypes.effectiveType("bid_negotiation_message", Map.of("event", "OTHER")))
                .isEqualTo("bid_negotiation_message");
        // Le champ event ne vaut que pour le fil d'un trajet.
        assertThat(NotificationTypes.effectiveType("BID_CREATED", Map.of("event", "PAYMENT_RECEIVED")))
                .isEqualTo("BID_CREATED");
    }
}

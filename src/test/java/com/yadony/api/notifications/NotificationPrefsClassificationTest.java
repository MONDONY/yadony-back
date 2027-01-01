package com.yadony.api.notifications;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FLUTTER-GB : un type de notification absent de {@code TYPE_TO_PREF} part toujours, quoi
 * que l'utilisateur ait réglé. Ce test lit le code de production et exige que chaque type
 * émis soit soit rattaché à un interrupteur, soit déclaré volontairement non réglable.
 */
class NotificationPrefsClassificationTest {

    /** {@code "type", "X"} dans un {@code Map.of(...)} de données de notification. */
    private static final Pattern DATA_TYPE = Pattern.compile("\"type\",\\s*\"([A-Za-z_]+)\"");
    /** Constantes de type : {@code NOTIFICATION_TYPE = "X"}, {@code TYPE = "X"}, {@code *Notifications}. */
    private static final Pattern CONSTANT_TYPE = Pattern.compile(
            "static final String (?:NOTIFICATION_TYPE|TYPE) = \"([A-Za-z_]+)\"");
    private static final Pattern NOTIFICATIONS_CONSTANT = Pattern.compile(
            "public static final String [A-Z_]+ = \"([A-Za-z_]+)\"");

    /** Chaînes captées par le motif sans être des types de notification. */
    private static final Set<String> NOT_NOTIFICATIONS = Set.of(
            "IMAGE",    // type d'un message Firestore (FirestoreService)
            "VOICE",    // type d'un message vocal Firestore (FirestoreService, YADO-2249)
            "MMO",      // type de partie pawaPay (PawapayClient)
            "payments", // type de ressource d'une réponse admin (AdminPaymentController)
            "json_object", // format de réponse JSON d'un fournisseur LLM (OpenAiCompatibleClient)
            "template", "body", "button", "text" // message de l'API WhatsApp de Meta (WhatsAppCodeSender)
    );

    @Test
    void everyEmittedTypeIsEitherControlledByAPreferenceOrDeclaredAlwaysOn() throws IOException {
        Set<String> unclassified = new TreeSet<>();
        for (String type : emittedTypes()) {
            if (NOT_NOTIFICATIONS.contains(type)) continue;
            boolean controlled = NotificationPrefsService.TYPE_TO_PREF.containsKey(type);
            boolean alwaysOn = NotificationPrefsService.isAlwaysOn(type);
            if (!controlled && !alwaysOn) unclassified.add(type);
        }
        assertThat(unclassified)
                .as("Types émis sans réglage ni déclaration « toujours actif » : les ajouter à "
                        + "TYPE_TO_PREF ou à ALWAYS_ON dans NotificationPrefsService")
                .isEmpty();
    }

    /** Notation après livraison : une relance, réglable par « Rappels et conseils ». */
    @Test
    void invitationsEtRappelsDAvis_suiventRappelsEtConseils() {
        assertThat(NotificationPrefsService.TYPE_TO_PREF.get("RATING_REQUESTED")).isEqualTo("pushRemindersTips");
        assertThat(NotificationPrefsService.TYPE_TO_PREF.get("RATING_REMINDER")).isEqualTo("pushRemindersTips");
    }

    /**
     * Rappels J-2 et J-1 d'un achat en ligne pas encore reçu : opérationnels (sans réception avant le départ, le colis est
     * reporté), classés avec les notifications du colis engagé, comme une échéance de retour. Couper « Rappels et
     * conseils » ne les fait jamais taire.
     */
    @Test
    void rappelsDAchatEnLigne_suiventLeColisEtPasLesConseils() {
        assertThat(NotificationPrefsService.TYPE_TO_PREF.get("SHOPPING_REMINDER"))
                .isEqualTo(NotificationPrefsService.SENDER_OR_TRAVELER)
                .isEqualTo(NotificationPrefsService.TYPE_TO_PREF.get("RETURN_DEADLINE_WARNING"))
                .isNotEqualTo("pushRemindersTips");
    }

    /**
     * Remise ou livraison à confirmer : écran bloquant, action attendue avant la validation ou le litige à 48 h.
     * Toujours active, jamais coupée par un réglage (revue finale, Important 5).
     */
    @Test
    void confirmationDeRemiseOuLivraison_estToujoursActive() {
        assertThat(NotificationPrefsService.isAlwaysOn(NotificationTypes.HANDOVER_CONFIRMATION_PENDING)).isTrue();
        assertThat(NotificationPrefsService.TYPE_TO_PREF).doesNotContainKey(NotificationTypes.HANDOVER_CONFIRMATION_PENDING);
    }

    @Test
    void noTypeIsBothControlledAndAlwaysOn() {
        Set<String> both = new TreeSet<>();
        for (String type : NotificationPrefsService.TYPE_TO_PREF.keySet()) {
            if (NotificationPrefsService.isAlwaysOn(type)) both.add(type);
        }
        assertThat(both).as("Un type toujours actif ne doit pas figurer dans TYPE_TO_PREF").isEmpty();
    }

    /**
     * Le type effectif d'une relance de vérification n'est jamais écrit dans un {@code Map.of}
     * (le push garde {@code KYC_ACTION_REQUIRED}) : le scan ne le voit pas, d'où ce test dédié.
     * Une relance se coupe par « Rappels et conseils » et n'est pas toujours active, sans quoi
     * elle échapperait au plafond du jour ; le vrai refus, lui, le reste.
     */
    @Test
    void relanceDeVerification_suitLesRappels_etLeVraiRefusResteToujoursActif() {
        assertThat(NotificationPrefsService.TYPE_TO_PREF)
                .containsEntry(NotificationTypes.KYC_VERIFICATION_REMINDER, "pushRemindersTips");
        assertThat(NotificationPrefsService.isAlwaysOn(NotificationTypes.KYC_VERIFICATION_REMINDER)).isFalse();
        assertThat(NotificationPrefsService.isAlwaysOn("KYC_ACTION_REQUIRED")).isTrue();
    }

    /**
     * « Transport payé » du fil d'un trajet : type effectif jamais écrit dans un {@code Map.of} (le push garde
     * {@code bid_negotiation_message}), d'où ce test dédié. Argent : toujours actif, hors réglage des négociations et
     * hors plafond du jour, à la différence des messages du fil.
     */
    @Test
    void paiementRecuDuFil_estToujoursActif_etLesMessagesDuFilRestentReglables() {
        assertThat(NotificationPrefsService.isAlwaysOn(NotificationTypes.BID_NEGOTIATION_PAYMENT_RECEIVED)).isTrue();
        assertThat(NotificationPrefsService.TYPE_TO_PREF)
                .doesNotContainKey(NotificationTypes.BID_NEGOTIATION_PAYMENT_RECEIVED)
                .containsEntry("bid_negotiation_message", "pushActivityNegotiations");
        assertThat(NotificationPrefsService.isFeedOnly(NotificationTypes.BID_NEGOTIATION_PAYMENT_RECEIVED)).isFalse();
    }

    @Test
    void scanFindsTheKnownEmitters() throws IOException {
        // Garde-fou du test lui-même : si le motif cessait de capter quoi que ce soit,
        // le premier test passerait à vide.
        assertThat(emittedTypes()).contains(
                "TRIP_ARRIVED", "CALL_MISSED", "FIRST_ACTION_REMINDER", "BID_CREATED",
                "automation_capacity_free", "negotiation_deposit_pending");
    }

    private static Set<String> emittedTypes() throws IOException {
        Set<String> types = new TreeSet<>();
        Path root = Path.of("src/main/java/com/yadony/api");
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                collect(DATA_TYPE.matcher(source), types);
                collect(CONSTANT_TYPE.matcher(source), types);
                if (file.getFileName().toString().endsWith("Notifications.java")) {
                    collect(NOTIFICATIONS_CONSTANT.matcher(source), types);
                }
            }
        }
        return types;
    }

    private static void collect(Matcher m, Set<String> into) {
        while (m.find()) into.add(m.group(1));
    }
}

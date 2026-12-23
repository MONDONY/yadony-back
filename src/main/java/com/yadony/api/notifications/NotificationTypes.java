package com.yadony.api.notifications;

import java.util.Map;
import java.util.Set;

/**
 * Types de notification critiques, au sens « l'utilisateur doit être joint ».
 *
 * <p>Ces trois-là ignorent les préférences de push ({@code NotificationPrefsService})
 * et déclenchent un SMS de repli si aucun ACK n'arrive dans les 60 s
 * ({@code SmsFallbackScheduler}). Leur push porte aussi {@code content-available}
 * côté APNS, sans quoi iOS ne réveillerait pas l'application et l'ACK ne
 * pourrait jamais partir tant que l'utilisateur n'ouvre pas la notification —
 * le SMS partirait alors systématiquement.
 *
 * <p>Le client Flutter tient la même liste dans {@code notification_service.dart} :
 * toute modification ici doit y être reportée, sinon un type devient critique
 * côté serveur sans être accusé côté client.
 *
 * <p>Tient aussi le <b>type effectif</b> d'une notification ({@link #effectiveType}) : le type
 * selon lequel le serveur applique ses règles (réglages, heures calmes, plafonds, délais de
 * calme, e-mail), quand il diffère du type porté par le push et le feed.
 */
public final class NotificationTypes {

    private NotificationTypes() {}

    public static final Set<String> CRITICAL = Set.of(
            "PAYMENT_RELEASED", "DELIVERY_CONFIRMED", "DISPUTE_OPENED",
            "HANDOVER_REMINDER_H2", "TRIP_RESCHEDULED"
    );

    public static boolean isCritical(String type) {
        return type != null && CRITICAL.contains(type);
    }

    /**
     * Relance automatique de la vérification d'identité. Jamais émis tel quel : le push et le
     * feed gardent {@code KYC_ACTION_REQUIRED}, que l'app sait ouvrir sur l'écran de
     * vérification, avec le drapeau {@code reminder=true}. Seules les règles du serveur suivent
     * ce type : réglable par « Rappels et conseils », compté dans les plafonds du jour, e-mail
     * avec désinscription en un clic.
     */
    public static final String KYC_VERIFICATION_REMINDER = "KYC_VERIFICATION_REMINDER";

    /**
     * Remise ou livraison à confirmer : déclaration, réponse ou relance de la tâche des déclarations
     * ({@code tracking.declaration}). L'app recharge alors la liste des confirmations en attente.
     */
    public static final String HANDOVER_CONFIRMATION_PENDING = "HANDOVER_CONFIRMATION_PENDING";

    /**
     * « Avez-vous livré le colis de X ? » d'un colis hors Yadony arrivé : créateur du trajet et porteur, relancé par
     * {@code externalparcels.ExternalDeliveryQuestionScheduler}. Pas critique : Yadony n'envoie aucun SMS pour ces
     * colis (l'équipe prévient elle-même les parties), et la question reste dans la liste « à confirmer ».
     */
    public static final String EXTERNAL_DELIVERY_QUESTION = "EXTERNAL_DELIVERY_QUESTION";

    /**
     * « Roue prête » : rappel choisi par la personne (éteint par défaut), push seul, sans ligne dans le feed. Jamais
     * critique : aucun SMS de repli. L'app ouvre {@code /profile/wheel} d'après ce type : elle ne lit pas {@code route}.
     */
    public static final String WHEEL_READY = "WHEEL_READY";

    static final String KYC_ACTION_REQUIRED = "KYC_ACTION_REQUIRED";
    public static final String REMINDER_FLAG = "reminder";

    /** Type des notifications du fil de négociation d'un trajet ({@code bids/{id}/negotiation}). */
    static final String BID_NEGOTIATION_MESSAGE = "bid_negotiation_message";
    /** Champ {@code event} d'un {@link #BID_NEGOTIATION_MESSAGE} qui n'est pas un message du fil. */
    static final String EVENT_KEY = "event";
    /** Valeur de {@link #EVENT_KEY} : l'expéditeur a payé le transport par carte. */
    static final String PAYMENT_RECEIVED_EVENT = "PAYMENT_RECEIVED";

    /**
     * « Transport payé » du voyageur, prix convenu dans le fil d'un trajet. Jamais émis tel quel : le push et le
     * feed gardent {@code bid_negotiation_message} (l'app ouvre le fil et le relit), avec {@code event=PAYMENT_RECEIVED}.
     * Seules les règles du serveur suivent ce type : argent, donc toujours actif (ni réglage ni plafond du jour),
     * et jamais retenu par le délai de calme des messages du fil, qui l'aurait avalé quand l'accord vient d'y être
     * conclu.
     */
    public static final String BID_NEGOTIATION_PAYMENT_RECEIVED = "BID_NEGOTIATION_PAYMENT_RECEIVED";

    /**
     * Type selon lequel appliquer les règles d'envoi. {@code KYC_ACTION_REQUIRED} avec
     * {@code reminder=true} est une relance ({@link #KYC_VERIFICATION_REMINDER}) ; sans le
     * drapeau, c'est une décision et le type reste inchangé, comme tout autre type.
     * {@code bid_negotiation_message} avec {@code event=PAYMENT_RECEIVED} est un paiement
     * ({@link #BID_NEGOTIATION_PAYMENT_RECEIVED}), pas un message du fil.
     */
    public static String effectiveType(String type, Map<String, String> data) {
        if (KYC_ACTION_REQUIRED.equals(type) && data != null && "true".equals(data.get(REMINDER_FLAG))) {
            return KYC_VERIFICATION_REMINDER;
        }
        if (BID_NEGOTIATION_MESSAGE.equals(type) && data != null
                && PAYMENT_RECEIVED_EVENT.equals(data.get(EVENT_KEY))) {
            return BID_NEGOTIATION_PAYMENT_RECEIVED;
        }
        return type;
    }
}

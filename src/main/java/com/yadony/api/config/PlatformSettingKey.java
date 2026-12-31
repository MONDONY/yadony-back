package com.yadony.api.config;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;

import java.util.Arrays;

/**
 * Les parametres plateforme editables.
 *
 * <p>⚠️ {@code URGENCY_THRESHOLD_DAYS} est bien en JOURS : la property historique est
 * {@code yadony.urgency.threshold-days} (defaut 3) et le contrat public expose
 * {@code {"thresholdDays": 3}}. Renommer en heures multiplierait le seuil par 24.
 *
 * <p>{@code PRO_ENABLED} est le feature flag de l'offre PRO : faux, l'application mobile
 * masque toute entree PRO ET le serveur cesse d'appliquer les quotas reserves aux comptes
 * standard (il n'y a plus rien a vendre pour les depasser). Il permet de livrer
 * l'application avant l'ouverture commerciale du PRO, puis d'allumer l'offre depuis le
 * back-office sans redeploiement.
 *
 * <p>{@code KYC_DIDIT_ENABLED} choisit le fournisseur des NOUVELLES verifications d'identite :
 * faux, Stripe Identity ; vrai, Didit. Les sessions deja ouvertes continuent d'etre relues
 * chez le fournisseur qui les a produites, quel que soit ce reglage. Cle temporaire, a
 * supprimer avec l'implementation Stripe une fois Didit eprouve.
 *
 * <p>{@code CRITICAL_SMS_FALLBACK_ENABLED} controle UNIQUEMENT le SMS de repli envoye par
 * {@code SmsFallbackScheduler} quand une notification push critique (remise a J-2,
 * livraison confirmee, versement libere, litige ouvert, trajet reporte) reste sans accuse
 * de reception 60 secondes — chaque envoi est facture. Distinct de {@code SMS_ENABLED}, qui
 * coupe en plus les codes OTP de connexion : desactiver celui-ci coupe UNIQUEMENT ce repli,
 * jamais l'authentification. Faux par defaut : a activer depuis le back-office au besoin.
 *
 * <p>{@code SMS_OTP_REGISTERED_NUMBERS_ONLY} : vrai, un code SMS de connexion ne part que vers
 * un numéro déjà porté par un compte, ou vers le numéro qu'un compte connecté ajoute à son
 * profil ; l'inscription se fait alors par email, Google ou Apple. Parade au pompage de SMS du
 * 08/11/2026 (des dizaines de numéros inconnus, un code chacun). Faux rouvre l'inscription par
 * SMS à tout numéro. Amorcé depuis {@code YADONY_SMS_OTP_REGISTERED_NUMBERS_ONLY} (vrai par
 * défaut), puis piloté depuis le back-office ; ligne absente : vrai, la position sûre.
 *
 * <p>{@code SMS_OTP_MAX_NUMBERS_PER_ACCOUNT} : nombre de numéros différents pour lesquels un
 * même compte connecté peut demander un code SMS sur 24 h. À ce nombre, le compte est suspendu
 * automatiquement et le back-office alerté (bornes 2 à 20, défaut 3).
 *
 * <p>{@code SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL} et {@code SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL} : plafond
 * des SMS de code envoyés par toute l'app, sur 1 h et sur 24 h glissantes. Au-delà, plus aucun code
 * ne part (503, alerte Sentry) et les utilisateurs passent par email, Google ou Apple : c'est la
 * facture SMS maximale, quoi que fasse un attaquant. Amorcés depuis
 * {@code YADONY_SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL} / {@code _PER_DAY_GLOBAL} (30 et 150), bornes
 * 1 à 1000 et 1 à 10000, puis pilotés depuis le back-office.
 *
 * <p>{@code SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR} : nombre de nouveaux numéros d'un même pays
 * (sans compte, sans code validé) qui peuvent recevoir un code SMS sur 1 h glissante, et quatre fois
 * plus sur 24 h. Au-delà, seuls les numéros déjà inscrits de ce pays reçoivent un code et le
 * back-office est alerté ; les autres pays ne sont pas touchés. Parade au pompage du 28/12/2026
 * (28 numéros ivoiriens en 8 minutes, aucun code validé). Défaut 5, bornes 1 à 500.
 *
 * <p>{@code SMS_BLOCKED_COUNTRY_CODES} : indicatifs (« 221,225 ») vers lesquels aucun SMS ne part,
 * ni code de connexion (503 {@code sms-otp-disabled}, {@code reason: country-blocked}) ni SMS de
 * notification. Les SMS Twilio vers l'Afrique étaient facturés et marqués « Delivered » sans
 * jamais arriver (08/11/2026). Vide : aucun pays bloqué. Amorcé depuis
 * {@code YADONY_SMS_BLOCKED_COUNTRY_CODES} (par défaut les indicatifs africains de
 * {@code allowed-country-codes}), puis piloté depuis le back-office ; ligne absente : la liste
 * par défaut, la position sûre.
 *
 * <p>{@code WHATSAPP_OTP_COUNTRY_CODES} : indicatifs dont le code de connexion part par WhatsApp (Meta),
 * même s'ils figurent dans {@code SMS_BLOCKED_COUNTRY_CODES}, et sans jamais de SMS de secours. Vide (le
 * défaut) : WhatsApp est coupé. {@code WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL} et {@code _PER_DAY_GLOBAL} :
 * plafonds propres à WhatsApp (100 et 250), pour qu'un pompage de SMS ne le coupe pas, et inversement.
 * 250 est aussi la limite de Meta sur 24 h tant que l'entreprise n'est pas vérifiée. Aucune property.
 *
 * <p>{@code PHOTO_PURGE_ENABLED} : faux, la purge des photos (après livraison, orphelins,
 * historique) tourne à blanc et ne supprime rien de R2. Le premier passage réel est
 * irréversible : on l'allume après avoir lu le décompte à blanc dans le panel.
 *
 * <p>{@code FLIGHTS_ENABLED} est le feature flag des billets d'avion en affiliation
 * (package {@code flights}) : faux, toutes les routes {@code /flights/**} et
 * {@code /me/flight-alerts} répondent 503 {@code flights-unavailable}, le scheduler des
 * alertes ne fait rien et l'application garde sa barre de navigation d'avant (sans
 * l'onglet Billets). Faux par défaut : on l'allume depuis le back-office, sans
 * redéploiement, une fois le compte Travelpayouts prêt.
 *
 * <p>{@code CHAT_PHONE_SHARING_ENABLED} : vrai, les messages texte du chat peuvent contenir un
 * numéro de téléphone (les e-mails, liens, messageries externes et coordonnées bancaires restent
 * bloqués). Faux par défaut : le blocage actuel s'applique. Recopié dans Firestore
 * ({@code config/chat.phoneSharing}) par {@code ChatConfigMirror}, car ce sont les règles
 * Firestore qui font foi pour l'envoi ; exposé à l'application par
 * {@code GET /config/chat-phone-sharing}.
 *
 * <p>{@code TRANSPORT_ROAD_ENABLED} et {@code TRANSPORT_BOAT_ENABLED} sont les interrupteurs des
 * modes de transport route et bateau (l'avion reste le mode historique, toujours ouvert).
 * Faux par défaut : tant qu'un mode est éteint, l'application le masque. Route éteinte : les
 * trajets voiture et bus restent acceptés (dony-pro et l'assistant les publient déjà), seules les
 * demandes d'envoi de ce mode sont refusées. Bateau éteint : la création d'un trajet bateau et
 * les demandes d'envoi bateau sont refusées (un trajet bateau déjà en base reste modifiable).
 * Tant que les deux sont éteints, la correspondance demandes-trajets ignore le mode. Amorcés une seule fois depuis
 * {@code YADONY_TRANSPORT_ROAD_ENABLED} / {@code YADONY_TRANSPORT_BOAT_ENABLED}, puis pilotés
 * depuis le back-office sans redéploiement. Exposés à l'application par
 * {@code GET /config/transport-modes}.
 *
 * <p>{@code PAYMENTS_PAYPAL_ENABLED}, {@code PAYMENTS_APPLE_PAY_ENABLED} et
 * {@code PAYMENTS_GOOGLE_PAY_ENABLED} sont les drapeaux des moyens de paiement de la feuille
 * de paiement (YADONY-FLUTTER-PROD-11). PayPal faux : « paypal » n'est jamais ajouté aux
 * {@code payment_method_types} des PaymentIntent (Stripe refuse sinon le PaymentIntent tant que
 * la capacité {@code paypal_payments} n'est pas active). Apple Pay ou Google Pay faux :
 * l'application, qui lit {@code GET /config/payment-methods} à chaque ouverture de la feuille,
 * ne montre pas le bouton (sans certificat de traitement Apple, la feuille Apple Pay se
 * referme sur un faux « annulé »). Faux par défaut, amorcés depuis
 * {@code PAYMENTS_*_ENABLED} au premier démarrage, puis pilotés depuis le back-office sans
 * redéploiement. À n'allumer qu'une fois le moyen configuré chez Stripe (et Apple).
 */
public enum PlatformSettingKey {

    COMMISSION_RATE("commission_rate", PlatformSettingType.DECIMAL),
    URGENCY_THRESHOLD_DAYS("urgency_threshold_days", PlatformSettingType.INTEGER),
    REIMBURSEMENT_CAP_EUR("reimbursement_cap_eur", PlatformSettingType.DECIMAL),
    SMS_ENABLED("sms_enabled", PlatformSettingType.BOOLEAN),
    SMS_OTP_REGISTERED_NUMBERS_ONLY("sms_otp_registered_numbers_only", PlatformSettingType.BOOLEAN),
    SMS_OTP_MAX_NUMBERS_PER_ACCOUNT("sms_otp_max_numbers_per_account", PlatformSettingType.INTEGER),
    SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL("sms_otp_max_sends_per_hour_global", PlatformSettingType.INTEGER),
    SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL("sms_otp_max_sends_per_day_global", PlatformSettingType.INTEGER),
    SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR("sms_otp_max_new_numbers_per_country_per_hour",
            PlatformSettingType.INTEGER),
    SMS_BLOCKED_COUNTRY_CODES("sms_blocked_country_codes", PlatformSettingType.CALLING_CODES),
    WHATSAPP_OTP_COUNTRY_CODES("whatsapp_otp_country_codes", PlatformSettingType.CALLING_CODES),
    WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL("whatsapp_otp_max_sends_per_hour_global", PlatformSettingType.INTEGER),
    WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL("whatsapp_otp_max_sends_per_day_global", PlatformSettingType.INTEGER),
    PRO_ENABLED("pro_enabled", PlatformSettingType.BOOLEAN),
    KYC_DIDIT_ENABLED("kyc_didit_enabled", PlatformSettingType.BOOLEAN),
    CRITICAL_SMS_FALLBACK_ENABLED("critical_sms_fallback_enabled", PlatformSettingType.BOOLEAN),
    PHOTO_RETENTION_DAYS_AFTER_DELIVERY("photo_retention_days_after_delivery", PlatformSettingType.INTEGER),
    PHOTO_UPLOAD_DAILY_QUOTA("photo_upload_daily_quota", PlatformSettingType.INTEGER),
    TRACKING_PHOTOS_MAX_PER_BID("tracking_photos_max_per_bid", PlatformSettingType.INTEGER),
    PHOTO_PURGE_ENABLED("photo_purge_enabled", PlatformSettingType.BOOLEAN),
    FLIGHTS_ENABLED("flights_enabled", PlatformSettingType.BOOLEAN),
    CHAT_PHONE_SHARING_ENABLED("chat_phone_sharing_enabled", PlatformSettingType.BOOLEAN),
    TRANSPORT_ROAD_ENABLED("transport_road_enabled", PlatformSettingType.BOOLEAN),
    TRANSPORT_BOAT_ENABLED("transport_boat_enabled", PlatformSettingType.BOOLEAN),
    ASSISTANT_DAILY_QUOTA("assistant_daily_quota", PlatformSettingType.INTEGER),
    ASSISTANT_FORM_DRAFT_DAILY_QUOTA("assistant_form_draft_daily_quota", PlatformSettingType.INTEGER),
    PAYMENTS_PAYPAL_ENABLED("payments_paypal_enabled", PlatformSettingType.BOOLEAN),
    PAYMENTS_APPLE_PAY_ENABLED("payments_apple_pay_enabled", PlatformSettingType.BOOLEAN),
    PAYMENTS_GOOGLE_PAY_ENABLED("payments_google_pay_enabled", PlatformSettingType.BOOLEAN),
    REMOTE_CONFIG_FETCH_MINUTES("remote_config_fetch_minutes", PlatformSettingType.INTEGER),
    INDIVIDUAL_TRIPS_ALERT_THRESHOLD("individual_trips_alert_threshold", PlatformSettingType.INTEGER),
    DAC7_ENABLED("dac7_enabled", PlatformSettingType.BOOLEAN),
    DAC7_REMINDERS_ENABLED("dac7_reminders_enabled", PlatformSettingType.BOOLEAN),
    SUPPORT_WHATSAPP_NUMBER("support_whatsapp_number", PlatformSettingType.PHONE_E164),
    ADMIN_HELP_ASSISTANT_ENABLED("admin_help_assistant_enabled", PlatformSettingType.BOOLEAN),
    ADMIN_HELP_DAILY_QUOTA("admin_help_daily_quota", PlatformSettingType.INTEGER);

    /**
     * Centre d'aide de la console admin : {@code ADMIN_HELP_ASSISTANT_ENABLED} allume l'assistant de la console
     * (la documentation et sa recherche restent toujours ouvertes) ; {@code ADMIN_HELP_DAILY_QUOTA} borne ses
     * questions par administrateur et par jour UTC (bornes 1 à 1000). Aucune property : allumé et 60 par défaut,
     * réglés depuis le panel admin ; ligne absente : ces défauts.
     */
    public static final int DEFAULT_ADMIN_HELP_DAILY_QUOTA = 60;

    /**
     * {@code SUPPORT_WHATSAPP_NUMBER} : numéro WhatsApp de l'équipe Yadony (format international, « +33… »).
     * L'application l'affiche en tête de l'écran Support et du Centre d'aide ; sans WhatsApp sur le téléphone, elle
     * propose d'appeler ou d'écrire par SMS à ce numéro. Aucune property : réglé depuis le panel admin, servi par
     * {@code GET /config/support-contact}. Vide (le défaut) : la carte n'est pas affichée.
     */

    /**
     * DAC7 : {@code DAC7_ENABLED} ouvre la collecte (écran « Informations fiscales » et ses endpoints, pages admin,
     * export) ; {@code DAC7_REMINDERS_ENABLED} y ajoute les messages (invite à l'acceptation d'une réservation,
     * rappels à 14 et 30 jours). Les messages exigent la collecte : les allumer seuls est refusé (422), et éteindre
     * la collecte les coupe aussi. Faux par défaut, amorcés UNE fois depuis {@code YADONY_DAC7_ENABLED} et
     * {@code YADONY_DAC7_REMINDERS_ENABLED}, puis pilotés depuis le back-office sans redéploiement (changer la
     * variable ensuite ne fait plus rien) ; chaque changement est audité (ancienne et nouvelle valeur, auteur).
     * À n'allumer en production qu'après la mise à jour de la politique de confidentialité et des CGU (préavis de
     * 30 jours) et la validation des textes par l'avocat. Ligne absente : éteint, la position sûre.
     */

    /**
     * Lot 4 : un particulier est signalé à l'équipe (et reçoit la question « Confirmez votre statut ») au-delà de ce
     * nombre de trajets publiés dans le mois civil en cours (Europe/Paris, avec ou sans réservation, brouillons, annulés
     * et retirés exclus). Jamais de blocage. Aucune property : défaut 4,
     * bornes 1 à 100, réglé depuis le panel admin ; ligne absente, illisible ou hors bornes : le défaut.
     */
    public static final int DEFAULT_INDIVIDUAL_TRIPS_ALERT_THRESHOLD = 4;
    public static final int MIN_INDIVIDUAL_TRIPS_ALERT_THRESHOLD = 1;
    /** Même borne que le CHECK {@code individual_frequency_flags_threshold_check} (V373) : les changer ensemble. */
    public static final int MAX_INDIVIDUAL_TRIPS_ALERT_THRESHOLD = 100;

    /**
     * Intervalle minimal, en minutes, entre deux relectures de Firebase Remote Config par l'application.
     * Connu avant de lire Remote Config, il passe par {@code GET /config/remote-config-refresh}.
     * Aucune property : défaut 60, bornes 5 à 1440 (24 h), réglé depuis le panel admin.
     */
    public static final int DEFAULT_REMOTE_CONFIG_FETCH_MINUTES = 60;
    public static final int MIN_REMOTE_CONFIG_FETCH_MINUTES = 5;
    public static final int MAX_REMOTE_CONFIG_FETCH_MINUTES = 1440;

    /** Numéros différents par compte et par 24 h avant suspension (bornes admin 2 à 20). */
    public static final int DEFAULT_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT = 3;
    public static final int MIN_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT = 2;
    public static final int MAX_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT = 20;

    /** Plafond global des SMS de code (toute l'app), sur 1 h puis sur 24 h. */
    public static final int DEFAULT_SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL = 30;
    public static final int MAX_SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL = 1000;
    public static final int DEFAULT_SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL = 150;
    public static final int MAX_SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL = 10000;

    public static final int DEFAULT_SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR = 5;
    public static final int MAX_SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR = 500;

    /**
     * Indicatifs africains de {@code yadony.sms.allowed-country-codes} : Maroc, Algérie, Tunisie,
     * Sénégal, Mauritanie, Mali, Guinée, Côte d'Ivoire, Burkina Faso, Niger, Togo, Bénin, Tchad,
     * Centrafrique, Cameroun, Gabon, Congo, RD Congo.
     */
    public static final String DEFAULT_SMS_BLOCKED_COUNTRY_CODES =
            "212,213,216,221,222,223,224,225,226,227,228,229,235,236,237,241,242,243";

    /** Plafond global des codes WhatsApp (toute l'app), sur 1 h puis sur 24 h. */
    public static final int DEFAULT_WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL = 100;
    public static final int MAX_WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL = 1000;
    public static final int DEFAULT_WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL = 250;
    public static final int MAX_WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL = 10000;

    /** Défauts des réglages photos : aucune property, le panel admin est le seul levier. */
    public static final int DEFAULT_PHOTO_RETENTION_DAYS = 7;
    public static final int DEFAULT_PHOTO_UPLOAD_DAILY_QUOTA = 60;
    /** Photos de suivi par bid sur 24 h glissantes (bornes admin 1 à 20). */
    public static final int DEFAULT_TRACKING_PHOTOS_MAX_PER_BID = 12;
    /**
     * Quotas de l'assistant IA, par utilisateur et par jour UTC : questions d'aide, et tours de
     * remplissage des formulaires trajet et demande d'envoi. Amorcés depuis ASSISTANT_DAILY_QUOTA et
     * ASSISTANT_FORM_DRAFT_DAILY_QUOTA, puis réglés depuis le panel admin (bornes 1 à 1000).
     */
    public static final int DEFAULT_ASSISTANT_DAILY_QUOTA = 20;
    public static final int DEFAULT_ASSISTANT_FORM_DRAFT_DAILY_QUOTA = 30;

    private final String key;
    private final PlatformSettingType type;

    PlatformSettingKey(String key, PlatformSettingType type) {
        this.key = key;
        this.type = type;
    }

    public String key() {
        return key;
    }

    public PlatformSettingType type() {
        return type;
    }

    /** Vrai si une valeur vide a un sens (liste d'indicatifs vide : aucun pays bloqué). */
    public boolean acceptsEmptyValue() {
        return type == PlatformSettingType.CALLING_CODES || type == PlatformSettingType.PHONE_E164;
    }

    public static PlatformSettingKey fromKey(String key) {
        return Arrays.stream(values())
                .filter(k -> k.key.equals(key))
                .findFirst()
                .orElseThrow(() -> new YadonyBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "platform-setting-unknown", "Unprocessable Entity",
                        "Parametre plateforme inconnu : " + key));
    }
}

package com.yadony.api.config;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Source unique des quatre parametres plateforme.
 *
 * <p>La table fait autorite ; les properties ne servent plus que de filet de securite
 * quand une ligne manque (fenetre entre la migration et l'amorcage, base restauree
 * partiellement). Sans ce filet, {@code /config/commission-rate} — appele par
 * l'application mobile deployee — repondrait 500 au lieu de sa valeur habituelle.
 */
@Service
public class PlatformSettingsService {

    /** 30 % : au-dela, la commission cesserait d'etre une commission. */
    private static final BigDecimal MAX_COMMISSION_RATE = new BigDecimal("0.30");
    /** 500 € : plafond de la valeur declaree d'un colis, deja applique cote metier. */
    private static final BigDecimal MAX_REIMBURSEMENT_CAP = new BigDecimal("500");
    private static final int MIN_URGENCY_DAYS = 1;
    private static final int MAX_URGENCY_DAYS = 30;
    private static final int MIN_RETENTION_DAYS = 1;
    private static final int MAX_RETENTION_DAYS = 365;
    private static final int MIN_DAILY_QUOTA = 5;
    private static final int MAX_DAILY_QUOTA = 1000;
    private static final int MIN_TRACKING_PHOTOS = 1;
    private static final int MAX_TRACKING_PHOTOS = 20;
    private static final int MIN_ASSISTANT_QUOTA = 1;
    private static final int MAX_ASSISTANT_QUOTA = 1000;

    private org.springframework.context.ApplicationEventPublisher eventPublisher;
    private final PlatformSettingRepository repository;
    private final PlatformSettingsCache cache;
    private final AuditService auditService;
    private final YadonyConfigProperties config;
    private final boolean smsEnabledProperty;
    private final boolean proEnabledProperty;
    private final boolean kycDiditEnabledProperty;
    private final boolean criticalSmsFallbackEnabledProperty;

    /**
     * Injection par setter : le constructeur est partagé par de nombreux tests, et l'absence de
     * publisher (tests unitaires) ne doit jamais empêcher l'enregistrement d'un réglage.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEventPublisher(org.springframework.context.ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    public PlatformSettingsService(PlatformSettingRepository repository,
                                   PlatformSettingsCache cache,
                                   AuditService auditService,
                                   YadonyConfigProperties config,
                                   @Value("${app.sms.enabled:false}") boolean smsEnabledProperty,
                                   @Value("${yadony.pro.enabled:false}") boolean proEnabledProperty,
                                   @Value("${yadony.kyc.didit.enabled:}") String kycDiditEnabledProperty,
                                   @Value("${app.sms.critical-fallback.enabled:false}")
                                   boolean criticalSmsFallbackEnabledProperty) {
        this.repository = repository;
        this.cache = cache;
        this.auditService = auditService;
        this.config = config;
        this.smsEnabledProperty = smsEnabledProperty;
        this.proEnabledProperty = proEnabledProperty;
        this.kycDiditEnabledProperty = parseBooleanOrFalse(kycDiditEnabledProperty);
        this.criticalSmsFallbackEnabledProperty = criticalSmsFallbackEnabledProperty;
    }

    /**
     * Lit un drapeau booleen sans jamais faire echouer le demarrage.
     *
     * <p>Une variable d'environnement <em>declaree mais vide</em> — ce que produit un
     * {@code VAR=${{ vars.VAR }}} de workflow quand la variable n'existe pas cote GitHub —
     * definit bel et bien la propriete. Le defaut {@code :false} ne s'applique donc pas, et
     * la conversion vers {@code boolean} echoue avec « Invalid boolean value [] », ce qui
     * fait tomber TOUT le contexte Spring au demarrage. Constate en staging le 2026-09-05.
     *
     * <p>Absente ou vide vaut donc {@code false} : un drapeau qu'on n'a pas su lire est un
     * drapeau eteint, jamais un backend mort.
     */
    private static boolean parseBooleanOrFalse(String valeur) {
        return valeur != null && !valeur.isBlank() && Boolean.parseBoolean(valeur.trim());
    }

    // ── Lecture ──────────────────────────────────────────────────────────────

    public BigDecimal commissionRate() {
        String raw = cache.all().get(PlatformSettingKey.COMMISSION_RATE.key());
        return raw == null ? config.commission().rate() : new BigDecimal(raw);
    }

    public int urgencyThresholdDays() {
        String raw = cache.all().get(PlatformSettingKey.URGENCY_THRESHOLD_DAYS.key());
        return raw == null ? config.urgency().thresholdDays() : Integer.parseInt(raw);
    }

    public BigDecimal reimbursementCapEur() {
        String raw = cache.all().get(PlatformSettingKey.REIMBURSEMENT_CAP_EUR.key());
        return raw == null ? config.reimbursement().maxAmountEur() : new BigDecimal(raw);
    }

    public boolean smsEnabled() {
        String raw = cache.all().get(PlatformSettingKey.SMS_ENABLED.key());
        return raw == null ? smsEnabledProperty : Boolean.parseBoolean(raw);
    }

    /**
     * Vrai : un code SMS de connexion ne part que vers un numéro déjà inscrit, ou vers celui
     * qu'un compte connecté ajoute à son profil. Ligne absente ou illisible : vrai, la position
     * sûre (chaque SMS est facturé). Voir {@link PlatformSettingKey#SMS_OTP_REGISTERED_NUMBERS_ONLY}.
     */
    public boolean smsOtpRegisteredNumbersOnly() {
        String raw = cache.all().get(PlatformSettingKey.SMS_OTP_REGISTERED_NUMBERS_ONLY.key());
        return raw == null || !"false".equalsIgnoreCase(raw.trim());
    }

    /**
     * Numéros différents qu'un compte connecté peut viser sur 24 h avant d'être suspendu. Ligne
     * absente, illisible ou hors bornes : le défaut (3). Voir
     * {@link PlatformSettingKey#SMS_OTP_MAX_NUMBERS_PER_ACCOUNT}.
     */
    public int smsOtpMaxNumbersPerAccount() {
        int value = intOr(PlatformSettingKey.SMS_OTP_MAX_NUMBERS_PER_ACCOUNT,
                PlatformSettingKey.DEFAULT_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT);
        return value < PlatformSettingKey.MIN_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT
                || value > PlatformSettingKey.MAX_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT
                ? PlatformSettingKey.DEFAULT_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT
                : value;
    }

    /**
     * SMS de code envoyés par toute l'app sur 1 h glissante avant blocage. Ligne absente, illisible
     * ou hors bornes : le défaut (30). Voir {@link PlatformSettingKey#SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL}.
     */
    public int smsOtpMaxSendsPerHourGlobal() {
        return boundedOrDefault(PlatformSettingKey.SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL,
                PlatformSettingKey.MAX_SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL,
                PlatformSettingKey.DEFAULT_SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL);
    }

    /** Même plafond sur 24 h glissantes (défaut 150). Voir {@link PlatformSettingKey#SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL}. */
    public int smsOtpMaxSendsPerDayGlobal() {
        return boundedOrDefault(PlatformSettingKey.SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL,
                PlatformSettingKey.MAX_SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL,
                PlatformSettingKey.DEFAULT_SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL);
    }

    /**
     * Nouveaux numéros d'un même pays servis en codes SMS par heure (défaut 5). Voir
     * {@link PlatformSettingKey#SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR}.
     */
    public int smsOtpMaxNewNumbersPerCountryPerHour() {
        return boundedOrDefault(PlatformSettingKey.SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR,
                PlatformSettingKey.MAX_SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR,
                PlatformSettingKey.DEFAULT_SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR);
    }

    /**
     * Numéro WhatsApp de l'équipe, vide si aucun n'est réglé (l'application masque alors la carte). Lu à chaque
     * appel : une modification dans le back-office s'applique sans redémarrage. Voir
     * {@link PlatformSettingKey#SUPPORT_WHATSAPP_NUMBER}.
     */
    public Optional<String> supportWhatsappNumber() {
        String raw = cache.all().get(PlatformSettingKey.SUPPORT_WHATSAPP_NUMBER.key());
        return raw == null || raw.isBlank() ? Optional.empty() : Optional.of(raw.trim());
    }

    /**
     * Indicatifs vers lesquels aucun SMS ne part (codes de connexion comme notifications). Lu à
     * chaque envoi : une modification dans le back-office s'applique sans redémarrage. Ligne
     * absente : la liste par défaut (les indicatifs africains), la position sûre ; ligne vide :
     * aucun pays bloqué. Voir {@link PlatformSettingKey#SMS_BLOCKED_COUNTRY_CODES}.
     */
    public List<String> smsBlockedCountryCodes() {
        String raw = cache.all().get(PlatformSettingKey.SMS_BLOCKED_COUNTRY_CODES.key());
        return CallingCodeList.parseLenient(
                raw == null ? PlatformSettingKey.DEFAULT_SMS_BLOCKED_COUNTRY_CODES : raw);
    }

    /**
     * Indicatif bloqué par lequel commence ce numéro E.164 (« 225 » pour +2250701020304), vide
     * si le numéro peut recevoir des SMS. Voir {@link #smsBlockedCountryCodes()}.
     */
    public Optional<String> smsBlockedCallingCode(String phoneNumber) {
        return CallingCodeList.match(smsBlockedCountryCodes(), phoneNumber);
    }

    /**
     * Indicatifs dont le code de connexion part par WhatsApp. Lu à chaque envoi ; ligne absente ou
     * vide : aucun. Voir {@link PlatformSettingKey#WHATSAPP_OTP_COUNTRY_CODES}.
     */
    public List<String> whatsappOtpCountryCodes() {
        return CallingCodeList.parseLenient(cache.all().get(PlatformSettingKey.WHATSAPP_OTP_COUNTRY_CODES.key()));
    }

    /** Indicatif servi par WhatsApp par lequel commence ce numéro E.164, vide sinon. */
    public Optional<String> whatsappOtpCallingCode(String phoneNumber) {
        return CallingCodeList.match(whatsappOtpCountryCodes(), phoneNumber);
    }

    /** Codes WhatsApp envoyés par toute l'app sur 1 h glissante avant blocage (défaut 100). */
    public int whatsappOtpMaxSendsPerHourGlobal() {
        return boundedOrDefault(PlatformSettingKey.WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL,
                PlatformSettingKey.MAX_WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL,
                PlatformSettingKey.DEFAULT_WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL);
    }

    /** Même plafond sur 24 h glissantes (défaut 250). */
    public int whatsappOtpMaxSendsPerDayGlobal() {
        return boundedOrDefault(PlatformSettingKey.WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL,
                PlatformSettingKey.MAX_WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL,
                PlatformSettingKey.DEFAULT_WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL);
    }

    /** Valeur entière de la ligne entre 1 et {@code max}, sinon {@code fallback}. */
    private int boundedOrDefault(PlatformSettingKey key, int max, int fallback) {
        int value = intOr(key, fallback);
        return value < 1 || value > max ? fallback : value;
    }

    /** Feature flag des billets d'avion — voir {@link PlatformSettingKey#FLIGHTS_ENABLED}. */
    public boolean flightsEnabled() {
        return Boolean.parseBoolean(cache.all().get(PlatformSettingKey.FLIGHTS_ENABLED.key()));
    }

    /** Partage de numéro dans le chat — voir {@link PlatformSettingKey#CHAT_PHONE_SHARING_ENABLED}. */
    public boolean chatPhoneSharingEnabled() {
        return Boolean.parseBoolean(cache.all().get(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED.key()));
    }

    /** Interrupteur du mode route — voir {@link PlatformSettingKey#TRANSPORT_ROAD_ENABLED}. */
    public boolean transportRoadEnabled() {
        return Boolean.parseBoolean(cache.all().get(PlatformSettingKey.TRANSPORT_ROAD_ENABLED.key()));
    }

    /** Interrupteur du mode bateau — voir {@link PlatformSettingKey#TRANSPORT_BOAT_ENABLED}. */
    public boolean transportBoatEnabled() {
        return Boolean.parseBoolean(cache.all().get(PlatformSettingKey.TRANSPORT_BOAT_ENABLED.key()));
    }

    /** Collecte DAC7 ouverte — voir {@link PlatformSettingKey#DAC7_ENABLED}. Ligne absente : éteinte. */
    public boolean dac7Enabled() {
        return Boolean.parseBoolean(cache.all().get(PlatformSettingKey.DAC7_ENABLED.key()));
    }

    /** Messages DAC7 (invite, rappels) — voir {@link PlatformSettingKey#DAC7_REMINDERS_ENABLED}. Absente : éteints. */
    public boolean dac7RemindersEnabled() {
        return Boolean.parseBoolean(cache.all().get(PlatformSettingKey.DAC7_REMINDERS_ENABLED.key()));
    }

    /** Feature flag de l'offre PRO — voir {@link PlatformSettingKey#PRO_ENABLED}. */
    public boolean proEnabled() {
        String raw = cache.all().get(PlatformSettingKey.PRO_ENABLED.key());
        return raw == null ? proEnabledProperty : Boolean.parseBoolean(raw);
    }

    /**
     * Vrai : les nouvelles verifications d'identite passent par Didit plutot que par Stripe
     * Identity. Voir {@link PlatformSettingKey#KYC_DIDIT_ENABLED}.
     */
    public boolean kycDiditEnabled() {
        String raw = cache.all().get(PlatformSettingKey.KYC_DIDIT_ENABLED.key());
        return raw == null ? kycDiditEnabledProperty : Boolean.parseBoolean(raw);
    }

    /**
     * Vrai : {@code SmsFallbackScheduler} peut envoyer un SMS de repli pour une
     * notification critique sans accuse de reception. Faux : le repli est purement
     * saute (les pushs critiques partent toujours), aucun SMS n'est facture pour ce motif.
     * N'affecte PAS les codes OTP de connexion, geres par {@link #smsEnabled()}. Voir
     * {@link PlatformSettingKey#CRITICAL_SMS_FALLBACK_ENABLED}.
     */
    public boolean criticalSmsFallbackEnabled() {
        String raw = cache.all().get(PlatformSettingKey.CRITICAL_SMS_FALLBACK_ENABLED.key());
        return raw == null ? criticalSmsFallbackEnabledProperty : Boolean.parseBoolean(raw);
    }

    /** Jours entre la livraison (ou la fin) d'un colis et la suppression de ses photos. */
    public int photoRetentionDays() {
        return intOr(PlatformSettingKey.PHOTO_RETENTION_DAYS_AFTER_DELIVERY,
                PlatformSettingKey.DEFAULT_PHOTO_RETENTION_DAYS);
    }

    /** Envois de photos autorisés par utilisateur sur 24 h glissantes, tous endpoints sauf le tracking. */
    public int photoUploadDailyQuota() {
        return intOr(PlatformSettingKey.PHOTO_UPLOAD_DAILY_QUOTA,
                PlatformSettingKey.DEFAULT_PHOTO_UPLOAD_DAILY_QUOTA);
    }

    /** Photos de suivi (départ, transit, livraison) acceptées par bid sur 24 h glissantes. */
    public int trackingPhotosMaxPerBid() {
        return intOr(PlatformSettingKey.TRACKING_PHOTOS_MAX_PER_BID,
                PlatformSettingKey.DEFAULT_TRACKING_PHOTOS_MAX_PER_BID);
    }

    /** Faux : purge et rapprochement tournent à blanc. Voir {@link PlatformSettingKey#PHOTO_PURGE_ENABLED}. */
    public boolean photoPurgeEnabled() {
        String raw = cache.all().get(PlatformSettingKey.PHOTO_PURGE_ENABLED.key());
        return raw != null && Boolean.parseBoolean(raw);
    }

    /**
     * PayPal dans la feuille de paiement : vrai, « paypal » est ajouté aux PaymentIntent
     * (séquestre, négociation, supplément). Ligne absente : faux. Voir
     * {@link PlatformSettingKey#PAYMENTS_PAYPAL_ENABLED}.
     */
    public boolean paypalEnabled() {
        return Boolean.parseBoolean(cache.all().get(PlatformSettingKey.PAYMENTS_PAYPAL_ENABLED.key()));
    }

    /** Bouton Apple Pay dans la feuille de paiement de l'application. Ligne absente : faux. */
    public boolean applePayEnabled() {
        return Boolean.parseBoolean(cache.all().get(PlatformSettingKey.PAYMENTS_APPLE_PAY_ENABLED.key()));
    }

    /** Bouton Google Pay dans la feuille de paiement de l'application. Ligne absente : faux. */
    public boolean googlePayEnabled() {
        return Boolean.parseBoolean(cache.all().get(PlatformSettingKey.PAYMENTS_GOOGLE_PAY_ENABLED.key()));
    }

    /**
     * Minutes entre deux relectures de Remote Config par l'application. Ligne absente, illisible ou
     * hors bornes : le défaut (60). Relue à chaque appel, sans cache propre.
     */
    public int remoteConfigFetchMinutes() {
        int value = intOr(PlatformSettingKey.REMOTE_CONFIG_FETCH_MINUTES,
                PlatformSettingKey.DEFAULT_REMOTE_CONFIG_FETCH_MINUTES);
        return value < PlatformSettingKey.MIN_REMOTE_CONFIG_FETCH_MINUTES
                || value > PlatformSettingKey.MAX_REMOTE_CONFIG_FETCH_MINUTES
                ? PlatformSettingKey.DEFAULT_REMOTE_CONFIG_FETCH_MINUTES
                : value;
    }

    /**
     * Seuil d'alerte des particuliers fréquents (lot 4) : signalé au-delà de ce nombre de trajets sur 30 jours.
     * Ligne absente, vide, illisible ou hors bornes : le défaut (4), jamais 0. Voir
     * {@link PlatformSettingKey#INDIVIDUAL_TRIPS_ALERT_THRESHOLD}.
     */
    public int individualTripsAlertThreshold() {
        int value = intOr(PlatformSettingKey.INDIVIDUAL_TRIPS_ALERT_THRESHOLD,
                PlatformSettingKey.DEFAULT_INDIVIDUAL_TRIPS_ALERT_THRESHOLD);
        return value < PlatformSettingKey.MIN_INDIVIDUAL_TRIPS_ALERT_THRESHOLD
                || value > PlatformSettingKey.MAX_INDIVIDUAL_TRIPS_ALERT_THRESHOLD
                ? PlatformSettingKey.DEFAULT_INDIVIDUAL_TRIPS_ALERT_THRESHOLD
                : value;
    }

    /** Questions à l'assistant d'aide par utilisateur et par jour UTC. */
    public int assistantDailyQuota() {
        return intOr(PlatformSettingKey.ASSISTANT_DAILY_QUOTA, PlatformSettingKey.DEFAULT_ASSISTANT_DAILY_QUOTA);
    }

    /** Tours de remplissage IA (trajet et demande d'envoi confondus) par utilisateur et par jour UTC. */
    public int assistantFormDraftDailyQuota() {
        return intOr(PlatformSettingKey.ASSISTANT_FORM_DRAFT_DAILY_QUOTA,
                PlatformSettingKey.DEFAULT_ASSISTANT_FORM_DRAFT_DAILY_QUOTA);
    }

    /** Assistant du centre d'aide de la console. Ligne absente : allumé. */
    public boolean adminHelpAssistantEnabled() {
        String raw = cache.all().get(PlatformSettingKey.ADMIN_HELP_ASSISTANT_ENABLED.key());
        return raw == null || Boolean.parseBoolean(raw);
    }

    /** Questions à l'assistant de la console par administrateur et par jour UTC. */
    public int adminHelpDailyQuota() {
        return intOr(PlatformSettingKey.ADMIN_HELP_DAILY_QUOTA, PlatformSettingKey.DEFAULT_ADMIN_HELP_DAILY_QUOTA);
    }

    private int intOr(PlatformSettingKey key, int fallback) {
        String raw = cache.all().get(key.key());
        if (raw == null) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * Regle unique des quotas reserves aux comptes standard (annonces mensuelles,
     * brouillons) : un compte beneficie des plafonds PRO s'il EST PRO, ou si l'offre PRO
     * est fermee — un quota dont le depassement ne peut s'acheter n'est qu'un mur.
     *
     * <p>Centralisee ici plutot que repetee sur chaque site : les quatre controles de
     * quota doivent lever au meme instant, jamais l'un sans les autres.
     */
    public boolean hasProQuotas(boolean isProAccount) {
        return isProAccount || !proEnabled();
    }

    @Transactional(readOnly = true)
    public PlatformSettingsSnapshot snapshot() {
        List<PlatformSettingEntity> rows = repository.findAll();
        PlatformSettingEntity mostRecent = rows.stream()
                .filter(row -> row.getUpdatedBy() != null)
                .max((a, b) -> a.getUpdatedAt().compareTo(b.getUpdatedAt()))
                .orElse(null);
        return new PlatformSettingsSnapshot(
                commissionRate(), urgencyThresholdDays(), reimbursementCapEur(), smsEnabled(),
                proEnabled(),
                mostRecent == null ? null : mostRecent.getUpdatedAt(),
                mostRecent == null ? null : mostRecent.getUpdatedBy());
    }

    /**
     * Vue cle par cle pour le back-office, dans l'ordre de declaration de l'enum — ordre
     * d'affichage stable, la liste n'etant triee nulle part cote interface.
     *
     * <p>La liste est pilotee par l'enum, pas par la table : une cle dont la ligne manque
     * (base restauree d'avant la migration, amorcage non encore joue) est servie avec sa
     * valeur effective plutot qu'omise — l'ecran resterait sinon silencieusement incomplet.
     */
    @Transactional(readOnly = true)
    public List<PlatformSettingView> listByKey() {
        Map<String, PlatformSettingEntity> rows = repository.findAll().stream()
                .collect(Collectors.toMap(PlatformSettingEntity::getSettingKey, Function.identity()));
        return Arrays.stream(PlatformSettingKey.values())
                .map(key -> {
                    PlatformSettingEntity row = rows.get(key.key());
                    if (row == null) {
                        return new PlatformSettingView(key, effectiveValue(key), null, null);
                    }
                    // La date n'est exposee QUE s'il y a un auteur : BaseEntity horodate des
                    // l'amorcage, l'afficher seule ferait passer le seed pour une modification.
                    boolean edited = row.getUpdatedBy() != null;
                    return new PlatformSettingView(key, row.getSettingValue(),
                            edited ? row.getUpdatedAt() : null, row.getUpdatedBy());
                })
                .toList();
    }

    /**
     * Les messages DAC7 n'ont de sens que si la collecte est ouverte (l'écran de saisie n'existe pas sinon) : les allumer
     * alors que la collecte est éteinte, et qu'elle ne s'allume pas dans la même demande, est refusé.
     */
    private void requireCollectionForReminders(Map<PlatformSettingKey, String> changes) {
        String reminders = changes.get(PlatformSettingKey.DAC7_REMINDERS_ENABLED);
        if (reminders == null || !Boolean.parseBoolean(normalize(PlatformSettingKey.DAC7_REMINDERS_ENABLED, reminders))) {
            return;
        }
        String collection = changes.get(PlatformSettingKey.DAC7_ENABLED);
        boolean collectionAfter = collection == null ? dac7Enabled()
                : Boolean.parseBoolean(normalize(PlatformSettingKey.DAC7_ENABLED, collection));
        if (!collectionAfter) {
            throw invalid("Les messages DAC7 exigent la collecte DAC7 : allumez d'abord la collecte");
        }
    }

    /** Valeur servie quand la ligne manque : la meme que celle lue par le contrat public. */
    private String effectiveValue(PlatformSettingKey key) {
        return switch (key) {
            case COMMISSION_RATE -> commissionRate().toPlainString();
            case URGENCY_THRESHOLD_DAYS -> String.valueOf(urgencyThresholdDays());
            case REIMBURSEMENT_CAP_EUR -> reimbursementCapEur().toPlainString();
            case SMS_ENABLED -> String.valueOf(smsEnabled());
            case SMS_OTP_REGISTERED_NUMBERS_ONLY -> String.valueOf(smsOtpRegisteredNumbersOnly());
            case SMS_OTP_MAX_NUMBERS_PER_ACCOUNT -> String.valueOf(smsOtpMaxNumbersPerAccount());
            case SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL -> String.valueOf(smsOtpMaxSendsPerHourGlobal());
            case SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL -> String.valueOf(smsOtpMaxSendsPerDayGlobal());
            case SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR ->
                    String.valueOf(smsOtpMaxNewNumbersPerCountryPerHour());
            case SMS_BLOCKED_COUNTRY_CODES -> String.join(",", smsBlockedCountryCodes());
            case WHATSAPP_OTP_COUNTRY_CODES -> String.join(",", whatsappOtpCountryCodes());
            case WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL -> String.valueOf(whatsappOtpMaxSendsPerHourGlobal());
            case WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL -> String.valueOf(whatsappOtpMaxSendsPerDayGlobal());
            case PRO_ENABLED -> String.valueOf(proEnabled());
            case KYC_DIDIT_ENABLED -> String.valueOf(kycDiditEnabled());
            case CRITICAL_SMS_FALLBACK_ENABLED -> String.valueOf(criticalSmsFallbackEnabled());
            case PHOTO_RETENTION_DAYS_AFTER_DELIVERY -> String.valueOf(photoRetentionDays());
            case PHOTO_UPLOAD_DAILY_QUOTA -> String.valueOf(photoUploadDailyQuota());
            case TRACKING_PHOTOS_MAX_PER_BID -> String.valueOf(trackingPhotosMaxPerBid());
            case PHOTO_PURGE_ENABLED -> String.valueOf(photoPurgeEnabled());
            case FLIGHTS_ENABLED -> String.valueOf(flightsEnabled());
            case CHAT_PHONE_SHARING_ENABLED -> String.valueOf(chatPhoneSharingEnabled());
            case TRANSPORT_ROAD_ENABLED -> String.valueOf(transportRoadEnabled());
            case TRANSPORT_BOAT_ENABLED -> String.valueOf(transportBoatEnabled());
            case ASSISTANT_DAILY_QUOTA -> String.valueOf(assistantDailyQuota());
            case ASSISTANT_FORM_DRAFT_DAILY_QUOTA -> String.valueOf(assistantFormDraftDailyQuota());
            case PAYMENTS_PAYPAL_ENABLED -> String.valueOf(paypalEnabled());
            case PAYMENTS_APPLE_PAY_ENABLED -> String.valueOf(applePayEnabled());
            case PAYMENTS_GOOGLE_PAY_ENABLED -> String.valueOf(googlePayEnabled());
            case REMOTE_CONFIG_FETCH_MINUTES -> String.valueOf(remoteConfigFetchMinutes());
            case INDIVIDUAL_TRIPS_ALERT_THRESHOLD -> String.valueOf(individualTripsAlertThreshold());
            case DAC7_ENABLED -> String.valueOf(dac7Enabled());
            case DAC7_REMINDERS_ENABLED -> String.valueOf(dac7RemindersEnabled());
            case SUPPORT_WHATSAPP_NUMBER -> supportWhatsappNumber().orElse("");
            case ADMIN_HELP_ASSISTANT_ENABLED -> String.valueOf(adminHelpAssistantEnabled());
            case ADMIN_HELP_DAILY_QUOTA -> String.valueOf(adminHelpDailyQuota());
        };
    }

    // ── Ecriture ─────────────────────────────────────────────────────────────

    /**
     * Applique les seules cles presentes dans {@code changes}. Une valeur identique a
     * l'existante n'ecrit rien et n'audite rien : audit_log est immuable, le polluer de
     * non-changements le rendrait illisible.
     */
    @Transactional
    public PlatformSettingsSnapshot update(Map<PlatformSettingKey, String> changes, UUID adminId) {
        requireCollectionForReminders(changes);
        boolean touched = false;
        Boolean chatPhoneSharingChange = null;
        for (Map.Entry<PlatformSettingKey, String> entry : changes.entrySet()) {
            PlatformSettingKey key = entry.getKey();
            String newValue = normalize(key, entry.getValue());

            // La ligne manquante est creee avec la valeur EFFECTIVE COURANTE, jamais avec la
            // valeur neuve : sinon oldValue.equals(newValue) serait vrai, le continue plus bas
            // sauterait l'attribution, l'audit ET l'eviction de cache. Le reglage changerait
            // alors sans laisser la moindre trace — et audit_log etant immuable, elle ne
            // pourrait jamais etre ajoutee apres coup.
            PlatformSettingEntity row = repository.findBySettingKey(key.key())
                    .orElseGet(() -> repository.save(
                            new PlatformSettingEntity(key.key(), effectiveValue(key), key.type())));
            String oldValue = row.getSettingValue();
            if (key == PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED) {
                // Publié même sans changement : réenregistrer la valeur relance la recopie
                // Firestore quand une écriture précédente a échoué (sans cela, il faudrait
                // redémarrer le back pour resynchroniser).
                chatPhoneSharingChange = Boolean.parseBoolean(newValue);
            }
            if (oldValue.equals(newValue)) {
                continue;
            }

            row.setSettingValue(newValue);
            row.setUpdatedBy(adminId);
            repository.save(row);
            touched = true;

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("key", key.key());
            payload.put("oldValue", oldValue);
            payload.put("newValue", newValue);
            auditService.log("platform_setting", row.getId(),
                    "PLATFORM_SETTING_CHANGED", adminId, payload);
        }
        if (touched) {
            cache.evict();
        }
        if (chatPhoneSharingChange != null && eventPublisher != null) {
            eventPublisher.publishEvent(
                    new com.yadony.api.config.events.ChatPhoneSharingChangedEvent(chatPhoneSharingChange));
        }
        return snapshot();
    }

    /**
     * Ecrit UNE cle et renvoie la ligne resultante — la forme attendue par le back-office,
     * qui enregistre reglage par reglage.
     *
     * <p>Delegue a {@link #update(Map, UUID)} plutot que de reimplementer l'ecriture : bornes,
     * audit et invalidation de cache restent en un seul endroit.
     */
    @Transactional
    public PlatformSettingView updateOne(PlatformSettingKey key, String value, UUID adminId) {
        update(Map.of(key, value), adminId);
        return listByKey().stream()
                .filter(view -> view.key() == key)
                .findFirst()
                // Inatteignable : listByKey parcourt toutes les valeurs de l'enum.
                .orElseThrow(() -> new IllegalStateException("Reglage absent de la vue : " + key));
    }

    /** Valide les bornes ET normalise la forme, pour que « 0.10 » et « 0.1 » ne divergent pas. */
    private String normalize(PlatformSettingKey key, String rawValue) {
        // Vide permis pour une liste d'indicatifs seulement : elle veut alors dire « aucun pays ».
        if (rawValue == null || (rawValue.isBlank() && !key.acceptsEmptyValue())) {
            throw invalid("La valeur de " + key.key() + " est obligatoire");
        }
        String value = rawValue.trim();
        return switch (key) {
            case COMMISSION_RATE -> {
                BigDecimal rate = parseDecimal(key, value);
                if (rate.signum() < 0 || rate.compareTo(MAX_COMMISSION_RATE) > 0) {
                    throw invalid("Le taux de commission doit etre compris entre 0 et 30 %");
                }
                yield rate.toPlainString();
            }
            case REIMBURSEMENT_CAP_EUR -> {
                BigDecimal cap = parseDecimal(key, value);
                if (cap.signum() <= 0 || cap.compareTo(MAX_REIMBURSEMENT_CAP) > 0) {
                    throw invalid("Le plafond de remboursement doit etre compris entre 0 et 500 euros");
                }
                yield cap.toPlainString();
            }
            case URGENCY_THRESHOLD_DAYS -> {
                int days;
                try {
                    days = Integer.parseInt(value);
                } catch (NumberFormatException e) {
                    throw invalid("Le seuil d'urgence doit etre un nombre entier de jours");
                }
                if (days < MIN_URGENCY_DAYS || days > MAX_URGENCY_DAYS) {
                    throw invalid("Le seuil d'urgence doit etre compris entre 1 et 30 jours");
                }
                yield String.valueOf(days);
            }
            case SMS_ENABLED -> {
                if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                    throw invalid("L'activation des SMS attend true ou false");
                }
                yield String.valueOf(Boolean.parseBoolean(value));
            }
            case SMS_OTP_REGISTERED_NUMBERS_ONLY -> strictBoolean(value,
                    "Le code SMS réservé aux numéros inscrits attend true ou false");
            case SMS_OTP_MAX_NUMBERS_PER_ACCOUNT -> boundedInt(value,
                    PlatformSettingKey.MIN_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT,
                    PlatformSettingKey.MAX_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT,
                    "Le nombre de numéros par compte avant suspension doit être un entier entre 2 et 20");
            case SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL -> boundedInt(value, 1,
                    PlatformSettingKey.MAX_SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL,
                    "Le plafond de SMS de code par heure doit être un entier entre 1 et 1000");
            case SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL -> boundedInt(value, 1,
                    PlatformSettingKey.MAX_SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL,
                    "Le plafond de SMS de code par 24 h doit être un entier entre 1 et 10000");
            case SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR -> boundedInt(value, 1,
                    PlatformSettingKey.MAX_SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR,
                    "Le nombre de nouveaux numéros par pays et par heure doit être un entier entre 1 et 500");
            case SMS_BLOCKED_COUNTRY_CODES, WHATSAPP_OTP_COUNTRY_CODES -> callingCodes(value);
            case WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL -> boundedInt(value, 1,
                    PlatformSettingKey.MAX_WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL,
                    "Le plafond de codes WhatsApp par heure doit être un entier entre 1 et 1000");
            case WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL -> boundedInt(value, 1,
                    PlatformSettingKey.MAX_WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL,
                    "Le plafond de codes WhatsApp par 24 h doit être un entier entre 1 et 10000");
            case PRO_ENABLED -> {
                if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                    throw invalid("L'activation de l'offre PRO attend true ou false");
                }
                yield String.valueOf(Boolean.parseBoolean(value));
            }
            case FLIGHTS_ENABLED -> {
                if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                    throw invalid("L'activation des billets d'avion attend true ou false");
                }
                yield String.valueOf(Boolean.parseBoolean(value));
            }
            case CHAT_PHONE_SHARING_ENABLED -> {
                if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                    throw invalid("Le partage de numéro dans le chat attend true ou false");
                }
                yield String.valueOf(Boolean.parseBoolean(value));
            }
            case TRANSPORT_ROAD_ENABLED -> {
                if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                    throw invalid("L'activation du mode route attend true ou false");
                }
                yield String.valueOf(Boolean.parseBoolean(value));
            }
            case TRANSPORT_BOAT_ENABLED -> {
                if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                    throw invalid("L'activation du mode bateau attend true ou false");
                }
                yield String.valueOf(Boolean.parseBoolean(value));
            }
            case KYC_DIDIT_ENABLED -> {
                if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                    throw invalid("L'activation de Didit attend true ou false");
                }
                yield String.valueOf(Boolean.parseBoolean(value));
            }
            case CRITICAL_SMS_FALLBACK_ENABLED -> {
                if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                    throw invalid("L'activation du SMS de repli attend true ou false");
                }
                yield String.valueOf(Boolean.parseBoolean(value));
            }
            case PHOTO_RETENTION_DAYS_AFTER_DELIVERY -> boundedInt(value, MIN_RETENTION_DAYS, MAX_RETENTION_DAYS,
                    "Le délai de suppression des photos doit être un nombre entier de jours entre 1 et 365");
            case PHOTO_UPLOAD_DAILY_QUOTA -> boundedInt(value, MIN_DAILY_QUOTA, MAX_DAILY_QUOTA,
                    "Le quota journalier de photos doit être un entier entre 5 et 1000");
            case TRACKING_PHOTOS_MAX_PER_BID -> boundedInt(value, MIN_TRACKING_PHOTOS, MAX_TRACKING_PHOTOS,
                    "Le nombre de photos de suivi par colis doit être un entier entre 1 et 20");
            case PHOTO_PURGE_ENABLED -> {
                if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                    throw invalid("L'activation de la purge des photos attend true ou false");
                }
                yield String.valueOf(Boolean.parseBoolean(value));
            }
            case ASSISTANT_DAILY_QUOTA -> boundedInt(value, MIN_ASSISTANT_QUOTA, MAX_ASSISTANT_QUOTA,
                    "Le quota de questions à l'assistant doit être un entier entre 1 et 1000");
            case ASSISTANT_FORM_DRAFT_DAILY_QUOTA -> boundedInt(value, MIN_ASSISTANT_QUOTA, MAX_ASSISTANT_QUOTA,
                    "Le quota de remplissage par l'IA doit être un entier entre 1 et 1000");
            case DAC7_ENABLED -> strictBoolean(value, "L'activation de la collecte DAC7 attend true ou false");
            case DAC7_REMINDERS_ENABLED -> strictBoolean(value,
                    "L'activation des messages DAC7 attend true ou false");
            case PAYMENTS_PAYPAL_ENABLED -> strictBoolean(value, "L'activation de PayPal attend true ou false");
            case PAYMENTS_APPLE_PAY_ENABLED -> strictBoolean(value, "L'activation d'Apple Pay attend true ou false");
            case PAYMENTS_GOOGLE_PAY_ENABLED -> strictBoolean(value,
                    "L'activation de Google Pay attend true ou false");
            case REMOTE_CONFIG_FETCH_MINUTES -> boundedInt(value,
                    PlatformSettingKey.MIN_REMOTE_CONFIG_FETCH_MINUTES,
                    PlatformSettingKey.MAX_REMOTE_CONFIG_FETCH_MINUTES,
                    "L'intervalle de relecture de Remote Config doit être un entier de minutes entre 5 et 1440");
            case INDIVIDUAL_TRIPS_ALERT_THRESHOLD -> boundedInt(value,
                    PlatformSettingKey.MIN_INDIVIDUAL_TRIPS_ALERT_THRESHOLD,
                    PlatformSettingKey.MAX_INDIVIDUAL_TRIPS_ALERT_THRESHOLD,
                    "Le seuil d'alerte des particuliers doit être un nombre entier de trajets entre 1 et 100");
            case SUPPORT_WHATSAPP_NUMBER -> internationalPhone(value);
            case ADMIN_HELP_ASSISTANT_ENABLED -> strictBoolean(value,
                    "L'activation de l'assistant de la console attend true ou false");
            case ADMIN_HELP_DAILY_QUOTA -> boundedInt(value, MIN_ASSISTANT_QUOTA, MAX_ASSISTANT_QUOTA,
                    "Le quota de questions à l'assistant de la console doit être un entier entre 1 et 1000");
        };
    }

    /** Numéro international sans séparateurs (« +33612345678 ») ; vide permis, il masque la carte de l'app. */
    private String internationalPhone(String value) {
        if (value.isEmpty()) {
            return "";
        }
        String compact = value.replaceAll("[\\s.\\-()]", "");
        if (compact.startsWith("00")) {
            compact = "+" + compact.substring(2);
        }
        if (!compact.matches("\\+[1-9]\\d{7,14}")) {
            throw invalid("Le numéro du support doit être au format international, par exemple +33612345678");
        }
        return compact;
    }

    private String callingCodes(String value) {
        try {
            return CallingCodeList.normalize(value);
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        }
    }

    private String strictBoolean(String value, String message) {
        if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
            throw invalid(message);
        }
        return String.valueOf(Boolean.parseBoolean(value));
    }

    private String boundedInt(String value, int min, int max, String message) {
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw invalid(message);
        }
        if (parsed < min || parsed > max) {
            throw invalid(message);
        }
        return String.valueOf(parsed);
    }

    private BigDecimal parseDecimal(PlatformSettingKey key, String value) {
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            throw invalid("La valeur de " + key.key() + " doit etre un nombre");
        }
    }

    private YadonyBusinessException invalid(String detail) {
        return new YadonyBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                "platform-setting-invalid", "Unprocessable Entity", detail);
    }
}

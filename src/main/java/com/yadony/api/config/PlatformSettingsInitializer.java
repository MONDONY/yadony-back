package com.yadony.api.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.EnumMap;
import java.util.Map;

/**
 * Garnit platform_settings a partir des properties deja resolues, une seule fois, sans
 * jamais ecraser une valeur existante.
 *
 * <p>Le seed vit ici et non dans la migration parce que les valeurs viennent de
 * sources heterogenes : trois sous {@code yadony.*} via {@link YadonyConfigProperties},
 * {@code app.sms.enabled} et {@code yadony.pro.enabled} lues en {@code @Value} — et toutes
 * surchargeables par variable d'environnement, invisible depuis du SQL.
 */
@Component
public class PlatformSettingsInitializer {

    private static final Logger log = LoggerFactory.getLogger(PlatformSettingsInitializer.class);

    private final PlatformSettingRepository repository;
    private final YadonyConfigProperties config;
    private final boolean smsEnabledProperty;
    private final boolean proEnabledProperty;
    private final boolean transportRoadEnabledProperty;
    private final boolean transportBoatEnabledProperty;
    private final boolean kycDiditEnabledProperty;
    private final boolean criticalSmsFallbackEnabledProperty;
    private final int assistantDailyQuotaProperty;
    private final int assistantFormDraftDailyQuotaProperty;
    private final boolean paypalEnabledProperty;
    private final boolean applePayEnabledProperty;
    private final boolean googlePayEnabledProperty;
    private final boolean smsOtpRegisteredNumbersOnlyProperty;
    private final int smsOtpMaxNumbersPerAccountProperty;
    private final int smsOtpMaxSendsPerHourGlobalProperty;
    private final int smsOtpMaxSendsPerDayGlobalProperty;
    private final String smsBlockedCountryCodesProperty;
    private final boolean dac7EnabledProperty;
    private final boolean dac7RemindersEnabledProperty;

    public PlatformSettingsInitializer(PlatformSettingRepository repository,
                                       YadonyConfigProperties config,
                                       @Value("${app.sms.enabled:false}") boolean smsEnabledProperty,
                                       @Value("${yadony.pro.enabled:false}") boolean proEnabledProperty,
                                       @Value("${yadony.transport.road-enabled:false}")
                                       boolean transportRoadEnabledProperty,
                                       @Value("${yadony.transport.boat-enabled:false}")
                                       boolean transportBoatEnabledProperty,
                                       @Value("${yadony.kyc.didit.enabled:}") String kycDiditEnabledProperty,
                                       @Value("${app.sms.critical-fallback.enabled:false}")
                                       boolean criticalSmsFallbackEnabledProperty,
                                       @Value("${yadony.assistant.daily-quota:20}") String assistantDailyQuotaProperty,
                                       @Value("${yadony.assistant.form-draft.daily-quota:30}")
                                       String assistantFormDraftDailyQuotaProperty,
                                       @Value("${yadony.payments.paypal-enabled:}") String paypalEnabledProperty,
                                       @Value("${yadony.payments.apple-pay-enabled:}") String applePayEnabledProperty,
                                       @Value("${yadony.payments.google-pay-enabled:}")
                                       String googlePayEnabledProperty,
                                       @Value("${yadony.sms.registered-numbers-only:true}")
                                       String smsOtpRegisteredNumbersOnlyProperty,
                                       @Value("${yadony.sms.max-numbers-per-account:3}")
                                       String smsOtpMaxNumbersPerAccountProperty,
                                       @Value("${yadony.sms.max-sends-per-hour-global:30}")
                                       String smsOtpMaxSendsPerHourGlobalProperty,
                                       @Value("${yadony.sms.max-sends-per-day-global:150}")
                                       String smsOtpMaxSendsPerDayGlobalProperty,
                                       @Value("${yadony.sms.blocked-country-codes:}")
                                       String smsBlockedCountryCodesProperty,
                                       @Value("${yadony.dac7.enabled:}") String dac7EnabledProperty,
                                       @Value("${yadony.dac7.reminders.enabled:}") String dac7RemindersEnabledProperty) {
        this.repository = repository;
        this.config = config;
        this.smsEnabledProperty = smsEnabledProperty;
        this.proEnabledProperty = proEnabledProperty;
        this.transportRoadEnabledProperty = transportRoadEnabledProperty;
        this.transportBoatEnabledProperty = transportBoatEnabledProperty;
        // Vide vaut faux — voir PlatformSettingsService.parseBooleanOrFalse : une variable
        // d'environnement declaree mais vide ferait sinon echouer le demarrage entier.
        this.kycDiditEnabledProperty = kycDiditEnabledProperty != null
                && !kycDiditEnabledProperty.isBlank()
                && Boolean.parseBoolean(kycDiditEnabledProperty.trim());
        this.criticalSmsFallbackEnabledProperty = criticalSmsFallbackEnabledProperty;
        this.assistantDailyQuotaProperty = quotaOr(assistantDailyQuotaProperty,
                PlatformSettingKey.DEFAULT_ASSISTANT_DAILY_QUOTA);
        this.assistantFormDraftDailyQuotaProperty = quotaOr(assistantFormDraftDailyQuotaProperty,
                PlatformSettingKey.DEFAULT_ASSISTANT_FORM_DRAFT_DAILY_QUOTA);
        this.paypalEnabledProperty = booleanOrFalse(paypalEnabledProperty);
        this.applePayEnabledProperty = booleanOrFalse(applePayEnabledProperty);
        this.googlePayEnabledProperty = booleanOrFalse(googlePayEnabledProperty);
        // Vide ou illisible vaut VRAI, à l'inverse des drapeaux ci-dessus : c'est la parade au
        // pompage de SMS, seul un « false » explicite rouvre l'inscription par SMS.
        this.smsOtpRegisteredNumbersOnlyProperty = smsOtpRegisteredNumbersOnlyProperty == null
                || !"false".equalsIgnoreCase(smsOtpRegisteredNumbersOnlyProperty.trim());
        this.smsOtpMaxNumbersPerAccountProperty = boundedOr(smsOtpMaxNumbersPerAccountProperty,
                PlatformSettingKey.MIN_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT,
                PlatformSettingKey.MAX_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT,
                PlatformSettingKey.DEFAULT_SMS_OTP_MAX_NUMBERS_PER_ACCOUNT);
        // Ramenés dans les bornes du panel plutôt que remplacés par le défaut : une valeur trop
        // grande (1000000 dans application-test.yml) veut dire « le plus large possible ».
        this.smsOtpMaxSendsPerHourGlobalProperty = clampedOr(smsOtpMaxSendsPerHourGlobalProperty,
                PlatformSettingKey.MAX_SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL,
                PlatformSettingKey.DEFAULT_SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL);
        this.smsOtpMaxSendsPerDayGlobalProperty = clampedOr(smsOtpMaxSendsPerDayGlobalProperty,
                PlatformSettingKey.MAX_SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL,
                PlatformSettingKey.DEFAULT_SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL);
        this.smsBlockedCountryCodesProperty = blockedCountryCodesOr(smsBlockedCountryCodesProperty);
        this.dac7EnabledProperty = booleanOrFalse(dac7EnabledProperty);
        this.dac7RemindersEnabledProperty = booleanOrFalse(dac7RemindersEnabledProperty);
    }

    /**
     * Indicatifs bloqués lus de l'environnement. Vide ou illisible vaut la liste par défaut, comme
     * {@code registered-numbers-only} : une variable déclarée mais vide ne doit pas rouvrir les SMS
     * vers l'Afrique. Seul « none » demande explicitement une liste vide (aucun pays bloqué).
     */
    static String blockedCountryCodesOr(String raw) {
        if (raw == null || raw.isBlank()) {
            return PlatformSettingKey.DEFAULT_SMS_BLOCKED_COUNTRY_CODES;
        }
        if ("none".equalsIgnoreCase(raw.trim())) {
            return "";
        }
        try {
            String codes = CallingCodeList.normalize(raw);
            return codes.isEmpty() ? PlatformSettingKey.DEFAULT_SMS_BLOCKED_COUNTRY_CODES : codes;
        } catch (IllegalArgumentException e) {
            log.warn("YADONY_SMS_BLOCKED_COUNTRY_CODES illisible ({}) : liste par défaut", e.getMessage());
            return PlatformSettingKey.DEFAULT_SMS_BLOCKED_COUNTRY_CODES;
        }
    }

    /** Entier de l'environnement ramené dans [1, max] ; vide ou illisible : le défaut. */
    private static int clampedOr(String raw, int max, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int value = Integer.parseInt(raw.trim());
            return Math.max(1, Math.min(max, value));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Entier lu de l'environnement dans les bornes du panel, sinon le défaut : jamais un démarrage en échec. */
    private static int boundedOr(String raw, int min, int max, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int value = Integer.parseInt(raw.trim());
            return value >= min && value <= max ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Vide ou absent vaut faux, comme {@code kyc_didit_enabled} : jamais un démarrage en échec. */
    private static boolean booleanOrFalse(String raw) {
        return raw != null && !raw.isBlank() && Boolean.parseBoolean(raw.trim());
    }

    /**
     * Quota lu de l'environnement sans jamais faire échouer le démarrage : vide, illisible ou hors des
     * bornes du panel (1 à 1000), on prend le défaut, comme pour les drapeaux booléens.
     */
    private static int quotaOr(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int value = Integer.parseInt(raw.trim());
            return value >= 1 && value <= 1000 ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        int inserted = seedMissingKeys();
        if (inserted > 0) {
            log.info("[CONFIG] {} parametre(s) plateforme amorce(s) depuis les properties", inserted);
        }
    }

    /** @return le nombre de lignes reellement inserees. Idempotent. */
    @Transactional
    public int seedMissingKeys() {
        Map<PlatformSettingKey, String> defaults = new EnumMap<>(PlatformSettingKey.class);
        defaults.put(PlatformSettingKey.COMMISSION_RATE,
                config.commission().rate().toPlainString());
        defaults.put(PlatformSettingKey.URGENCY_THRESHOLD_DAYS,
                String.valueOf(config.urgency().thresholdDays()));
        defaults.put(PlatformSettingKey.REIMBURSEMENT_CAP_EUR,
                config.reimbursement().maxAmountEur().toPlainString());
        defaults.put(PlatformSettingKey.SMS_ENABLED,
                String.valueOf(smsEnabledProperty));
        // Amorcé une seule fois depuis YADONY_SMS_OTP_REGISTERED_NUMBERS_ONLY : le back-office
        // fait ensuite autorité, changer la variable après coup ne fait plus rien.
        defaults.put(PlatformSettingKey.SMS_OTP_REGISTERED_NUMBERS_ONLY,
                String.valueOf(smsOtpRegisteredNumbersOnlyProperty));
        defaults.put(PlatformSettingKey.SMS_OTP_MAX_NUMBERS_PER_ACCOUNT,
                String.valueOf(smsOtpMaxNumbersPerAccountProperty));
        defaults.put(PlatformSettingKey.SMS_OTP_MAX_SENDS_PER_HOUR_GLOBAL,
                String.valueOf(smsOtpMaxSendsPerHourGlobalProperty));
        defaults.put(PlatformSettingKey.SMS_OTP_MAX_SENDS_PER_DAY_GLOBAL,
                String.valueOf(smsOtpMaxSendsPerDayGlobalProperty));
        defaults.put(PlatformSettingKey.SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR,
                String.valueOf(PlatformSettingKey.DEFAULT_SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR));
        // Amorcé une seule fois depuis YADONY_SMS_BLOCKED_COUNTRY_CODES, comme les réglages SMS
        // ci-dessus : le back-office fait ensuite autorité.
        defaults.put(PlatformSettingKey.SMS_BLOCKED_COUNTRY_CODES, smsBlockedCountryCodesProperty);
        // Vide : WhatsApp reste coupé tant qu'aucun pays n'est choisi dans le back-office.
        defaults.put(PlatformSettingKey.WHATSAPP_OTP_COUNTRY_CODES, "");
        defaults.put(PlatformSettingKey.WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL,
                String.valueOf(PlatformSettingKey.DEFAULT_WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL));
        defaults.put(PlatformSettingKey.WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL,
                String.valueOf(PlatformSettingKey.DEFAULT_WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL));
        defaults.put(PlatformSettingKey.PRO_ENABLED,
                String.valueOf(proEnabledProperty));
        defaults.put(PlatformSettingKey.KYC_DIDIT_ENABLED,
                String.valueOf(kycDiditEnabledProperty));
        defaults.put(PlatformSettingKey.CRITICAL_SMS_FALLBACK_ENABLED,
                String.valueOf(criticalSmsFallbackEnabledProperty));
        defaults.put(PlatformSettingKey.PHOTO_RETENTION_DAYS_AFTER_DELIVERY,
                String.valueOf(PlatformSettingKey.DEFAULT_PHOTO_RETENTION_DAYS));
        defaults.put(PlatformSettingKey.PHOTO_UPLOAD_DAILY_QUOTA,
                String.valueOf(PlatformSettingKey.DEFAULT_PHOTO_UPLOAD_DAILY_QUOTA));
        defaults.put(PlatformSettingKey.TRACKING_PHOTOS_MAX_PER_BID,
                String.valueOf(PlatformSettingKey.DEFAULT_TRACKING_PHOTOS_MAX_PER_BID));
        defaults.put(PlatformSettingKey.PHOTO_PURGE_ENABLED, "false");
        defaults.put(PlatformSettingKey.FLIGHTS_ENABLED, "false");
        defaults.put(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "false");
        // Modes route et bateau : amorcés une seule fois depuis YADONY_TRANSPORT_*_ENABLED (faux par défaut).
        defaults.put(PlatformSettingKey.TRANSPORT_ROAD_ENABLED, String.valueOf(transportRoadEnabledProperty));
        defaults.put(PlatformSettingKey.TRANSPORT_BOAT_ENABLED, String.valueOf(transportBoatEnabledProperty));
        defaults.put(PlatformSettingKey.REMOTE_CONFIG_FETCH_MINUTES,
                String.valueOf(PlatformSettingKey.DEFAULT_REMOTE_CONFIG_FETCH_MINUTES));
        defaults.put(PlatformSettingKey.INDIVIDUAL_TRIPS_ALERT_THRESHOLD,
                String.valueOf(PlatformSettingKey.DEFAULT_INDIVIDUAL_TRIPS_ALERT_THRESHOLD));
        defaults.put(PlatformSettingKey.ASSISTANT_DAILY_QUOTA, String.valueOf(assistantDailyQuotaProperty));
        defaults.put(PlatformSettingKey.ASSISTANT_FORM_DRAFT_DAILY_QUOTA,
                String.valueOf(assistantFormDraftDailyQuotaProperty));
        // Moyens de paiement : amorcés une seule fois depuis PAYMENTS_*_ENABLED (faux par défaut),
        // le back-office fait ensuite autorité — changer la variable après coup ne fait plus rien.
        // DAC7 : amorcés une seule fois depuis YADONY_DAC7_ENABLED et YADONY_DAC7_REMINDERS_ENABLED (faux par défaut),
        // le back-office fait ensuite autorité. Les messages ne s'amorcent allumés que si la collecte l'est.
        defaults.put(PlatformSettingKey.DAC7_ENABLED, String.valueOf(dac7EnabledProperty));
        defaults.put(PlatformSettingKey.DAC7_REMINDERS_ENABLED,
                String.valueOf(dac7EnabledProperty && dac7RemindersEnabledProperty));
        // Numéro WhatsApp du support : vide au départ (carte masquée dans l'app), réglé depuis le back-office.
        defaults.put(PlatformSettingKey.SUPPORT_WHATSAPP_NUMBER, "");
        // Centre d'aide de la console : assistant allumé, 60 questions par admin et par jour ; réglés depuis le back-office.
        defaults.put(PlatformSettingKey.ADMIN_HELP_ASSISTANT_ENABLED, "true");
        defaults.put(PlatformSettingKey.ADMIN_HELP_DAILY_QUOTA,
                String.valueOf(PlatformSettingKey.DEFAULT_ADMIN_HELP_DAILY_QUOTA));
        defaults.put(PlatformSettingKey.PAYMENTS_PAYPAL_ENABLED, String.valueOf(paypalEnabledProperty));
        defaults.put(PlatformSettingKey.PAYMENTS_APPLE_PAY_ENABLED, String.valueOf(applePayEnabledProperty));
        defaults.put(PlatformSettingKey.PAYMENTS_GOOGLE_PAY_ENABLED, String.valueOf(googlePayEnabledProperty));

        int inserted = 0;
        for (Map.Entry<PlatformSettingKey, String> entry : defaults.entrySet()) {
            PlatformSettingKey key = entry.getKey();
            if (repository.findBySettingKey(key.key()).isEmpty()) {
                repository.save(new PlatformSettingEntity(key.key(), entry.getValue(), key.type()));
                inserted++;
            }
        }
        return inserted;
    }
}

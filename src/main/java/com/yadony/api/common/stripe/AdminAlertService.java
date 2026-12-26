package com.yadony.api.common.stripe;

import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCallInterceptor;
import com.yadony.api.common.HttpErrorSummary;
import io.sentry.Sentry;
import io.sentry.SentryLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

@Service
public class AdminAlertService {
    private static final Logger log = LoggerFactory.getLogger(AdminAlertService.class);
    private static final DateTimeFormatter TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").withZone(ZoneOffset.UTC);

    /**
     * Gravité d'une alerte. Elle décide du niveau de log, donc de la métrique
     * {@code logback_events_total{level="error"}} sur laquelle repose la règle Grafana
     * « Pic d'erreurs serveur ». Journaliser un évènement métier en ERROR déclenchait
     * une alerte critique « erreurs serveur » à la quatrième en cinq minutes : quatre
     * tickets de support suffisaient.
     */
    enum Gravite {
        /** Évènement métier normal. Ni ERROR, ni Sentry, notification Telegram muette. */
        INFO,
        /** Anomalie à regarder, déjà comptée ailleurs ou non bloquante. */
        AVERTISSEMENT,
        /** Incident : argent, fraude, ou traitement définitivement perdu. */
        INCIDENT
    }

    private static final Set<String> CODES_INFO = Set.of(
            "SUPPORT_TICKET_CREATED",
            // Signalement de bug de l'app (scarabée, bug, paiement) : déjà une issue Sentry côté
            // app, mais Sentry ne relaie que la 1re d'un groupe. Ici, une alerte par signalement.
            "APP_REPORT_CREATED",
            "STRIPE_CHARGEBACK_CLOSED",
            // Litige sur une recharge clos : gel levé (et reprise rendue si gagné), rien à faire.
            "wallet-topup-dispute-closed",
            "KYC_IDENTITY_CANCELED");

    private static final Set<String> CODES_AVERTISSEMENT = Set.of(
            "SENTRY_ISSUE_CREATED",
            "SENTRY_ISSUE_UNRESOLVED",
            "KYC_IDENTITY_REJECTED",
            "EXCHANGE_RATE_SYNC_REJECTED",
            "PHOTO_PURGE_FAILING",
            "PHOTO_PURGE_STALE",
            "PHOTO_RECONCILE_BLOCKED",
            "FIREBASE_USER_DELETE_FAILED",
            // Remboursement wallet : Stripe injoignable, nouvel essai automatique toutes les 5 min.
            "wallet-self-refund-stripe-retry",
            // Suppression RGPD : session d'identité restée chez Didit, à effacer depuis sa console.
            "DIDIT_SESSION_DELETE_FAILED");

    /** Préfixe du message (log et issue Sentry) de toute alerte admin. */
    public static final String PREFIXE_ALERTE = "[ADMIN ALERT] ";

    /**
     * Préfixe des alertes « remise hors ligne arrivée après la décision » SANS preuve vérifiée
     * ({@code admin/LateHandoverScanAlertListener}) : simple déclaration du client, en avertissement.
     * Avec un numéro de suivi vérifié, l'alerte prend le préfixe {@code LATE_HANDOVER_SCAN_} et reste
     * un incident (règle par défaut).
     */
    public static final String PREFIXE_REMISE_TARDIVE_NON_VERIFIEE = "LATE_HANDOVER_CLAIM_";

    /**
     * Préfixe des alertes « carton arrivé chez le voyageur après l'annulation d'un colis achat en ligne »
     * ({@code admin/ShoppingStrayArrivalAlertListener}) : un objet à rendre, à suivre avec les deux parties, sans
     * argent en jeu. Avertissement, jamais un incident (ni ERROR, ni Sentry).
     */
    public static final String PREFIXE_CARTON_ORPHELIN = "SHOPPING_STRAY_";

    /**
     * Préfixe des alertes « problème signalé à la réception d'un achat en ligne »
     * ({@code admin/ShoppingProblemAlertListener}), une par colis : un client à aider, évènement métier. Avertissement,
     * jamais un incident.
     */
    public static final String PREFIXE_PROBLEME_ACHAT = "SHOPPING_PROBLEM_";

    /**
     * Préfixe des alertes « voyageur sans réponse à la question de livraison »
     * ({@code admin/DeliveryQuestionUnansweredAlertListener}), une par colis : quelqu'un à appeler, évènement métier
     * normal. Info, jamais un incident (ni ERROR, ni Sentry).
     */
    public static final String PREFIXE_LIVRAISON_SANS_REPONSE = "DELIVERY_UNANSWERED_";

    /**
     * Préfixe des alertes « vérification d'identité quittée avant la fin »
     * ({@code kyc/KycAbandonedAlerter}), une par utilisateur : un parcours à relancer par le
     * support, évènement métier normal. Info, jamais un incident (ni ERROR, ni Sentry).
     */
    public static final String PREFIXE_KYC_ABANDONNE = "KYC_ABANDONED_";

    /**
     * Préfixe des alertes « Didit ne répond pas pour cette session » ({@code kyc/KycPendingReconciler}),
     * une par utilisateur : à débloquer à la main, sans argent en jeu. Avertissement.
     */
    public static final String PREFIXE_KYC_EN_ATTENTE = "KYC_PENDING_";

    /**
     * Préfixe des alertes « budget des récompenses atteint » ({@code admin/RewardBudgetAlertJob}), suffixé du
     * mois et du seuil : un réglage à revoir, aucun argent perdu. Avertissement, jamais un incident.
     */
    public static final String PREFIXE_BUDGET_RECOMPENSES = "reward-budget-threshold-";

    /**
     * Préfixe des alertes « dépense des récompenses incalculable » ({@code admin/RewardBudgetAlertJob}), suffixé du jour :
     * la roue cesse seulement d'offrir du solde. Avertissement.
     */
    public static final String PREFIXE_DEPENSE_RECOMPENSES_INCONNUE = "reward-spending-unknown-";

    /** Préfixe des alertes nées d'un webhook Sentry. Voir {@link #raise}. */
    private static final String PREFIXE_SENTRY = "SENTRY_ISSUE_";

    private final RestClient restClient;
    private final String telegramBotToken;
    private final String telegramChatId;
    private final String environment;
    private final Executor telegramExecutor;

    public AdminAlertService() {
        this(withTimeouts(), null, null, "", telegramThread());
    }

    @Autowired
    public AdminAlertService(
            @Value("${yadony.telegram.bot-token:}") String telegramBotToken,
            @Value("${yadony.telegram.chat-id:}") String telegramChatId,
            @Value("${spring.profiles.active:}") String environment) {
        this(withTimeouts(), telegramBotToken, telegramChatId, environment, telegramThread());
    }

    /**
     * L'envoi Telegram part sur un thread dédié : la requête qui lève l'alerte (webhook
     * Sentry, Stripe, ticket support…) n'attend plus api.telegram.org. Un seul thread
     * garde l'ordre des messages ; démon, il ne retient pas l'arrêt de la JVM.
     */
    private static Executor telegramThread() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "admin-alert-telegram");
            thread.setDaemon(true);
            return thread;
        });
    }

    // Timeouts durs : RestClient.create() n'en a AUCUN (défauts JDK infinis) — une
    // alerte ne doit jamais pendre le thread qui la lève (2026-09-02, fetch BCE).
    // Surtout pas SimpleClientHttpRequestFactory : sur HttpURLConnection, un POST
    // redirigé est réémis SANS son corps, et l'alerte part vide (2026-09-05, Didit).
    private static RestClient withTimeouts() {
        return RestClient.builder()
                .requestFactory(ClientHttpRequestFactoryBuilder.detect()
                        .build(ClientHttpRequestFactorySettings.defaults()
                                .withConnectTimeout(Duration.ofSeconds(5))
                                .withReadTimeout(Duration.ofSeconds(10))))
                .requestInterceptor(new ServiceCallInterceptor(ObservedService.OTHER))
                .build();
    }

    /** Envoi Telegram synchrone : pour les tests qui vérifient le message envoyé. */
    AdminAlertService(RestClient restClient, String telegramBotToken, String telegramChatId, String environment) {
        this(restClient, telegramBotToken, telegramChatId, environment, Runnable::run);
    }

    AdminAlertService(RestClient restClient, String telegramBotToken, String telegramChatId, String environment,
                      Executor telegramExecutor) {
        this.restClient = restClient;
        this.telegramBotToken = telegramBotToken;
        this.telegramChatId = telegramChatId;
        this.environment = (environment == null || environment.isBlank()) ? "local" : environment;
        this.telegramExecutor = telegramExecutor;
    }

    public void raise(String code, String detail, Map<String, Object> context) {
        raise(code, detail, context, null);
    }

    /**
     * Variante qui affine l'empreinte Sentry : {@code ["admin-alert", code, empreinte]}.
     * Utile quand chaque objet concerné (un compte Connect, par exemple) mérite son issue :
     * une régression sur un compte redevient visible au lieu de se fondre dans l'issue
     * commune du code. {@code empreinte} nulle ou vide = empreinte par code seul.
     */
    public void raise(String code, String detail, Map<String, Object> context, String empreinte) {
        Gravite gravite = graviteDe(code);
        journaliser(gravite, code, detail, context);

        // Une alerte née d'un webhook Sentry ne doit JAMAIS repartir vers Sentry :
        // captureMessage y créerait une issue, dont le webhook rappellerait raise(),
        // dont le captureMessage créerait une issue… Le texte contient l'identifiant
        // de l'issue précédente, donc chaque tour produit une empreinte différente et
        // rien ne dédoublonne la boucle.
        boolean remonteVersSentry = gravite != Gravite.INFO && !code.startsWith(PREFIXE_SENTRY);
        if (remonteVersSentry) {
            // Une seule issue Sentry par alerte : celle-ci. Le log.error de journaliser()
            // reste (métrique Grafana, Sentry Logs) mais son ÉVÉNEMENT est écarté par
            // AdminAlertSentryFilter, qui reconnaît la capture à son tag admin_alert.
            // L'empreinte par code sépare les issues (un MONEY_INVARIANT ne se mêle plus
            // aux autres) sans que le détail variable n'en crée une par occurrence.
            Sentry.withScope(scope -> {
                context.forEach((k, v) -> scope.setExtra(k, String.valueOf(v)));
                scope.setTag(AdminAlertSentryFilter.TAG_ADMIN_ALERT, code);
                scope.setFingerprint(empreinte == null || empreinte.isBlank()
                        ? List.of("admin-alert", code)
                        : List.of("admin-alert", code, empreinte));
                Sentry.captureMessage(PREFIXE_ALERTE + code + " — " + detail, niveauSentry(gravite));
            });
        }

        sendTelegram(code, detail, context, gravite);
    }

    /**
     * Sévérité affichée dans le back-office ({@code admin_alerts.severity}) pour un code
     * d'alerte : {@code INFO}, {@code WARN} ou {@code CRITICAL}, alignée sur la gravité qui
     * décide déjà du niveau de log et de la notification Telegram.
     */
    public static String severityOf(String code) {
        return switch (graviteDe(code)) {
            case INFO -> "INFO";
            case AVERTISSEMENT -> "WARN";
            case INCIDENT -> "CRITICAL";
        };
    }

    static Gravite graviteDe(String code) {
        if (code == null) return Gravite.INCIDENT;
        if (CODES_INFO.contains(code)) return Gravite.INFO;
        if (CODES_AVERTISSEMENT.contains(code)) return Gravite.AVERTISSEMENT;
        if (code.startsWith(PREFIXE_REMISE_TARDIVE_NON_VERIFIEE)) return Gravite.AVERTISSEMENT;
        if (code.startsWith(PREFIXE_CARTON_ORPHELIN)) return Gravite.AVERTISSEMENT;
        if (code.startsWith(PREFIXE_PROBLEME_ACHAT)) return Gravite.AVERTISSEMENT;
        if (code.startsWith(PREFIXE_LIVRAISON_SANS_REPONSE)) return Gravite.INFO;
        if (code.startsWith(PREFIXE_KYC_ABANDONNE)) return Gravite.INFO;
        if (code.startsWith(PREFIXE_KYC_EN_ATTENTE)) return Gravite.AVERTISSEMENT;
        if (code.startsWith(PREFIXE_BUDGET_RECOMPENSES)) return Gravite.AVERTISSEMENT;
        if (code.startsWith(PREFIXE_DEPENSE_RECOMPENSES_INCONNUE)) return Gravite.AVERTISSEMENT;
        return Gravite.INCIDENT;
    }

    /** Niveau de l'issue Sentry : celui du log de la même alerte. */
    static SentryLevel niveauSentry(Gravite gravite) {
        return switch (gravite) {
            case INFO -> SentryLevel.INFO;
            case AVERTISSEMENT -> SentryLevel.WARNING;
            case INCIDENT -> SentryLevel.ERROR;
        };
    }

    private void journaliser(Gravite gravite, String code, String detail, Map<String, Object> context) {
        switch (gravite) {
            case INFO -> log.info("[ADMIN ALERT] {} — {} | context={}", code, detail, context);
            case AVERTISSEMENT -> log.warn("[ADMIN ALERT] {} — {} | context={}", code, detail, context);
            case INCIDENT -> log.error("[ADMIN ALERT] {} — {} | context={}", code, detail, context);
        }
    }

    private void sendTelegram(String code, String detail, Map<String, Object> context, Gravite gravite) {
        if (telegramBotToken == null || telegramBotToken.isBlank()
                || telegramChatId == null || telegramChatId.isBlank()) {
            return;
        }
        // Message construit tout de suite : horodatage de l'évènement, pas de l'envoi.
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("chat_id", telegramChatId);
        corps.put("text", buildMessage(code, detail, context));
        // Un évènement métier ne réveille personne ; un incident, si.
        corps.put("disable_notification", gravite == Gravite.INFO);
        telegramExecutor.execute(() -> {
            try {
                restClient.post()
                        .uri("https://api.telegram.org/bot{token}/sendMessage", telegramBotToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(corps)
                        .retrieve()
                        .toBodilessEntity();
            } catch (RestClientException e) {
                // Jamais e.getMessage() : il reprend l'URI, qui porte le jeton du bot.
                log.warn("Telegram alert failed for {}: {}", code, HttpErrorSummary.of(e));
            }
        });
    }

    private String buildMessage(String code, String detail, Map<String, Object> context) {
        StringBuilder sb = new StringBuilder();
        sb.append(emojiFor(code)).append(' ').append(titleFor(code)).append('\n');
        sb.append("Code : ").append(code).append('\n');
        sb.append(detail).append('\n');
        if (context != null && !context.isEmpty()) {
            sb.append('\n');
            context.forEach((key, value) -> sb.append("• ").append(key).append(" : ").append(value).append('\n'));
        }
        sb.append('\n');
        sb.append("🌍 Environnement : ").append(environment).append('\n');
        sb.append("🕒 ").append(TIMESTAMP_FORMAT.format(Instant.now())).append(" UTC");
        return sb.toString();
    }

    private String emojiFor(String code) {
        if (code.startsWith("KYC_")) return "🪪";
        if (code.startsWith("SENTRY_ISSUE_")) return "🐛";
        if (code.startsWith("SUPPORT_TICKET_")) return "💬";
        if (code.startsWith("APP_REPORT_")) return "🐞";
        if (code.equals("STRIPE_ACCOUNT_DEAUTHORIZED") || code.equals("STRIPE_CAPABILITY_LOST")) return "🏦";
        if (code.contains("CHARGEBACK") || code.contains("FRAUD")) return "⚠️";
        if (code.contains("REFUND")) return "💸";
        if (code.contains("PAYOUT") || code.contains("TRANSFER")) return "💰";
        if (code.contains("DEAD_LETTER")) return "☠️";
        if (code.startsWith("EXCHANGE_RATE_")) return "💱";
        return "🚨";
    }

    private String titleFor(String code) {
        return switch (code) {
            case "KYC_IDENTITY_REJECTED" -> "Vérification KYC échouée";
            case "KYC_IDENTITY_CANCELED" -> "Vérification KYC annulée";
            case "STRIPE_ACCOUNT_DEAUTHORIZED" -> "Compte Stripe Connect déconnecté";
            case "STRIPE_CAPABILITY_LOST" -> "Capacité Stripe perdue";
            case "STRIPE_PAYOUT_FAILED" -> "Virement voyageur échoué";
            case "STRIPE_TRANSFER_REVERSED" -> "Transfert Stripe annulé";
            case "STRIPE_REFUND_FAILED" -> "Remboursement échoué";
            case "STRIPE_EARLY_FRAUD_WARNING" -> "Alerte fraude Stripe";
            case "STRIPE_CHARGEBACK_OPENED" -> "Litige carte ouvert";
            case "STRIPE_CHARGEBACK_CLOSED" -> "Litige carte clôturé";
            case "CHARGEBACK_TRANSFER_BLOCKED" -> "Libération escrow bloquée";
            case "REFUND_AFTER_RELEASE" -> "Remboursement après versement";
            case "STRIPE_DEAD_LETTER" -> "Event Stripe en échec définitif";
            case "BILLING_CHECKOUT_UNRESOLVED_USER" -> "Paiement PRO encaissé sans utilisateur identifiable";
            case "SENTRY_ISSUE_CREATED" -> "Nouvelle erreur Sentry";
            case "SENTRY_ISSUE_UNRESOLVED" -> "Régression Sentry (erreur redevenue active)";
            case "SUPPORT_TICKET_CREATED" -> "Nouveau ticket support";
            case "APP_REPORT_CREATED" -> "Nouveau signalement de bug";
            case "EXCHANGE_RATE_SYNC_FAILED" -> "Synchronisation des taux de change échouée";
            case "EXCHANGE_RATE_SYNC_REJECTED" -> "Taux de change refusés (variation anormale)";
            default -> "Alerte système";
        };
    }
}

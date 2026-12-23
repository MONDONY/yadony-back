package com.yadony.api.ratelimit;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * Limites de débit appliquées par l'application, en complément de nginx.
 *
 * <p>nginx compte par IP, et derrière le CGNAT d'un opérateur mobile africain des
 * centaines d'abonnés partagent une seule adresse publique : sa limite reste donc
 * large (anti-flood). Ici, la clé est le <b>compte</b> (uid Firebase) pour tout ce qui
 * est authentifié : un abus est freiné sans pénaliser les voisins du même opérateur.
 * Seuls les points d'entrée appelés avant toute connexion (inscription, envoi et
 * vérification de code OTP) comptent par IP.
 *
 * <p>Les chemins sont relatifs au context-path {@code /api/v1}. Les valeurs par défaut
 * se surchargent par {@code yadony.rate-limit.rules.<nom>.limit|window}.
 */
public enum RateLimitRule {

    /**
     * Garde-fou général par compte. L'app tire une dizaine d'appels au lancement puis à
     * chaque écran : 300/min (5/s soutenus) laisse une navigation rapide intacte et borne
     * un script qui tournerait avec un jeton volé.
     */
    ACCOUNT(Key.ACCOUNT, Set.of(), List.of("/**"), 300, Duration.ofMinutes(1)),

    /**
     * Actions de paiement (Stripe, Stripe Connect, pawaPay, solde) par compte. Chacune
     * appelle un prestataire facturé ou crée une intention de paiement : 20/min couvre
     * une hésitation entre deux moyens de paiement, pas un test de cartes volées.
     */
    PAYMENT_MINUTE(Key.ACCOUNT, Methods.WRITE, PaymentPaths.PATTERNS, 20, Duration.ofMinutes(1)),

    /** Même périmètre sur une heure : un script lent passe sous la limite à la minute. */
    PAYMENT_HOUR(Key.ACCOUNT, Methods.WRITE, PaymentPaths.PATTERNS, 100, Duration.ofHours(1)),

    /**
     * Création de session KYC : chaque appel ouvre une session chez Didit, facturée.
     * Un utilisateur légitime en ouvre une ou deux.
     */
    KYC_SESSION(Key.ACCOUNT, Methods.WRITE, List.of("/kyc/session"), 10, Duration.ofHours(1)),

    /**
     * Devis d'une demande : il valide aussi les codes promo, et sans limite il sert
     * d'oracle pour deviner des codes valides.
     */
    PROMO_QUOTE(Key.ACCOUNT, Set.of("POST"), List.of("/bids/quote"), 60, Duration.ofMinutes(1)),

    /** Saisie d'un code de parrainage : même risque d'oracle que les codes promo. */
    REFERRAL_REDEEM(Key.ACCOUNT, Set.of("POST"), List.of("/referral/redeem"), 10, Duration.ofHours(1)),

    /**
     * Saisie d'un code de recharge : chaque code valide crédite le solde. Le service borne
     * déjà les échecs (par compte, par IP, au total) ; cette règle borne aussi les essais
     * réussis d'un même compte.
     */
    TOPUP_CODE_REDEEM(Key.ACCOUNT, Set.of("POST"), List.of("/wallet/topup-codes/redeem"), 10, Duration.ofHours(1)),

    /**
     * Même saisie par IP, tous comptes confondus : freine la force brute répartie sur des
     * comptes jetables. Large à cause du CGNAT : 60 essais par heure et par IP.
     */
    TOPUP_CODE_REDEEM_IP(Key.IP, Set.of("POST"), List.of("/wallet/topup-codes/redeem"), 60, Duration.ofHours(1)),

    /**
     * Créations de compte ({@code POST /auth/register}) depuis une même IP. Un test
     * d'intrusion du 13/12/2026 a ouvert 9 comptes en une heure depuis une seule adresse :
     * rien ne bornait l'inscription par IP. 6 par heure.
     *
     * <p>CGNAT : en Afrique de l'Ouest, des centaines d'abonnés d'un même opérateur
     * partagent une IP publique. 6 inscriptions par heure et par IP restent très
     * au-dessus d'un usage normal (un nouvel abonné s'inscrit une fois), mais un jour de
     * forte acquisition (campagne, parrainage) un opérateur entier peut les atteindre. Le
     * refus porte le code {@code too-many-registrations} et {@code Retry-After}.
     *
     * <p>Seules les créations de compte <b>réussies</b> sont comptées (voir
     * {@link RegistrationQuotaListener}) : le créneau est réservé atomiquement à l'entrée (une
     * rafale parallèle ne dépasse pas la limite) puis rendu si la requête n'a pas créé de
     * compte (anonyme, invalide, rejouée, exception). Sinon un script anonyme épuiserait le
     * quota d'une IP partagée (CGNAT) et bloquerait les vraies inscriptions.
     * Ajuster sans déployer de code : {@code YADONY_RATE_LIMIT_REGISTER_PER_IP} (limite) et
     * {@code YADONY_RATE_LIMIT_REGISTER_WINDOW} (fenêtre, ex. {@code 1h}), ou
     * {@code yadony.rate-limit.rules.register-ip.limit|window}.
     */
    REGISTER_IP(Key.IP, Set.of("POST"), List.of("/auth/register"), 6, Duration.ofHours(1),
            "too-many-registrations"),

    /**
     * Envois de code OTP depuis une même IP, toutes adresses et tous numéros confondus.
     * La limite par adresse existe déjà dans les services OTP ; celle-ci freine
     * l'arrosage de milliers de destinataires (SMS pumping, saturation de la boîte
     * d'envoi) : chaque envoi coûte un e-mail ou un SMS. 12 par heure et par IP.
     *
     * <p>CGNAT : une connexion légitime demande un code, parfois deux (code mal reçu) ;
     * 12 par heure laissent passer plusieurs abonnés d'un même opérateur. Ajuster :
     * {@code YADONY_RATE_LIMIT_OTP_SEND_PER_IP} / {@code YADONY_RATE_LIMIT_OTP_SEND_WINDOW}.
     */
    OTP_SEND_IP(Key.IP, Set.of("POST"),
            List.of("/auth/email-otp/send", "/auth/sms-otp/send"), 12, Duration.ofHours(1)),

    /**
     * Codes SMS demandés par un même compte (invité compris) sur 24 h. Un compte connecté
     * sans numéro peut demander un code pour un numéro encore inconnu (ajout au profil,
     * SmsOtpService) : sans plafond, un seul compte arroserait des milliers de numéros,
     * chacun sous sa propre limite (pompage du 08/11/2026). Même budget que la limite
     * journalière par numéro.
     */
    SMS_OTP_SEND_ACCOUNT(Key.ACCOUNT, Set.of("POST"), List.of("/auth/sms-otp/send"), 10, Duration.ofDays(1)),

    /**
     * Déclarations de numéro sans SMS par un même compte sur 24 h. La limite par IP
     * ({@link #OTP_VERIFY_IP}) se contourne en changeant d'adresse, et chaque déclaration d'un
     * nouveau numéro écrit une ligne d'audit immuable et un claim Firebase. Même budget que
     * l'envoi de codes SMS.
     */
    SMS_OTP_DECLARE_ACCOUNT(Key.ACCOUNT, Set.of("POST"), List.of("/auth/sms-otp/declare"), 10, Duration.ofDays(1)),

    /**
     * Vérifications de code depuis une même IP. Le budget par adresse (5 essais) borne
     * la force brute sur UN compte ; celle-ci borne l'essai d'un même code sur des
     * milliers d'adresses. 30 par heure et par IP (CGNAT : plusieurs abonnés, quelques
     * essais chacun). Ajuster : {@code YADONY_RATE_LIMIT_OTP_VERIFY_PER_IP} /
     * {@code YADONY_RATE_LIMIT_OTP_VERIFY_WINDOW}.
     */
    OTP_VERIFY_IP(Key.IP, Set.of("POST"),
            List.of("/auth/email-otp/verify", "/auth/sms-otp/verify",
                    "/auth/email-otp/attach", "/auth/sms-otp/attach",
                    "/auth/sms-otp/declare"),
            30, Duration.ofHours(1)),

    /**
     * Page publique de suivi d'un colis hors Yadony ({@code /c/{token}}), sans compte : freine le sondage de jetons
     * (43 caractères, hors de portée du hasard, mais la page reste ouverte à tous) et le moissonnage. Large à cause
     * du CGNAT : 60 ouvertures par 10 min et par IP.
     */
    EXTERNAL_PARCEL_PAGE_IP(Key.IP, Set.of("GET"), List.of("/c/*"), 60, Duration.ofMinutes(10)),

    /**
     * « Ajouter à mes colis » ({@code POST /me/external-parcels/claim}) par compte : le numéro de suivi seul ne
     * rattache rien (le téléphone de confiance doit correspondre), mais sans limite le point d'accès servirait à
     * énumérer des numéros {@code DON-}. Un utilisateur légitime en ajoute un ou deux : 20 essais par heure.
     */
    EXTERNAL_PARCEL_CLAIM(Key.ACCOUNT, Set.of("POST"), List.of("/me/external-parcels/claim"), 20,
            Duration.ofHours(1)),

    /**
     * Recherche unique du guichet d'un magasin ({@code POST /company/stores/{id}/lookup}) par compte : chaque appel lit
     * des colis de deux types, et sans limite le point d'accès servirait à énumérer des numéros {@code DON-} (il ne
     * rend que les colis de la société de l'appelant, mais un compte de magasinier suffit à l'interroger). Un
     * magasinier qui scanne en continu passe largement (le lecteur de codes-barres tire quelques colis par minute au
     * plus) : 120 recherches par minute.
     */
    STORE_LOOKUP(Key.ACCOUNT, Set.of("POST"), List.of("/company/stores/*/lookup"), 120, Duration.ofMinutes(1)),

    /**
     * Recherches de personnes par leur nom ({@code GET /travelers/search}, {@code GET /package-requests/authors/search})
     * par compte, invité compris : l'app les appelle pendant la frappe (après une pause), une personne qui cherche
     * reste loin de 60 par minute. Sans borne, un script parcourrait l'annuaire deux lettres à la fois.
     */
    NAME_SEARCH(Key.ACCOUNT, Set.of("GET"), List.of("/travelers/search", "/package-requests/authors/search"), 60,
            Duration.ofMinutes(1)),

    /**
     * Tours de roue ({@code POST /me/wheels/{normal|gold}/spins}) par compte : une série a 10 chances au plus et
     * l'animation dure plusieurs secondes, 20 par minute couvre aussi les réessais réseau.
     */
    WHEEL_SPIN(Key.ACCOUNT, Set.of("POST"), List.of("/me/wheels/*/spins"), 20, Duration.ofMinutes(1)),

    /**
     * Fenêtres montrées ({@code POST /me/wheels/displays}) et rappel ({@code PUT /me/wheels/reminder}) par compte : une
     * fenêtre fait trois appels au plus, quelques-unes par jour.
     */
    WHEEL_WRITE(Key.ACCOUNT, Set.of("POST", "PUT"), List.of("/me/wheels/displays", "/me/wheels/reminder"), 30,
            Duration.ofMinutes(1));

    /** Ce qui identifie le demandeur pour une règle. */
    enum Key { ACCOUNT, IP }

    private final Key key;
    private final Set<String> methods;
    private final List<String> patterns;
    private final int defaultLimit;
    private final Duration defaultWindow;
    private final String errorCode;

    RateLimitRule(Key key, Set<String> methods, List<String> patterns,
                  int defaultLimit, Duration defaultWindow) {
        this(key, methods, patterns, defaultLimit, defaultWindow, RateLimitExceededException.CODE);
    }

    RateLimitRule(Key key, Set<String> methods, List<String> patterns,
                  int defaultLimit, Duration defaultWindow, String errorCode) {
        this.errorCode = errorCode;
        this.key = key;
        this.methods = methods;
        this.patterns = patterns;
        this.defaultLimit = defaultLimit;
        this.defaultWindow = defaultWindow;
    }

    Key key() { return key; }

    /** Méthodes HTTP concernées ; vide = toutes. */
    Set<String> methods() { return methods; }

    List<String> patterns() { return patterns; }

    int defaultLimit() { return defaultLimit; }

    Duration defaultWindow() { return defaultWindow; }

    /** Code métier du 429 (RFC 7807) ; {@code too-many-requests} sauf règle dédiée. */
    String errorCode() { return errorCode; }

    /** Règle qui ne garde son créneau que si la requête a créé un compte (sinon rendu en fin de requête). */
    boolean countsOnSuccessOnly() { return this == REGISTER_IP; }

    /** Nom de propriété : {@code PAYMENT_MINUTE} → {@code payment-minute}. */
    String propertyName() {
        return name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    }

    private static final class Methods {
        static final Set<String> WRITE = Set.of("POST", "PUT", "PATCH", "DELETE");
    }

    /**
     * Points d'entrée qui déclenchent un paiement ou touchent un compte de paiement.
     * Les webhooks et callbacks des prestataires n'y figurent pas : ils sont exclus de
     * l'intercepteur (leur signature les authentifie, un 429 y perdrait un événement).
     */
    private static final class PaymentPaths {
        static final List<String> PATTERNS = List.of(
                "/payments/connect/**",
                "/payments",
                "/payments/me/ephemeral-key",
                "/payments/intents/*/save-payment-method",
                "/payments/mobile-money/**",
                "/wallet/topup",
                "/wallet/topup/**",
                "/wallet/*/refund-request",
                "/wallet/topup-codes/redeem",
                "/auth/me/wallet-refund-request",
                "/bids/checkout",
                "/bids/*/confirm-payment",
                "/bids/*/negotiation/checkout",
                "/bids/*/mobile-money/**",
                "/bids/*/accept-with-commission",
                "/bids/*/confirm-acceptance",
                // Supplément et avenant : création puis paiement ou autorisation (le devis
                // « quote » et la lecture des options restent hors limite de paiement).
                "/bids/*/supplements",
                "/bids/*/supplements/*/*",
                "/bids/*/supplements/*/*/*",
                "/bids/*/amendments",
                "/bids/*/amendments/*/*",
                "/bids/*/amendments/*/*/*",
                "/negotiations/*/checkout",
                "/negotiations/*/settle-commission",
                "/negotiations/*/confirm-commission",
                "/negotiations/*/decline-commission",
                "/negotiations/*/initiate-payment",
                "/negotiations/*/mobile-money/**",
                "/traveler/commission-method/**",
                "/billing/checkout-session",
                "/billing/portal-session");
    }
}

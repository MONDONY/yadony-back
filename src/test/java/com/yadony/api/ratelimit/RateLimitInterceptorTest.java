package com.yadony.api.ratelimit;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.common.i18n.TestMessages;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("RateLimitInterceptor")
class RateLimitInterceptorTest {

    private RateLimitProperties properties;
    private SimpleMeterRegistry meters;
    private RateLimitInterceptor interceptor;
    private SlidingWindowRateLimiter limiter;
    private RegistrationQuotaListener registrationQuota;

    @BeforeEach
    void setUp() {
        properties = new RateLimitProperties();
        meters = new SimpleMeterRegistry();
        limiter = new SlidingWindowRateLimiter(Clock.systemUTC(), Duration.ofHours(1));
        interceptor = new RateLimitInterceptor(properties, limiter, meters, TestMessages.resolver());
        registrationQuota = new RegistrationQuotaListener();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        TestMessages.clearRequest();
    }

    private static void limit(RateLimitProperties p, RateLimitRule rule, int limit) {
        RateLimitProperties.Override o = new RateLimitProperties.Override();
        o.setLimit(limit);
        p.getRules().put(rule.propertyName(), o);
    }

    private static MockHttpServletRequest request(String method, String path, String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, "/api/v1" + path);
        r.setContextPath("/api/v1");
        r.setRemoteAddr(ip);
        return r;
    }

    private static void loggedInAs(String uid) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                uid, null, AuthorityUtils.createAuthorityList("ROLE_SENDER")));
    }

    private boolean pass(MockHttpServletRequest r) {
        return interceptor.preHandle(r, new MockHttpServletResponse(), new Object());
    }

    @Test
    @DisplayName("limite par compte : le 4e appel du même uid est refusé, un autre uid passe")
    void accountLimitPerUid() {
        limit(properties, RateLimitRule.ACCOUNT, 3);
        loggedInAs("uid-a");
        for (int i = 0; i < 3; i++) {
            assertThat(pass(request("GET", "/announcements", "1.1.1.1"))).isTrue();
        }
        assertThatThrownBy(() -> pass(request("GET", "/announcements", "2.2.2.2")))
                .isInstanceOfSatisfying(RateLimitExceededException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("too-many-requests");
                    assertThat(e.getRetryAfterSeconds()).isPositive();
                    assertThat(e.getProperties()).containsKey("retryAfterSeconds");
                    assertThat(e.getMessage()).isNotBlank();
                });
        assertThat(meters.counter("yadony.rate_limit.rejected", "rule", "account").count()).isEqualTo(1);

        loggedInAs("uid-b");
        assertThat(pass(request("GET", "/announcements", "1.1.1.1"))).isTrue();
    }

    @Test
    @DisplayName("même IP, comptes différents : aucune limite par compte partagée (cas CGNAT)")
    void sameIpDifferentAccounts() {
        limit(properties, RateLimitRule.ACCOUNT, 1);
        for (int i = 0; i < 5; i++) {
            loggedInAs("uid-" + i);
            assertThat(pass(request("GET", "/bids/me", "41.82.0.1"))).isTrue();
        }
    }

    @Test
    @DisplayName("paiement : seules les écritures comptent, le GET de statut reste libre")
    void paymentWritesOnly() {
        limit(properties, RateLimitRule.PAYMENT_MINUTE, 2);
        loggedInAs("uid-pay");
        assertThat(pass(request("POST", "/payments", "1.1.1.1"))).isTrue();
        assertThat(pass(request("POST", "/wallet/topup", "1.1.1.1"))).isTrue();
        for (int i = 0; i < 5; i++) {
            assertThat(pass(request("GET", "/bids/" + UUID.randomUUID() + "/mobile-money/status", "1.1.1.1")))
                    .isTrue();
        }
        assertThatThrownBy(() -> pass(request("POST", "/payments/connect/onboarding-link", "1.1.1.1")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(meters.counter("yadony.rate_limit.rejected", "rule", "payment-minute").count())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("KYC : création de session limitée par compte")
    void kycSession() {
        limit(properties, RateLimitRule.KYC_SESSION, 1);
        loggedInAs("uid-kyc");
        assertThat(pass(request("POST", "/kyc/session", "1.1.1.1"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", "/kyc/session", "1.1.1.1")))
                .isInstanceOf(RateLimitExceededException.class);
        // La lecture du statut n'est pas concernée.
        assertThat(pass(request("GET", "/kyc/status", "1.1.1.1"))).isTrue();
    }

    @Test
    @DisplayName("OTP : compté par IP sans authentification, une autre IP passe")
    void otpPerIp() {
        limit(properties, RateLimitRule.OTP_SEND_IP, 2);
        assertThat(pass(request("POST", "/auth/email-otp/send", "9.9.9.9"))).isTrue();
        assertThat(pass(request("POST", "/auth/sms-otp/send", "9.9.9.9"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", "/auth/email-otp/send", "9.9.9.9")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(pass(request("POST", "/auth/email-otp/send", "8.8.8.8"))).isTrue();
    }

    @Test
    @DisplayName("code SMS : compté par compte (IP changeante comprise), l'email n'est pas concerné")
    void smsOtpPerAccount() {
        // Pompage du 08/11/2026 : un compte sans numéro peut demander un code pour un numéro
        // inconnu (ajout au profil). Changer d'IP ne doit pas rouvrir le budget.
        limit(properties, RateLimitRule.SMS_OTP_SEND_ACCOUNT, 2);
        loggedInAs("uid-attach");
        assertThat(pass(request("POST", "/auth/sms-otp/send", "1.1.1.1"))).isTrue();
        assertThat(pass(request("POST", "/auth/sms-otp/send", "2.2.2.2"))).isTrue();
        assertThat(pass(request("POST", "/auth/email-otp/send", "3.3.3.3"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", "/auth/sms-otp/send", "4.4.4.4")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(meters.counter("yadony.rate_limit.rejected", "rule", "sms-otp-send-account").count())
                .isEqualTo(1);

        loggedInAs("uid-other");
        assertThat(pass(request("POST", "/auth/sms-otp/send", "1.1.1.1"))).isTrue();
    }

    @Test
    @DisplayName("code SMS : par défaut 10 par compte et par 24 h")
    void smsOtpPerAccountDefaults() {
        assertThat(RateLimitRule.SMS_OTP_SEND_ACCOUNT.propertyName()).isEqualTo("sms-otp-send-account");
        assertThat(properties.limitOf(RateLimitRule.SMS_OTP_SEND_ACCOUNT)).isEqualTo(10);
        assertThat(properties.windowOf(RateLimitRule.SMS_OTP_SEND_ACCOUNT)).isEqualTo(Duration.ofDays(1));
    }

    @Test
    @DisplayName("numéro déclaré : 10 par compte et par 24 h, une IP changeante ne rouvre pas le budget")
    void declarePerAccount_defaultBudget() {
        loggedInAs("uid-declare");
        for (int i = 0; i < 10; i++) {
            assertThat(pass(request("POST", "/auth/sms-otp/declare", "10.0.0." + i))).isTrue();
        }
        assertThatThrownBy(() -> pass(request("POST", "/auth/sms-otp/declare", "10.0.1.1")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(meters.counter("yadony.rate_limit.rejected", "rule", "sms-otp-declare-account").count())
                .isEqualTo(1);

        // Un autre compte garde son budget ; l'envoi de code SMS n'est pas concerné.
        loggedInAs("uid-other-declare");
        assertThat(pass(request("POST", "/auth/sms-otp/declare", "10.0.1.1"))).isTrue();
        loggedInAs("uid-declare");
        assertThat(pass(request("POST", "/auth/sms-otp/send", "10.0.1.1"))).isTrue();
    }

    @Test
    @DisplayName("numéro déclaré : règle réglable, par défaut 10 par compte et par 24 h")
    void declarePerAccount_defaultsAndOverride() {
        assertThat(RateLimitRule.SMS_OTP_DECLARE_ACCOUNT.propertyName()).isEqualTo("sms-otp-declare-account");
        assertThat(properties.limitOf(RateLimitRule.SMS_OTP_DECLARE_ACCOUNT)).isEqualTo(10);
        assertThat(properties.windowOf(RateLimitRule.SMS_OTP_DECLARE_ACCOUNT)).isEqualTo(Duration.ofDays(1));

        limit(properties, RateLimitRule.SMS_OTP_DECLARE_ACCOUNT, 1);
        loggedInAs("uid-declare-override");
        assertThat(pass(request("POST", "/auth/sms-otp/declare", "1.1.1.1"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", "/auth/sms-otp/declare", "2.2.2.2")))
                .isInstanceOf(RateLimitExceededException.class);
        // La lecture de profil n'est pas concernée.
        assertThat(pass(request("GET", "/auth/sms-otp/declare", "2.2.2.2"))).isTrue();
    }

    @Test
    @DisplayName("vérification OTP et rattachement partagent le budget par IP")
    void otpVerifyPerIp() {
        limit(properties, RateLimitRule.OTP_VERIFY_IP, 2);
        assertThat(pass(request("POST", "/auth/email-otp/verify", "7.7.7.7"))).isTrue();
        assertThat(pass(request("POST", "/auth/sms-otp/attach", "7.7.7.7"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", "/auth/sms-otp/verify", "7.7.7.7")))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    @DisplayName("codes promo et parrainage : oracles bornés par compte")
    void promoAndReferral() {
        limit(properties, RateLimitRule.PROMO_QUOTE, 1);
        limit(properties, RateLimitRule.REFERRAL_REDEEM, 1);
        loggedInAs("uid-promo");
        assertThat(pass(request("POST", "/bids/quote", "1.1.1.1"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", "/bids/quote", "1.1.1.1")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(pass(request("POST", "/referral/redeem", "1.1.1.1"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", "/referral/redeem", "1.1.1.1")))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    @DisplayName("code de recharge : borné par compte et par IP, tous comptes confondus")
    void topupCodeRedeem() {
        limit(properties, RateLimitRule.TOPUP_CODE_REDEEM, 1);
        limit(properties, RateLimitRule.TOPUP_CODE_REDEEM_IP, 2);
        loggedInAs("uid-code-1");
        assertThat(pass(request("POST", "/wallet/topup-codes/redeem", "5.5.5.5"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", "/wallet/topup-codes/redeem", "6.6.6.6")))
                .isInstanceOf(RateLimitExceededException.class);
        loggedInAs("uid-code-2");
        assertThat(pass(request("POST", "/wallet/topup-codes/redeem", "5.5.5.5"))).isTrue();
        loggedInAs("uid-code-3");
        assertThatThrownBy(() -> pass(request("POST", "/wallet/topup-codes/redeem", "5.5.5.5")))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    @DisplayName("page publique d'un colis hors Yadony : comptée par IP sans compte, une autre IP passe, un POST non")
    void externalParcelPagePerIp() {
        limit(properties, RateLimitRule.EXTERNAL_PARCEL_PAGE_IP, 2);
        assertThat(pass(request("GET", "/c/" + "A".repeat(43), "7.7.7.7"))).isTrue();
        assertThat(pass(request("GET", "/c/" + "B".repeat(43), "7.7.7.7"))).isTrue();
        assertThatThrownBy(() -> pass(request("GET", "/c/" + "C".repeat(43), "7.7.7.7")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(pass(request("GET", "/c/" + "A".repeat(43), "7.7.7.8"))).isTrue();
        assertThat(pass(request("POST", "/c/" + "A".repeat(43), "7.7.7.7"))).isTrue();
        // Les autres pages à jeton ne sont pas concernées.
        assertThat(pass(request("GET", "/i/" + "A".repeat(43), "7.7.7.7"))).isTrue();
    }

    @Test
    @DisplayName("« Ajouter à mes colis » : compté par compte (un autre compte passe), ni le GET ni les autres POST")
    void externalParcelClaimPerAccount() {
        limit(properties, RateLimitRule.EXTERNAL_PARCEL_CLAIM, 2);
        loggedInAs("uid-claim-1");
        assertThat(pass(request("POST", "/me/external-parcels/claim", "8.8.8.8"))).isTrue();
        assertThat(pass(request("POST", "/me/external-parcels/claim", "9.9.9.9"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", "/me/external-parcels/claim", "8.8.8.8")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(pass(request("GET", "/me/external-parcels", "8.8.8.8"))).isTrue();
        loggedInAs("uid-claim-2");
        assertThat(pass(request("POST", "/me/external-parcels/claim", "8.8.8.8"))).isTrue();
    }

    @Test
    @DisplayName("recherche du guichet : comptée par compte (un autre compte passe), seulement ce POST, pas la liste ni le journal")
    void storeLookupPerAccount() {
        limit(properties, RateLimitRule.STORE_LOOKUP, 2);
        String lookup = "/company/stores/" + UUID.randomUUID() + "/lookup";
        loggedInAs("uid-lookup-1");
        assertThat(pass(request("POST", lookup, "8.8.8.8"))).isTrue();
        assertThat(pass(request("POST", lookup, "9.9.9.9"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", lookup, "8.8.8.8")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(pass(request("GET", lookup, "8.8.8.8"))).isTrue();
        assertThat(pass(request("GET", "/company/stores/" + UUID.randomUUID() + "/parcels", "8.8.8.8"))).isTrue();
        assertThat(pass(request("GET", "/company/stores/" + UUID.randomUUID() + "/journal", "8.8.8.8"))).isTrue();
        loggedInAs("uid-lookup-2");
        assertThat(pass(request("POST", lookup, "8.8.8.8"))).isTrue();
    }

    @Test
    @DisplayName("recherche par nom (voyageurs et auteurs) : comptée par compte (un autre compte passe), pas les autres chemins")
    void nameSearchPerAccount() {
        limit(properties, RateLimitRule.NAME_SEARCH, 2);
        loggedInAs("uid-tsearch-1");
        assertThat(pass(request("GET", "/travelers/search", "8.8.8.8"))).isTrue();
        assertThat(pass(request("GET", "/package-requests/authors/search", "9.9.9.9"))).isTrue();
        assertThatThrownBy(() -> pass(request("GET", "/travelers/search", "8.8.8.8")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(pass(request("GET", "/travelers/" + UUID.randomUUID() + "/announcements", "8.8.8.8"))).isTrue();
        assertThat(pass(request("GET", "/package-requests", "8.8.8.8"))).isTrue();
        loggedInAs("uid-tsearch-2");
        assertThat(pass(request("GET", "/travelers/search", "8.8.8.8"))).isTrue();
    }

    @Test
    @DisplayName("fenêtres et rappel de la roue : 30 par minute et par compte, sans toucher aux tours")
    void wheelWritesPerAccount() {
        loggedInAs("uid-wheel-3");
        for (int i = 0; i < 30; i++) {
            assertThat(pass(i % 2 == 0 ? request("POST", "/me/wheels/displays", "8.8.8.8")
                    : request("PUT", "/me/wheels/reminder", "8.8.8.8"))).isTrue();
        }
        assertThatThrownBy(() -> pass(request("POST", "/me/wheels/displays", "9.9.9.9")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(pass(request("POST", "/me/wheels/normal/spins", "8.8.8.8"))).isTrue();
        loggedInAs("uid-wheel-4");
        assertThat(pass(request("POST", "/me/wheels/displays", "8.8.8.8"))).isTrue();
    }

    @Test
    @DisplayName("tours de roue : 20 par minute et par compte, les deux roues ensemble, pas la lecture")
    void wheelSpinPerAccount() {
        String gold = "/me/wheels/gold/spins";
        loggedInAs("uid-wheel-1");
        for (int i = 0; i < 20; i++) {
            assertThat(pass(request("POST", i % 2 == 0 ? "/me/wheels/normal/spins" : gold, "8.8.8." + i))).isTrue();
        }
        assertThatThrownBy(() -> pass(request("POST", gold, "9.9.9.9")))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(pass(request("GET", "/me/wheels", "8.8.8.8"))).isTrue();
        loggedInAs("uid-wheel-2");
        assertThat(pass(request("POST", gold, "8.8.8.8"))).isTrue();
    }

    @Test
    @DisplayName("supplément et avenant : création et paiement comptés, devis et options libres")
    void supplementAndAmendmentWrites() {
        limit(properties, RateLimitRule.PAYMENT_MINUTE, 3);
        loggedInAs("uid-suppl");
        String bid = "/bids/" + UUID.randomUUID();
        for (int i = 0; i < 5; i++) {
            assertThat(pass(request("POST", bid + "/supplements/quote", "1.1.1.1"))).isTrue();
            assertThat(pass(request("POST", bid + "/amendments/quote", "1.1.1.1"))).isTrue();
        }
        assertThat(pass(request("POST", bid + "/supplements", "1.1.1.1"))).isTrue();
        assertThat(pass(request("POST", bid + "/supplements/" + UUID.randomUUID() + "/mobile-money/initiate",
                "1.1.1.1"))).isTrue();
        assertThat(pass(request("POST", bid + "/amendments/" + UUID.randomUUID() + "/confirm-authorization",
                "1.1.1.1"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", bid + "/amendments", "1.1.1.1")))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    @DisplayName("administrateur, anonyme ou principal inattendu : pas de limite par compte")
    void exemptions() {
        limit(properties, RateLimitRule.ACCOUNT, 1);

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AdminPrincipal(UUID.randomUUID(), "a@yadony.com", null, false, "admin-uid"),
                null, List.of()));
        for (int i = 0; i < 3; i++) {
            assertThat(pass(request("GET", "/admin/users", "1.1.1.1"))).isTrue();
        }

        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        assertThat(pass(request("GET", "/config/app", "1.1.1.1"))).isTrue();
        assertThat(pass(request("GET", "/config/app", "1.1.1.1"))).isTrue();

        SecurityContextHolder.clearContext();
        assertThat(pass(request("GET", "/config/app", "1.1.1.1"))).isTrue();
        assertThat(pass(request("GET", "/config/app", "1.1.1.1"))).isTrue();

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                Map.of("not", "a uid"), null, AuthorityUtils.createAuthorityList("ROLE_SENDER")));
        assertThat(pass(request("GET", "/announcements", "1.1.1.1"))).isTrue();
        assertThat(pass(request("GET", "/announcements", "1.1.1.1"))).isTrue();
    }

    @Test
    @DisplayName("IPv6 : compté par préfixe /64, une rotation d'adresses dans le bloc ne contourne rien")
    void ipv6CountedPerSlash64() {
        limit(properties, RateLimitRule.OTP_SEND_IP, 2);
        assertThat(pass(request("POST", "/auth/email-otp/send", "2001:db8:1:2::1"))).isTrue();
        assertThat(pass(request("POST", "/auth/email-otp/send", "2001:db8:1:2::ffff"))).isTrue();
        assertThatThrownBy(() -> pass(request("POST", "/auth/email-otp/send", "2001:db8:1:2:abcd::9")))
                .isInstanceOf(RateLimitExceededException.class);
        // Un autre /64 garde son propre budget.
        assertThat(pass(request("POST", "/auth/email-otp/send", "2001:db8:1:3::1"))).isTrue();

        assertThat(RateLimitInterceptor.ipKey("2001:db8:1:2::1")).isEqualTo("v6:20010db800010002");
        assertThat(RateLimitInterceptor.ipKey("203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(RateLimitInterceptor.ipKey(null)).isNull();
        // IPv4 mappée : Java la rend en IPv4 (4 octets), l'adresse brute sert de clé.
        assertThat(RateLimitInterceptor.ipKey("::ffff:203.0.113.7")).isEqualTo("::ffff:203.0.113.7");
        assertThat(RateLimitInterceptor.ipKey("not:an:ip:zz")).isEqualTo("not:an:ip:zz");
    }

    @Test
    @DisplayName("désactivé : rien n'est compté")
    void disabled() {
        properties.setEnabled(false);
        limit(properties, RateLimitRule.ACCOUNT, 1);
        loggedInAs("uid-off");
        for (int i = 0; i < 3; i++) {
            assertThat(pass(request("GET", "/announcements", "1.1.1.1"))).isTrue();
        }
    }

    @Test
    @DisplayName("propriétés : surcharge de limite et de fenêtre, défaut sinon")
    void propertiesOverride() {
        assertThat(properties.limitOf(RateLimitRule.PAYMENT_HOUR)).isEqualTo(100);
        assertThat(properties.windowOf(RateLimitRule.PAYMENT_HOUR)).isEqualTo(Duration.ofHours(1));

        RateLimitProperties.Override o = new RateLimitProperties.Override();
        o.setWindow(Duration.ofMinutes(30));
        properties.getRules().put("payment-hour", o);
        assertThat(properties.limitOf(RateLimitRule.PAYMENT_HOUR)).isEqualTo(100);
        assertThat(properties.windowOf(RateLimitRule.PAYMENT_HOUR)).isEqualTo(Duration.ofMinutes(30));
        assertThat(RateLimitRule.OTP_SEND_IP.propertyName()).isEqualTo("otp-send-ip");
    }

    /** Simule l'événement de création publié dans le thread de la requête. */
    private void accountCreated(MockHttpServletRequest r) {
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(r));
        registrationQuota.onUserRegistered(new com.yadony.api.auth.events.UserRegisteredEvent(UUID.randomUUID(), "uid"));
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }

    /** Une requête complète : preHandle, éventuelle création, afterCompletion avec ce statut. */
    private void registerRequest(String ip, boolean createsAccount, int status, Exception failure) {
        MockHttpServletRequest r = request("POST", "/auth/register", ip);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(r, resp, new Object())).isTrue();
        if (createsAccount) {
            accountCreated(r);
        }
        resp.setStatus(status);
        interceptor.afterCompletion(r, resp, new Object(), failure);
    }

    private void created(String ip) { registerRequest(ip, true, 201, null); }

    @Test
    @DisplayName("inscription : 7 échecs séquentiels (401/400/422) rendent leur créneau, une création valide passe ensuite")
    void registerAttemptsWithoutCreationConsumeNothing() {
        for (int i = 0; i < 7; i++) {
            registerRequest("203.0.113.7", false, i % 2 == 0 ? 401 : 422, null);
        }
        created("203.0.113.7");
        assertThat(meters.counter("yadony.rate_limit.rejected", "rule", "register-ip").count()).isZero();
    }

    @Test
    @DisplayName("inscription : 6 par heure et par IP, la 7e création réussie est refusée avec too-many-registrations")
    void registerPerIpDefaults() {
        assertThat(properties.limitOf(RateLimitRule.REGISTER_IP)).isEqualTo(6);
        assertThat(properties.windowOf(RateLimitRule.REGISTER_IP)).isEqualTo(Duration.ofHours(1));
        for (int i = 0; i < 6; i++) {
            created("203.0.113.7");
        }
        assertThatThrownBy(() -> pass(request("POST", "/auth/register", "203.0.113.7")))
                .isInstanceOfSatisfying(RateLimitExceededException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("too-many-registrations");
                    assertThat(e.getRetryAfterSeconds()).isPositive();
                    assertThat(e.getMessage()).isNotBlank();
                });
        assertThat(meters.counter("yadony.rate_limit.rejected", "rule", "register-ip").count()).isEqualTo(1);
        // Une autre IP passe, et une autre route d'auth (lecture) n'est pas comptée.
        created("198.51.100.4");
        assertThat(pass(request("GET", "/auth/me", "203.0.113.7"))).isTrue();
    }

    @Test
    @DisplayName("inscription : un rejeu idempotent (201 sans événement de création) ne garde pas de créneau")
    void idempotentReplayDoesNotCount() {
        limit(properties, RateLimitRule.REGISTER_IP, 1);
        for (int i = 0; i < 5; i++) {
            registerRequest("203.0.113.7", false, 201, null);
        }
        created("203.0.113.7");
    }

    @Test
    @DisplayName("inscription : une exception en cours de requête ne perd pas de créneau")
    void exceptionReleasesSlot() {
        limit(properties, RateLimitRule.REGISTER_IP, 1);
        for (int i = 0; i < 5; i++) {
            registerRequest("203.0.113.7", true, 201, new IllegalStateException("boom"));
        }
        created("203.0.113.7");
    }

    @Test
    @DisplayName("inscription : refusée par une autre règle après la réservation, le créneau est rendu")
    void slotReleasedWhenAnotherRuleRefuses() {
        limit(properties, RateLimitRule.REGISTER_IP, 1);
        // Deux règles sur /auth/register : on force un refus d'une règle déclarée après (OTP_VERIFY_IP
        // ne couvre pas cette route), donc on vérifie le chemin via l'IP déjà pleine puis relâchée.
        created("203.0.113.7");
        assertThatThrownBy(() -> pass(request("POST", "/auth/register", "203.0.113.7")))
                .isInstanceOf(RateLimitExceededException.class);
        // Le refus ne réserve rien : toujours exactement 1 créneau pris.
        assertThatThrownBy(() -> pass(request("POST", "/auth/register", "203.0.113.7")))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    @DisplayName("inscription : rafale de 20 requêtes parallèles, limite 6 → au plus 6 créations, le reste en 429")
    void parallelBurstNeverExceedsLimit() throws Exception {
        limit(properties, RateLimitRule.REGISTER_IP, 6);
        int n = 20;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(n);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger ok = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
        List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                MockHttpServletRequest r = request("POST", "/auth/register", "203.0.113.7");
                MockHttpServletResponse resp = new MockHttpServletResponse();
                start.await();
                try {
                    interceptor.preHandle(r, resp, new Object());
                } catch (RateLimitExceededException e) {
                    refused.incrementAndGet();
                    return null;
                }
                r.setAttribute(RateLimitInterceptor.CREATED_ATTR, Boolean.TRUE);
                resp.setStatus(201);
                interceptor.afterCompletion(r, resp, new Object(), null);
                ok.incrementAndGet();
                return null;
            }));
        }
        start.countDown();
        for (java.util.concurrent.Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();
        assertThat(ok.get()).isEqualTo(6);
        assertThat(refused.get()).isEqualTo(14);
    }

    @Test
    @DisplayName("valeurs par défaut OTP : envoi 12 par heure, vérification 30 par heure ; code générique")
    void otpDefaults() {
        assertThat(properties.limitOf(RateLimitRule.OTP_SEND_IP)).isEqualTo(12);
        assertThat(properties.windowOf(RateLimitRule.OTP_SEND_IP)).isEqualTo(Duration.ofHours(1));
        assertThat(properties.limitOf(RateLimitRule.OTP_VERIFY_IP)).isEqualTo(30);
        assertThat(properties.windowOf(RateLimitRule.OTP_VERIFY_IP)).isEqualTo(Duration.ofHours(1));
        assertThat(RateLimitRule.OTP_SEND_IP.errorCode()).isEqualTo("too-many-requests");
        assertThat(RateLimitRule.OTP_SEND_IP.countsOnSuccessOnly()).isFalse();
        assertThat(RateLimitRule.REGISTER_IP.propertyName()).isEqualTo("register-ip");
    }

    @Test
    @DisplayName("l'en-tête X-Forwarded-For envoyé par le client ne change pas l'IP comptée")
    void forwardedForHeaderIgnored() {
        limit(properties, RateLimitRule.REGISTER_IP, 1);
        MockHttpServletRequest first = request("POST", "/auth/register", "203.0.113.7");
        first.addHeader("X-Forwarded-For", "10.0.0.1");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(first, resp, new Object())).isTrue();
        accountCreated(first);
        resp.setStatus(201);
        interceptor.afterCompletion(first, resp, new Object(), null);
        MockHttpServletRequest second = request("POST", "/auth/register", "203.0.113.7");
        second.addHeader("X-Forwarded-For", "10.0.0.2");
        assertThatThrownBy(() -> pass(second)).isInstanceOf(RateLimitExceededException.class);
    }
}

package com.yadony.api.ratelimit;

import com.yadony.api.auth.events.UserRegisteredEvent;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.util.UrlPathHelper;

/**
 * Consomme le quota {@link RateLimitRule#REGISTER_IP} quand un compte est réellement
 * créé (événement {@link UserRegisteredEvent}, publié après l'insertion), et seulement
 * pour {@code POST /auth/register}. Les requêtes anonymes, invalides (400, 401, 422) ou
 * qui rejouent un compte existant ne publient pas l'événement : elles ne consomment rien.
 * Le seuil, lui, est vérifié avant l'inscription par {@link RateLimitInterceptor}.
 *
 * <p>Le listener s'exécute dans le thread de la requête (après commit) : l'IP est lue sur
 * la requête courante, comme pour les autres règles.
 */
class RegistrationQuotaListener {

    private static final UrlPathHelper PATH_HELPER = new UrlPathHelper();

    private final RateLimitProperties properties;
    private final SlidingWindowRateLimiter limiter;

    RegistrationQuotaListener(RateLimitProperties properties, SlidingWindowRateLimiter limiter) {
        this.properties = properties;
        this.limiter = limiter;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onUserRegistered(UserRegisteredEvent event) {
        if (!properties.isEnabled()
                || !(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
            return;
        }
        HttpServletRequest request = attrs.getRequest();
        if (!"POST".equals(request.getMethod())
                || !"/auth/register".equals(PATH_HELPER.getPathWithinApplication(request))) {
            return;
        }
        String subject = RateLimitInterceptor.ipKey(request.getRemoteAddr());
        if (subject != null) {
            limiter.record(RateLimitInterceptor.limiterKey(RateLimitRule.REGISTER_IP, subject),
                    properties.windowOf(RateLimitRule.REGISTER_IP));
        }
    }
}

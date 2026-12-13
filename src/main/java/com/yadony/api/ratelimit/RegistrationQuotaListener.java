package com.yadony.api.ratelimit;

import com.yadony.api.auth.events.UserRegisteredEvent;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.util.UrlPathHelper;

/**
 * Signale à {@link RateLimitInterceptor} que {@code POST /auth/register} a réellement créé
 * un compte ({@link UserRegisteredEvent}, publié après l'insertion) : le créneau
 * {@link RateLimitRule#REGISTER_IP} réservé à l'entrée est alors gardé. Sans cet événement
 * (requête anonyme, invalide, rejeu d'un compte existant, exception) l'intercepteur rend le
 * créneau en fin de requête. Aucun comptage ici : une création = exactement un créneau.
 *
 * <p>Le listener s'exécute dans le thread de la requête (après commit).
 */
class RegistrationQuotaListener {

    private static final UrlPathHelper PATH_HELPER = new UrlPathHelper();

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onUserRegistered(UserRegisteredEvent event) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
            return;
        }
        HttpServletRequest request = attrs.getRequest();
        if ("POST".equals(request.getMethod())
                && "/auth/register".equals(PATH_HELPER.getPathWithinApplication(request))) {
            request.setAttribute(RateLimitInterceptor.CREATED_ATTR, Boolean.TRUE);
        }
    }
}

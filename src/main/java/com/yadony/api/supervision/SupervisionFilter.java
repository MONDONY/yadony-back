package com.yadony.api.supervision;

import com.yadony.api.common.RequestCorrelationFilter;
import com.yadony.api.common.supervision.ExchangeTrace;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCalls;
import com.yadony.api.maintenance.MaintenanceFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;

/**
 * Observe chaque requête reçue par le serveur : durée, et réponses 5xx pour la liste des
 * erreurs. Placé juste après {@link RequestCorrelationFilter} pour porter son identifiant.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class SupervisionFilter extends OncePerRequestFilter {

    static final String NOTIFY_PATH = "/internal/messaging/notify";
    private static final String UNMATCHED_ROUTE = "(route inconnue)";

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = path(request);
        // La page qui affiche l'état et les sondes d'infrastructure ne sont pas de l'activité.
        return path.startsWith("/actuator") || path.startsWith(AdminSupervisionController.PATH);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        long start = System.nanoTime();
        boolean thrown = true;
        ExchangeTrace.begin(MDC.get(RequestCorrelationFilter.MDC_KEY), request.getHeader(HttpHeaders.USER_AGENT));
        try {
            filterChain.doFilter(request, response);
            thrown = false;
        } finally {
            // Requête asynchrone (flux) : la réponse n'est pas terminée, son statut ne dit rien.
            if (thrown || !request.isAsyncStarted()) {
                observe(request, response, ServiceCalls.elapsedMs(start), thrown);
            }
            ExchangeTrace.clear();
        }
    }

    private static void observe(HttpServletRequest request, HttpServletResponse response, long ms, boolean thrown) {
        int status = thrown ? HttpServletResponse.SC_INTERNAL_SERVER_ERROR : response.getStatus();
        if (NOTIFY_PATH.equals(path(request))) {
            ServiceCalls.response(ObservedService.MESSAGE_FUNCTION, ms, status);
        }
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String route = pattern == null ? UNMATCHED_ROUTE : pattern.toString();
        boolean maintenance = isMaintenance(response, status);
        if (!maintenance && !isNoise(request)) {
            ExchangeTrace.finish(request.getMethod(), route, status, ms);
        }
        if (status < 500 || maintenance) {
            ServiceCalls.success(ObservedService.SERVER, ms);
            return;
        }
        Object error = request.getAttribute(DispatcherServlet.EXCEPTION_ATTRIBUTE);
        String code = error instanceof Exception e ? e.getClass().getSimpleName() : String.valueOf(status);
        ServiceCalls.serverError(ms, code, MDC.get(RequestCorrelationFilter.MDC_KEY), request.getMethod(),
                route, status);
    }

    /**
     * La console se relit toute seule et un navigateur demande la permission avant chaque appel
     * (OPTIONS) : ces requêtes rempliraient la liste des échanges sans rien apprendre.
     */
    private static boolean isNoise(HttpServletRequest request) {
        return "OPTIONS".equals(request.getMethod())
                || "GET".equals(request.getMethod()) && path(request).startsWith("/admin/");
    }

    /** Maintenance voulue par un administrateur : un 503, mais pas une panne. */
    private static boolean isMaintenance(HttpServletResponse response, int status) {
        return status == HttpServletResponse.SC_SERVICE_UNAVAILABLE
                && MaintenanceFilter.RETRY_AFTER_SECONDS.equals(response.getHeader(HttpHeaders.RETRY_AFTER));
    }

    private static String path(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        return context != null && !context.isEmpty() && uri.startsWith(context)
                ? uri.substring(context.length()) : uri;
    }
}

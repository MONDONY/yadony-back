package com.yadony.api.supervision;

import com.yadony.api.common.RequestCorrelationFilter;
import com.yadony.api.common.supervision.ExchangeKind;
import com.yadony.api.common.supervision.ExchangeOrigin;
import com.yadony.api.common.supervision.ExchangeTrace;
import com.yadony.api.common.supervision.ExchangeView;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCalls;
import com.yadony.api.common.supervision.ServiceError;
import com.yadony.api.maintenance.MaintenanceFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.HandlerMapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SupervisionFilterTest {

    private final SupervisionFilter filter = new SupervisionFilter();

    @BeforeEach
    void setUp() {
        ServiceCalls.reset();
        ExchangeTrace.reset();
    }

    @AfterEach
    void tearDown() {
        ServiceCalls.reset();
        ExchangeTrace.reset();
        MDC.clear();
    }

    private static MockHttpServletRequest request(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1" + path);
        request.setContextPath("/api/v1");
        return request;
    }

    private static FilterChain status(int status) {
        return (req, res) -> ((HttpServletResponse) res).setStatus(status);
    }

    private long serverCalls() {
        return ServiceCalls.health(ObservedService.SERVER).totalCalls();
    }

    @Test
    @DisplayName("un 500 est noté avec le modèle de la route, jamais l'URL appelée")
    void recordsServerError() throws Exception {
        MDC.put(RequestCorrelationFilter.MDC_KEY, "req-1");
        MockHttpServletRequest request = request("/bids/3f0c");
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            req.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/bids/{bidId}");
            req.setAttribute(DispatcherServlet.EXCEPTION_ATTRIBUTE, new IllegalStateException("secret"));
            ((HttpServletResponse) res).setStatus(500);
        });

        ServiceError error = ServiceCalls.recentErrors().get(0);
        assertThat(error.route()).isEqualTo("/bids/{bidId}");
        assertThat(error.code()).isEqualTo("IllegalStateException");
        assertThat(error.requestId()).isEqualTo("req-1");
        assertThat(error.toString()).doesNotContain("secret").doesNotContain("3f0c");
    }

    @Test
    void clientErrorsAreNotServerErrors() throws Exception {
        filter.doFilter(request("/bids/me"), new MockHttpServletResponse(), status(404));
        assertThat(ServiceCalls.recentErrors()).isEmpty();
        assertThat(serverCalls()).isEqualTo(1);
    }

    @Test
    void maintenanceIsNotAnError() throws Exception {
        filter.doFilter(request("/bids/me"), new MockHttpServletResponse(), (req, res) -> {
            ((HttpServletResponse) res).setHeader("Retry-After", MaintenanceFilter.RETRY_AFTER_SECONDS);
            ((HttpServletResponse) res).setStatus(503);
        });
        assertThat(ServiceCalls.recentErrors()).isEmpty();
    }

    @Test
    void exceptionThroughTheChainIsAServerError() {
        assertThatThrownBy(() -> filter.doFilter(request("/x"), new MockHttpServletResponse(), (req, res) -> {
            throw new IllegalStateException();
        })).isInstanceOf(IllegalStateException.class);
        assertThat(ServiceCalls.recentErrors()).singleElement()
                .satisfies(e -> assertThat(e.httpStatus()).isEqualTo(500));
    }

    @Test
    @DisplayName("la page et les sondes d'infrastructure ne sont pas de l'activité")
    void ignoresItself() throws Exception {
        filter.doFilter(request("/actuator/health"), new MockHttpServletResponse(), status(503));
        filter.doFilter(request("/admin/supervision"), new MockHttpServletResponse(), status(200));
        assertThat(serverCalls()).isZero();
    }

    @Test
    void asyncResponsesAreSkipped() throws Exception {
        MockHttpServletRequest request = request("/assistant/chat");
        request.setAsyncSupported(true);
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> req.startAsync());
        assertThat(serverCalls()).isZero();
    }

    @Test
    @DisplayName("l'appel de la fonction Firebase dit si elle marche")
    void observesMessageFunction() throws Exception {
        filter.doFilter(request(SupervisionFilter.NOTIFY_PATH), new MockHttpServletResponse(), status(401));
        assertThat(ServiceCalls.health(ObservedService.MESSAGE_FUNCTION).lastFailureCode()).isEqualTo("401");
    }

    private static FilterChain matched(String pattern, int status) {
        return (req, res) -> {
            req.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, pattern);
            ((HttpServletResponse) res).setStatus(status);
        };
    }

    @Test
    @DisplayName("une requête devient un échange, avec les services qu'elle a traversés")
    void recordsExchange() throws Exception {
        MDC.put(RequestCorrelationFilter.MDC_KEY, "req-1");
        MockHttpServletRequest request = request("/bids/checkout");
        request.setMethod("POST");
        request.addHeader("User-Agent", "Dart/3.9 (dart:io)");
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            ServiceCalls.response(ObservedService.STRIPE, 12, 200);
            matched("/bids/checkout", 402).doFilter(req, res);
        });
        ServiceCalls.success(ObservedService.STRIPE, 5); // hors requête : n'appartient à personne

        ExchangeView exchange = ExchangeTrace.changedSince(0, false).get(0);
        assertThat(exchange.kind()).isEqualTo(ExchangeKind.CARD_PAYMENT);
        assertThat(exchange.origin()).isEqualTo(ExchangeOrigin.SENDER_APP);
        assertThat(exchange.requestId()).isEqualTo("req-1");
        assertThat(exchange.result()).isEqualTo(ExchangeView.Result.REFUSED);
        assertThat(exchange.steps()).singleElement().satisfies(s -> assertThat(s.calls()).isEqualTo(1));
    }

    @Test
    @DisplayName("lectures de la console, OPTIONS et maintenance : pas d'échange")
    void ignoresNoise() throws Exception {
        filter.doFilter(request("/admin/notifications"), new MockHttpServletResponse(), matched("/admin/notifications", 200));
        MockHttpServletRequest options = request("/bids/me");
        options.setMethod("OPTIONS");
        filter.doFilter(options, new MockHttpServletResponse(), status(200));
        filter.doFilter(request("/bids/me"), new MockHttpServletResponse(), (req, res) -> {
            ((HttpServletResponse) res).setHeader("Retry-After", MaintenanceFilter.RETRY_AFTER_SECONDS);
            ((HttpServletResponse) res).setStatus(503);
        });
        assertThat(ExchangeTrace.changedSince(0, true)).isEmpty();

        filter.doFilter(request("/bids/me"), new MockHttpServletResponse(), matched("/bids/me", 200));
        assertThat(ExchangeTrace.changedSince(0, false)).isEmpty();
        assertThat(ExchangeTrace.changedSince(0, true)).hasSize(1);
    }
}

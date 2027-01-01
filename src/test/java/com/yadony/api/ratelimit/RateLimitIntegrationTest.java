package com.yadony.api.ratelimit;

import com.yadony.api.emailotp.EmailOtpService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Bout en bout dans Spring MVC : l'intercepteur est branché, le refus sort en RFC 7807
 * avec {@code Retry-After}, et les webhooks des prestataires y échappent.
 */
@SpringBootTest(properties = {
        "yadony.rate-limit.enabled=true",
        "yadony.rate-limit.rules.otp-send-ip.limit=2",
        "yadony.rate-limit.rules.register-ip.limit=3"})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DisplayName("Rate limit — intégration MockMvc")
class RateLimitIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @MockBean private EmailOtpService emailOtpService;
    @MockBean private com.yadony.api.auth.AuthService authService;
    @Autowired private org.springframework.context.ApplicationEventPublisher eventPublisher;

    private static MockHttpServletRequestBuilder sendOtp(String ip) {
        return post("/auth/email-otp/send")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"user@example.com\"}")
                .with(r -> { r.setRemoteAddr(ip); return r; });
    }

    @Test
    @DisplayName("3e envoi OTP depuis la même IP → 429 too-many-requests, Retry-After et retryAfterSeconds")
    void otpSendLimitedPerIp() throws Exception {
        when(emailOtpService.sendOtp(anyString())).thenReturn(Instant.parse("2026-10-17T20:00:00Z"));

        mockMvc.perform(sendOtp("203.0.113.7")).andExpect(status().isOk());
        mockMvc.perform(sendOtp("203.0.113.7")).andExpect(status().isOk());

        mockMvc.perform(sendOtp("203.0.113.7"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("too-many-requests"))
                .andExpect(jsonPath("$.type").value("https://yadony.app/errors/too-many-requests"))
                .andExpect(jsonPath("$.retryAfterSeconds").isNumber())
                .andExpect(jsonPath("$.detail").isNotEmpty());

        // Une autre IP (autre abonné, autre opérateur) n'est pas touchée.
        mockMvc.perform(sendOtp("198.51.100.4")).andExpect(status().isOk());
    }

    private static MockHttpServletRequestBuilder register(String ip, String forwardedFor, boolean signedIn) {
        MockHttpServletRequestBuilder b = post("/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")
                .with(r -> { r.setRemoteAddr(ip); return r; });
        if (signedIn) {
            b = b.with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                    .authentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                            "uid-" + java.util.UUID.randomUUID(), null,
                            org.springframework.security.core.authority.AuthorityUtils.NO_AUTHORITIES)));
        }
        return forwardedFor == null ? b : b.header("X-Forwarded-For", forwardedFor);
    }

    @Test
    @DisplayName("inscription : requêtes anonymes sans effet sur le quota ; 4e création réussie → 429 too-many-registrations ; autre IP passe")
    void registerLimitedPerIp() throws Exception {
        when(authService.register(anyString(), any(), any())).thenAnswer(inv -> {
            eventPublisher.publishEvent(new com.yadony.api.auth.events.UserRegisteredEvent(
                    java.util.UUID.randomUUID(), inv.getArgument(0)));
            return org.mockito.Mockito.mock(com.yadony.api.auth.dto.UserResponse.class);
        });

        // 5 requêtes anonymes (401) de la même IP : le quota de 3 n'est pas touché.
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(register("203.0.113.9", "10.0.0." + i, false)).andExpect(status().isUnauthorized());
        }
        // 3 créations réussies, X-Forwarded-For du client changeant à chaque fois.
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(register("203.0.113.9", "10.1.0." + i, true)).andExpect(status().isCreated());
        }
        mockMvc.perform(register("203.0.113.9", "10.9.9.9", true))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("too-many-registrations"))
                .andExpect(jsonPath("$.retryAfterSeconds").isNumber())
                .andExpect(jsonPath("$.detail").isNotEmpty());

        mockMvc.perform(register("198.51.100.20", null, true)).andExpect(status().isCreated());
    }

    @Test
    @DisplayName("webhooks et callbacks des prestataires exclus de l'intercepteur")
    void webhooksExcluded() {
        // Un 429 y ferait perdre un événement (Didit ne rejoue pas) : l'exclusion doit
        // survivre à l'ajout d'une règle plus large que celles d'aujourd'hui.
        org.assertj.core.api.Assertions.assertThat(RateLimitConfig.EXCLUDED).contains(
                "/payments/webhook", "/kyc/webhook", "/kyc/webhook/**", "/billing/webhook",
                "/pawapay/callbacks/**", "/admin/sentry-webhook", "/calls/webhook",
                "/notifications/whatsapp/webhook", "/internal/**");
    }
}

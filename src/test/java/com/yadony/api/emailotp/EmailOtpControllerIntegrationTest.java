package com.yadony.api.emailotp;

import com.yadony.api.common.YadonyBusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.emailotp.dto.EmailOtpSendRequest;
import com.yadony.api.emailotp.dto.EmailOtpVerifyRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DisplayName("EmailOtpController — intégration MockMvc")
class EmailOtpControllerIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @MockBean  private EmailOtpService emailOtpService;

    // ─── POST /auth/email-otp/send ────────────────────────────────────────────

    @Test
    @DisplayName("send 200 — retourne expiresAt")
    void send_success() throws Exception {
        Instant expiry = Instant.parse("2026-05-19T10:15:00Z");
        when(emailOtpService.sendOtp("user@example.com")).thenReturn(expiry);

        mockMvc.perform(post("/auth/email-otp/send")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new EmailOtpSendRequest("user@example.com"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expiresAt").value("2026-05-19T10:15:00Z"));
    }

    @Test
    @DisplayName("send 422 — email invalide")
    void send_invalidEmail() throws Exception {
        mockMvc.perform(post("/auth/email-otp/send")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"not-an-email\"}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    @DisplayName("send 429 — rate-limit atteint")
    void send_rateLimitExceeded() throws Exception {
        when(emailOtpService.sendOtp(anyString()))
                .thenThrow(new YadonyBusinessException(
                        HttpStatus.TOO_MANY_REQUESTS, "rate-limit",
                        "Too Many Requests", "Trop de tentatives, réessaie dans 5 min"));

        mockMvc.perform(post("/auth/email-otp/send")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new EmailOtpSendRequest("user@example.com"))))
                .andExpect(status().isTooManyRequests());
    }

    // ─── POST /auth/email-otp/verify ──────────────────────────────────────────

    @Test
    @DisplayName("verify 200 — retourne customToken")
    void verify_success() throws Exception {
        when(emailOtpService.verifyOtp("user@example.com", "123456"))
                .thenReturn("firebase-custom-token");

        mockMvc.perform(post("/auth/email-otp/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(
                        new EmailOtpVerifyRequest("user@example.com", "123456"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customToken").value("firebase-custom-token"));
    }

    @Test
    @DisplayName("verify 400 — code invalide")
    void verify_invalidCode() throws Exception {
        when(emailOtpService.verifyOtp(anyString(), anyString()))
                .thenThrow(new YadonyBusinessException(
                        HttpStatus.BAD_REQUEST, "otp-invalid",
                        "Invalid OTP", "Code invalide"));

        mockMvc.perform(post("/auth/email-otp/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(
                        new EmailOtpVerifyRequest("user@example.com", "000000"))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("verify 429 — trop de tentatives")
    void verify_tooManyAttempts() throws Exception {
        when(emailOtpService.verifyOtp(anyString(), anyString()))
                .thenThrow(new YadonyBusinessException(
                        HttpStatus.TOO_MANY_REQUESTS, "otp-attempts-exceeded",
                        "Too Many Attempts", "Trop de tentatives"));

        mockMvc.perform(post("/auth/email-otp/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(
                        new EmailOtpVerifyRequest("user@example.com", "000000"))))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    @DisplayName("verify 422 — code non numérique")
    void verify_nonNumericCode() throws Exception {
        mockMvc.perform(post("/auth/email-otp/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"user@example.com\",\"code\":\"abcdef\"}"))
                .andExpect(status().isUnprocessableEntity());
    }

    // Resend refuse toute adresse hors ASCII (422 « The email address contains non-ASCII
    // characters »). Faute de contrôle à l'entrée, ce refus remontait en 503 « service
    // indisponible, réessayez » : l'utilisateur réessayait sans fin une adresse qui ne
    // passerait jamais (Sentry YADONY-BACK-PROD-1F et YADONY-FLUTTER-PROD-2G).
    @Test
    @DisplayName("send 422 — adresse avec accent : refusée avant tout envoi, message explicite")
    void send_nonAsciiEmail() throws Exception {
        mockMvc.perform(post("/auth/email-otp/send")
                .header("Accept-Language", "fr")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new EmailOtpSendRequest("prénom.nom@gmail.com"))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations.email")
                        .value("L'adresse email ne doit contenir ni accent ni caractère spécial"));

        verify(emailOtpService, never()).sendOtp(anyString());
    }

    @Test
    @DisplayName("send 422 — domaine avec accent, message en anglais")
    void send_nonAsciiDomain_english() throws Exception {
        mockMvc.perform(post("/auth/email-otp/send")
                .header("Accept-Language", "en")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new EmailOtpSendRequest("awa@société.fr"))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations.email")
                        .value("The email address cannot contain accents or special characters"));
    }

    @Test
    @DisplayName("verify 422 — adresse avec accent")
    void verify_nonAsciiEmail() throws Exception {
        mockMvc.perform(post("/auth/email-otp/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(
                        new EmailOtpVerifyRequest("prénom.nom@gmail.com", "123456"))))
                .andExpect(status().isUnprocessableEntity());

        verify(emailOtpService, never()).verifyOtp(anyString(), anyString());
    }

    @Test
    @DisplayName("send 422 — email absent (body vide)")
    void send_missingEmail() throws Exception {
        mockMvc.perform(post("/auth/email-otp/send")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
                .andExpect(status().isUnprocessableEntity());
    }
}

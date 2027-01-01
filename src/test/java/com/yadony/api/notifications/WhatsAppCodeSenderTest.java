package com.yadony.api.notifications;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.config.PlatformSettingsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@DisplayName("WhatsAppCodeSender")
class WhatsAppCodeSenderTest {

    private static final String PHONE = "+2250700000000";
    private static final String CODE = "482913";
    private static final String URL = "https://graph.facebook.com/v27.0/1234567890/messages";
    private static final String ACCEPTED = "{\"messaging_product\":\"whatsapp\",\"messages\":[{\"id\":\"wamid.ABC\"}]}";

    private final RestTemplate restTemplate = new RestTemplate();
    private final MockRestServiceServer meta = MockRestServiceServer.createServer(restTemplate);
    private final PlatformSettingsService settings = mock(PlatformSettingsService.class);
    private final WhatsAppCodeSender sender = sender("jeton-meta", "1234567890");
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private WhatsAppCodeSender sender(String token, String phoneNumberId) {
        return new WhatsAppCodeSender(restTemplate, settings, new ObjectMapper(), token, phoneNumberId,
                "yadony_code_connexion", "v27.0");
    }

    @BeforeEach
    void setUp() {
        when(settings.whatsappOtpCallingCode(anyString())).thenReturn(Optional.empty());
        when(settings.whatsappOtpCallingCode(PHONE)).thenReturn(Optional.of("225"));
        logs.start();
        ((Logger) LoggerFactory.getLogger(WhatsAppCodeSender.class)).addAppender(logs);
    }

    @AfterEach
    void nothingSecretInLogs() {
        ((Logger) LoggerFactory.getLogger(WhatsAppCodeSender.class)).detachAppender(logs);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(m -> m.contains(CODE) || m.contains("0700000000") || m.contains("jeton-meta"));
    }

    @Test
    @DisplayName("route : un pays de la liste passe par WhatsApp, les autres non")
    void handles_onlyConfiguredCountries() {
        assertThat(sender.handles(PHONE)).isTrue();
        assertThat(sender.handles("+33612345678")).isFalse();
        assertThat(sender.handles(null)).isFalse();
    }

    @Test
    @DisplayName("sans jeton ou sans numéro d'envoi, rien ne passe par WhatsApp")
    void handles_nothingWithoutKeys() {
        assertThat(sender("", "1234567890").handles(PHONE)).isFalse();
        assertThat(sender("jeton-meta", " ").handles(PHONE)).isFalse();
        assertThat(sender(null, null).isConfigured()).isFalse();
    }

    @ParameterizedTest
    @CsvSource(value = {"en,en", "fr,fr", "de,fr", "null,fr"}, nullValues = "null")
    @DisplayName("envoi : modèle dans la langue, code dans le corps et le bouton, identifiant rendu")
    void send_postsTemplate(String language, String expected) {
        meta.expect(requestTo(URL)).andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer jeton-meta"))
                .andExpect(request -> {
                    JsonNode body = new ObjectMapper().readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                    assertThat(body.at("/messaging_product").asText()).isEqualTo("whatsapp");
                    assertThat(body.at("/to").asText()).isEqualTo(PHONE);
                    assertThat(body.at("/type").asText()).isEqualTo("template");
                    assertThat(body.at("/template/name").asText()).isEqualTo("yadony_code_connexion");
                    assertThat(body.at("/template/language/code").asText()).isEqualTo(expected);
                    assertThat(body.at("/template/components/0/type").asText()).isEqualTo("body");
                    assertThat(body.at("/template/components/0/parameters/0/text").asText()).isEqualTo(CODE);
                    assertThat(body.at("/template/components/1/type").asText()).isEqualTo("button");
                    assertThat(body.at("/template/components/1/sub_type").asText()).isEqualTo("url");
                    assertThat(body.at("/template/components/1/index").asText()).isEqualTo("0");
                    assertThat(body.at("/template/components/1/parameters/0/text").asText()).isEqualTo(CODE);
                })
                .andRespond(withSuccess(ACCEPTED, MediaType.APPLICATION_JSON));

        assertThat(sender.send(PHONE, CODE, language)).isEqualTo("wamid.ABC");
        meta.verify();
    }

    @Test
    @DisplayName("modèle et version définis mais vides (variable GitHub absente) : valeurs par défaut")
    void send_blankOptionalVariables() {
        meta.expect(requestTo(URL)).andExpect(request -> assertThat(((MockClientHttpRequest) request).getBodyAsString())
                .contains("yadony_code_connexion")).andRespond(withSuccess(ACCEPTED, MediaType.APPLICATION_JSON));

        new WhatsAppCodeSender(restTemplate, settings, new ObjectMapper(), "jeton-meta", "1234567890", "", " ")
                .send(PHONE, CODE, "fr");
        meta.verify();
    }

    @Test
    @DisplayName("numéro sans WhatsApp (131026) : erreur propre au numéro")
    void send_recipientWithoutWhatsApp() {
        meta.expect(anything()).andRespond(withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON).body("{\"error\":{\"code\":131026}}"));

        assertThatThrownBy(() -> sender.send(PHONE, CODE, "fr")).isInstanceOf(WhatsAppRecipientException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {190, 131042, 132001, 130429})
    @DisplayName("jeton expiré, paiement, modèle ou débit : panne, avec le code Meta, journalisée en erreur")
    void send_accountErrors(int code) {
        meta.expect(anything()).andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":{\"message\":\"refus pour " + PHONE + "\",\"code\":" + code + "}}"));

        assertThatThrownBy(() -> sender.send(PHONE, CODE, "fr"))
                .isInstanceOfSatisfying(WhatsAppDeliveryException.class,
                        e -> assertThat(e.getMessage()).contains(String.valueOf(code)).doesNotContain("0700000000"));
        assertThat(logs.list).anyMatch(l -> l.getLevel() == ch.qos.logback.classic.Level.ERROR);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<html>", "", "{\"error\":{}}"})
    @DisplayName("5xx ou corps illisible : panne")
    void send_unreadableError(String body) {
        meta.expect(anything()).andRespond(withStatus(HttpStatus.BAD_GATEWAY).body(body));

        assertThatThrownBy(() -> sender.send(PHONE, CODE, "fr")).isInstanceOf(WhatsAppDeliveryException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"messages\":[]}", "{\"messages\":[{\"id\":\"\"}]}"})
    @DisplayName("réponse 200 sans identifiant : panne, jamais un « code envoyé » sans preuve")
    void send_missingMessageId(String body) {
        meta.expect(anything()).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> sender.send(PHONE, CODE, "fr")).isInstanceOf(WhatsAppDeliveryException.class);
    }

    @Test
    @DisplayName("délai dépassé : panne")
    void send_timeout() {
        meta.expect(anything()).andRespond(request -> {
            throw (IOException) new SocketTimeoutException("lent");
        });

        assertThatThrownBy(() -> sender.send(PHONE, CODE, "fr")).isInstanceOf(WhatsAppDeliveryException.class);
    }
}

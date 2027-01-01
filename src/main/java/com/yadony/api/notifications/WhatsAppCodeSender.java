package com.yadony.api.notifications;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.config.PlatformSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Map;

/**
 * Codes de connexion par WhatsApp (API Cloud de Meta, sans intermédiaire), pour les pays réglés dans
 * le back-office ({@code whatsapp_otp_country_codes}).
 *
 * <p>Les SMS vers l'Afrique sont chers et n'arrivent pas toujours. Meta ne facture que les messages
 * livrés et prévient de leur sort (voir {@link WhatsAppWebhookController}). Yadony garde la fabrication
 * et le contrôle du code : seul le transport change.
 *
 * <p>Sans clés ou sans pays, {@link #handles} rend faux et rien ne change. Ni le code, ni la requête,
 * ni le jeton, ni le numéro ne sont journalisés.
 */
@Service
public class WhatsAppCodeSender {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppCodeSender.class);

    /** « Unable to deliver message » : le numéro n'a pas WhatsApp. */
    static final int RECIPIENT_NOT_ON_WHATSAPP = 131026;

    private final RestTemplate restTemplate;
    private final PlatformSettingsService settings;
    private final ObjectMapper objectMapper;
    private final String accessToken;
    private final String phoneNumberId;
    private final String template;
    private final String graphVersion;

    public WhatsAppCodeSender(RestTemplate restTemplate, PlatformSettingsService settings, ObjectMapper objectMapper,
                              @Value("${app.whatsapp.access-token:}") String accessToken,
                              @Value("${app.whatsapp.phone-number-id:}") String phoneNumberId,
                              @Value("${app.whatsapp.otp-template:yadony_code_connexion}") String template,
                              @Value("${app.whatsapp.graph-version:v27.0}") String graphVersion) {
        this.restTemplate = restTemplate;
        this.settings = settings;
        this.objectMapper = objectMapper;
        this.accessToken = accessToken;
        this.phoneNumberId = phoneNumberId;
        // Une variable GitHub absente écrit « WHATSAPP_OTP_TEMPLATE= » : définie mais vide, elle
        // écrase le défaut de application.yml.
        this.template = notBlank(template) ? template : "yadony_code_connexion";
        this.graphVersion = notBlank(graphVersion) ? graphVersion : "v27.0";
    }

    public boolean isConfigured() {
        return notBlank(accessToken) && notBlank(phoneNumberId);
    }

    /** Vrai si le code de ce numéro E.164 part par WhatsApp. Lu à chaque envoi. */
    public boolean handles(String phoneNumber) {
        return isConfigured() && phoneNumber != null && settings.whatsappOtpCallingCode(phoneNumber).isPresent();
    }

    /**
     * Demande à Meta d'envoyer ce code.
     *
     * @param language {@code en} pour le modèle anglais, français sinon
     * @return identifiant du message ({@code wamid…}), que Meta reprend dans ses avis de livraison
     * @throws WhatsAppRecipientException si le numéro n'a pas WhatsApp
     * @throws WhatsAppDeliveryException pour toute autre raison
     */
    public String send(String phoneNumber, String code, String language) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(accessToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        String failure;
        try {
            JsonNode response = restTemplate.postForObject(
                    "https://graph.facebook.com/" + graphVersion + "/" + phoneNumberId + "/messages",
                    new HttpEntity<>(message(phoneNumber, code, language), headers), JsonNode.class);
            String messageId = response == null ? "" : response.at("/messages/0/id").asText();
            if (!messageId.isBlank()) {
                log.info("[WhatsApp] Code accepté par Meta");
                return messageId;
            }
            failure = "réponse sans identifiant";
        } catch (RestClientResponseException e) {
            int errorCode = metaErrorCode(e.getResponseBodyAsString());
            if (errorCode == RECIPIENT_NOT_ON_WHATSAPP) {
                log.info("[WhatsApp] Destinataire sans WhatsApp (code {})", errorCode);
                throw new WhatsAppRecipientException(errorCode);
            }
            failure = "HTTP " + e.getStatusCode().value() + ", code " + errorCode;
        } catch (RuntimeException e) {
            // Nom de l'exception seulement : son message peut reprendre l'adresse appelée.
            failure = e.getClass().getSimpleName();
        }
        log.error("[WhatsApp] Code non envoyé : {}", failure);
        throw new WhatsAppDeliveryException(failure);
    }

    /** Modèle « authentification » de Meta : le code figure dans le texte et dans le bouton « Copier ». */
    private Map<String, Object> message(String phoneNumber, String code, String language) {
        List<Map<String, String>> codeParameter = List.of(Map.of("type", "text", "text", code));
        return Map.of(
                "messaging_product", "whatsapp",
                "recipient_type", "individual",
                "to", phoneNumber,
                "type", "template",
                "template", Map.of(
                        "name", template,
                        "language", Map.of("code", "en".equals(language) ? "en" : "fr"),
                        "components", List.of(
                                Map.of("type", "body", "parameters", codeParameter),
                                Map.of("type", "button", "sub_type", "url", "index", "0",
                                        "parameters", codeParameter))));
    }

    /** {@code error.code} du corps, seul repère fiable selon Meta ; 0 si le corps est illisible. */
    private int metaErrorCode(String body) {
        try {
            JsonNode json = objectMapper.readTree(body);
            return json == null ? 0 : json.at("/error/code").asInt();
        } catch (JsonProcessingException e) {
            return 0;
        }
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}

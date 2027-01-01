package com.yadony.api.notifications;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = {
        "app.whatsapp.app-secret=" + WhatsAppWebhookVerifierTest.SECRET,
        "app.whatsapp.webhook-verify-token=" + WhatsAppWebhookVerifierTest.TOKEN,
        "app.whatsapp.phone-number-id=1234567890"})
@DisplayName("Webhook WhatsApp (avis de livraison Meta)")
class WhatsAppWebhookControllerIntegrationTest {

    private static final String PATH = "/notifications/whatsapp/webhook";

    @Autowired MockMvc mockMvc;
    @Autowired ApplicationEvents events;

    private static byte[] notice(String phoneNumberId, String value) {
        return ("""
                {"object":"whatsapp_business_account","entry":[{"id":"1","changes":[{"field":"messages","value":
                {"messaging_product":"whatsapp","metadata":{"phone_number_id":"%s"},%s}}]}]}""")
                .formatted(phoneNumberId, value).getBytes(StandardCharsets.UTF_8);
    }

    private List<WhatsAppMessageStatusEvent> published() {
        return events.stream(WhatsAppMessageStatusEvent.class).toList();
    }

    private void postSigned(byte[] body) throws Exception {
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Hub-Signature-256", WhatsAppWebhookVerifierTest.sign(body))).andExpect(status().isOk());
    }

    @Test
    @DisplayName("GET : le bon jeton reçoit le défi en texte brut")
    void subscribe_echoesChallenge() throws Exception {
        mockMvc.perform(get(PATH).param("hub.mode", "subscribe")
                        .param("hub.verify_token", WhatsAppWebhookVerifierTest.TOKEN).param("hub.challenge", "1158201444"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andExpect(content().string("1158201444"));
    }

    @Test
    @DisplayName("GET : mauvais jeton, sans jeton ou autre mode → 403")
    void subscribe_refused() throws Exception {
        mockMvc.perform(get(PATH).param("hub.mode", "subscribe").param("hub.verify_token", "faux")
                .param("hub.challenge", "1")).andExpect(status().isForbidden());
        mockMvc.perform(get(PATH)).andExpect(status().isForbidden());
        mockMvc.perform(get(PATH).param("hub.mode", "autre")
                .param("hub.verify_token", WhatsAppWebhookVerifierTest.TOKEN).param("hub.challenge", "1"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("POST signé : un événement par avis, avec le code d'erreur")
    void signed_publishesEachStatus() throws Exception {
        postSigned(notice("1234567890", """
                "statuses":[{"id":"wamid.1","status":"delivered","recipient_id":"2250700000000"},
                {"id":"wamid.2","status":"failed","errors":[{"code":131026,"title":"x"}]},
                {"id":"wamid.3","status":"failed","errors":[{"code":131042}]},{"status":"sent"}]"""));

        assertThat(published()).containsExactly(
                new WhatsAppMessageStatusEvent("wamid.1", "delivered", null),
                new WhatsAppMessageStatusEvent("wamid.2", "failed", 131026),
                new WhatsAppMessageStatusEvent("wamid.3", "failed", 131042));
    }

    @Test
    @DisplayName("POST signé sans avis, d'un autre numéro ou illisible → 200, aucun événement")
    void signed_nothingForUs() throws Exception {
        postSigned(notice("1234567890", "\"messages\":[{\"id\":\"wamid.9\",\"type\":\"text\"}]"));
        postSigned(notice("999", "\"statuses\":[{\"id\":\"wamid.1\",\"status\":\"sent\"}]"));
        postSigned("pas du json".getBytes(StandardCharsets.UTF_8));

        assertThat(published()).isEmpty();
    }

    @Test
    @DisplayName("POST sans signature, faux ou vide → 401, aucun événement")
    void unsigned_refused() throws Exception {
        byte[] body = notice("1234567890", "\"statuses\":[{\"id\":\"wamid.1\",\"status\":\"sent\"}]");
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Hub-Signature-256", "sha256=00")).andExpect(status().isUnauthorized());
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)).andExpect(status().isUnauthorized());

        assertThat(published()).isEmpty();
    }
}

package com.yadony.api.config;

import com.google.firebase.auth.FirebaseAuth;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Lot D — le {@code ConfigController} public est consomme EN PRODUCTION par l'application
 * mobile deja installee chez les utilisateurs. Ce lot change sa SOURCE de donnees (la table
 * {@code platform_settings} au lieu des properties), jamais la FORME de ses reponses.
 *
 * <p>Ces tests verrouillent donc deux choses distinctes :
 * <ol>
 *   <li>la forme exacte du JSON de chacune des quatre routes — elle doit rester rouge si
 *       quelqu'un renomme un champ ou change son type, car une application deja deployee
 *       ne peut pas etre mise a jour a la demande ;</li>
 *   <li>le fait que ces routes suivent desormais reellement la table : une modification
 *       administrateur doit etre visible immediatement, sans redeploiement.</li>
 * </ol>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ConfigControllerPlatformSettingsIT {

    @Autowired private MockMvc mockMvc;
    @Autowired private PlatformSettingsService settings;
    @MockBean private FirebaseAuth firebaseAuth;

    @Test
    void commissionRateKeepsItsResponseShape() throws Exception {
        mockMvc.perform(get("/config/commission-rate"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rate").isNumber());
    }

    /** Sans grille en vigueur, la route renvoie exactement {@code commission_rate}, comme avant les paliers. */
    @Test
    void commissionRate_noGrid_unchanged() throws Exception {
        mockMvc.perform(get("/config/commission-rate"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rate").value(settings.commissionRate().doubleValue()));
    }

    @Test
    void urgencyThresholdKeepsItsResponseShape() throws Exception {
        // Le seuil est exprime en JOURS : un renommage en heures multiplierait la valeur
        // par 24 chez tous les clients deja installes.
        mockMvc.perform(get("/config/urgency-threshold"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.thresholdDays").isNumber());
    }

    @Test
    void reimbursementCapKeepsItsResponseShape() throws Exception {
        mockMvc.perform(get("/config/reimbursement-cap"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.maxAmountEur").isNumber());
    }

    @Test
    void smsEnabledKeepsItsResponseShape() throws Exception {
        mockMvc.perform(get("/config/sms-enabled"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").isBoolean());
    }

    @Test
    void remoteConfigRefreshIsPublicWithExactShape() throws Exception {
        mockMvc.perform(get("/config/remote-config-refresh"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minutes").isNumber())
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void remoteConfigRefreshFollowsTheTableToo() throws Exception {
        int before = settings.remoteConfigFetchMinutes();
        int changed = before == 15 ? 30 : 15;

        settings.update(Map.of(PlatformSettingKey.REMOTE_CONFIG_FETCH_MINUTES, String.valueOf(changed)),
                UUID.randomUUID());
        try {
            mockMvc.perform(get("/config/remote-config-refresh"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.minutes").value(changed));
        } finally {
            settings.update(Map.of(PlatformSettingKey.REMOTE_CONFIG_FETCH_MINUTES, String.valueOf(before)),
                    UUID.randomUUID());
        }
        assertThat(settings.remoteConfigFetchMinutes()).isEqualTo(before);
    }

    @Test
    void adminChangeIsVisibleImmediatelyOnThePublicEndpoint() throws Exception {
        BigDecimal before = settings.commissionRate();
        BigDecimal changed = before.add(new BigDecimal("0.01"));

        settings.update(Map.of(PlatformSettingKey.COMMISSION_RATE, changed.toPlainString()),
                UUID.randomUUID());
        try {
            mockMvc.perform(get("/config/commission-rate"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.rate").value(changed.doubleValue()));
        } finally {
            settings.update(Map.of(PlatformSettingKey.COMMISSION_RATE, before.toPlainString()),
                    UUID.randomUUID());
        }
    }

    @Test
    void urgencyThresholdFollowsTheTableToo() throws Exception {
        int before = settings.urgencyThresholdDays();
        int changed = before + 1;

        settings.update(Map.of(PlatformSettingKey.URGENCY_THRESHOLD_DAYS, String.valueOf(changed)),
                UUID.randomUUID());
        try {
            mockMvc.perform(get("/config/urgency-threshold"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.thresholdDays").value(changed));
        } finally {
            settings.update(Map.of(PlatformSettingKey.URGENCY_THRESHOLD_DAYS, String.valueOf(before)),
                    UUID.randomUUID());
        }
    }

    @Test
    void smsEnabledFollowsTheTableToo() throws Exception {
        boolean before = settings.smsEnabled();

        settings.update(Map.of(PlatformSettingKey.SMS_ENABLED, String.valueOf(!before)),
                UUID.randomUUID());
        try {
            mockMvc.perform(get("/config/sms-enabled"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.enabled").value(!before));
        } finally {
            settings.update(Map.of(PlatformSettingKey.SMS_ENABLED, String.valueOf(before)),
                    UUID.randomUUID());
        }

        assertThat(settings.smsEnabled()).isEqualTo(before);
    }

    @Test
    void proEnabledFollowsTheTableToo() throws Exception {
        boolean before = settings.proEnabled();

        settings.update(Map.of(PlatformSettingKey.PRO_ENABLED, String.valueOf(!before)),
                UUID.randomUUID());
        try {
            // C'est la promesse faite au produit : ouvrir l'offre PRO depuis le back-office
            // doit suffire, sans redeploiement ni nouvelle version de l'application.
            mockMvc.perform(get("/config/pro-enabled"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.enabled").value(!before));
        } finally {
            settings.update(Map.of(PlatformSettingKey.PRO_ENABLED, String.valueOf(before)),
                    UUID.randomUUID());
        }

        assertThat(settings.proEnabled()).isEqualTo(before);
    }

    /** Billets d'avion : éteints par défaut, allumés depuis le back-office sans redéploiement. */
    @Test
    void flightsEnabled_isOffByDefault_andFollowsTheBackOffice() throws Exception {
        mockMvc.perform(get("/config/flights-enabled"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));

        settings.update(Map.of(PlatformSettingKey.FLIGHTS_ENABLED, "true"), UUID.randomUUID());
        try {
            mockMvc.perform(get("/config/flights-enabled"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.enabled").value(true));
        } finally {
            settings.update(Map.of(PlatformSettingKey.FLIGHTS_ENABLED, "false"), UUID.randomUUID());
        }
        assertThat(settings.flightsEnabled()).isFalse();
    }

    /** Colis d'une ville voisine : éteint par défaut, allumé depuis le back-office. */
    @Test
    void nearbyPackageMatch_isOffByDefault_andFollowsTheBackOffice() {
        assertThat(settings.nearbyPackageMatchEnabled()).isFalse();

        settings.update(Map.of(PlatformSettingKey.NEARBY_PACKAGE_MATCH_ENABLED, "TRUE"), UUID.randomUUID());
        try {
            assertThat(settings.nearbyPackageMatchEnabled()).isTrue();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> settings.update(
                    Map.of(PlatformSettingKey.NEARBY_PACKAGE_MATCH_ENABLED, "oui"), UUID.randomUUID()))
                    .hasMessageContaining("attend true ou false");
        } finally {
            settings.update(Map.of(PlatformSettingKey.NEARBY_PACKAGE_MATCH_ENABLED, "false"), UUID.randomUUID());
        }
        assertThat(settings.nearbyPackageMatchEnabled()).isFalse();
    }

    /** Partage de numéro dans le chat : éteint par défaut, allumé depuis le back-office. */
    @Test
    void chatPhoneSharing_isOffByDefault_andFollowsTheBackOffice() throws Exception {
        mockMvc.perform(get("/config/chat-phone-sharing"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));

        settings.update(Map.of(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "true"), UUID.randomUUID());
        try {
            mockMvc.perform(get("/config/chat-phone-sharing"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.enabled").value(true));
        } finally {
            settings.update(Map.of(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "false"), UUID.randomUUID());
        }
        assertThat(settings.chatPhoneSharingEnabled()).isFalse();
    }

    @Test
    void chatPhoneSharing_rejectsNonBooleanValue() {
        org.junit.jupiter.api.Assertions.assertThrows(
                com.yadony.api.common.YadonyBusinessException.class,
                () -> settings.update(Map.of(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "oui"),
                        UUID.randomUUID()));
    }

    /** Modes de transport : route et bateau éteints par défaut, forme exacte {road, boat}. */
    @Test
    void transportModes_defaultsToBothDisabled() throws Exception {
        mockMvc.perform(get("/config/transport-modes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.road").value(false))
                .andExpect(jsonPath("$.boat").value(false))
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void transportModes_reflectsPlatformSettings() throws Exception {
        settings.update(Map.of(PlatformSettingKey.TRANSPORT_BOAT_ENABLED, "true"), UUID.randomUUID());
        try {
            mockMvc.perform(get("/config/transport-modes"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.road").value(false))
                    .andExpect(jsonPath("$.boat").value(true));
            assertThat(settings.transportBoatEnabled()).isTrue();
            assertThat(settings.transportRoadEnabled()).isFalse();
        } finally {
            settings.update(Map.of(PlatformSettingKey.TRANSPORT_BOAT_ENABLED, "false"), UUID.randomUUID());
        }

        settings.update(Map.of(PlatformSettingKey.TRANSPORT_ROAD_ENABLED, "true"), UUID.randomUUID());
        try {
            mockMvc.perform(get("/config/transport-modes"))
                    .andExpect(jsonPath("$.road").value(true))
                    .andExpect(jsonPath("$.boat").value(false));
        } finally {
            settings.update(Map.of(PlatformSettingKey.TRANSPORT_ROAD_ENABLED, "false"), UUID.randomUUID());
        }
        assertThat(settings.transportRoadEnabled()).isFalse();
    }
    /** Contact du support : sans numéro réglé, la clé est absente (Jackson omet les null) : l'app masque la carte. */
    @Test
    void supportContact_defaultsToNoNumber() throws Exception {
        mockMvc.perform(get("/config/support-contact"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.whatsappNumber").doesNotExist())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void supportContact_reflectsPlatformSettings() throws Exception {
        settings.update(Map.of(PlatformSettingKey.SUPPORT_WHATSAPP_NUMBER, "+33 6 12 34 56 78"), UUID.randomUUID());
        try {
            mockMvc.perform(get("/config/support-contact"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.whatsappNumber").value("+33612345678"));
        } finally {
            settings.update(Map.of(PlatformSettingKey.SUPPORT_WHATSAPP_NUMBER, ""), UUID.randomUUID());
        }
        mockMvc.perform(get("/config/support-contact"))
                .andExpect(jsonPath("$.whatsappNumber").doesNotExist());
    }
}

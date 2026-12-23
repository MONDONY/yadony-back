package com.yadony.api.shopping;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /config/shopping-enabled} : public (sans authentification), éteint par défaut, avec les réglages que l'app
 * affiche (délai minimal avant le départ, report maximal, délai de retrait d'un carton) et l'interrupteur des espèces à
 * la livraison ({@code cashAllowed}, lot 4).
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ShoppingConfigControllerTest {

    @Autowired MockMvc mockMvc;

    @Test
    void enabledFlagIsServed_offByDefault() throws Exception {
        mockMvc.perform(get("/config/shopping-enabled"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.length()").value(6));
    }

    /**
     * Lot 4 : l'app ne propose « Espèces à la livraison » que si le back l'annonce (absent = faux côté app). Fermé par
     * défaut : un déploiement sans {@code YADONY_SHOPPING_CASH_ALLOWED} ne montre jamais les espèces.
     */
    @Test
    void cashAllowedIsServed_offByDefault() throws Exception {
        mockMvc.perform(get("/config/shopping-enabled"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cashAllowed").value(false));
    }

    /** Logos retirés par défaut : un déploiement sans la variable n'en montre aucun. */
    @Test
    void logosEnabledIsServed_offByDefault() throws Exception {
        mockMvc.perform(get("/config/shopping-enabled"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.logosEnabled").value(false));
    }

    /** L'app lit les réglages pour ses textes et son choix de date : jamais de valeur en dur côté client. */
    @Test
    void settingsAreServedWithTheFlag() throws Exception {
        mockMvc.perform(get("/config/shopping-enabled"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minDaysBeforeDeparture").value(2))
                .andExpect(jsonPath("$.deferralMaxDays").value(60))
                .andExpect(jsonPath("$.strayPickupDays").value(30));
    }

    @Nested
    @TestPropertySource(properties = {"yadony.shopping.enabled=true", "yadony.shopping.cash-allowed=true",
            "yadony.shopping.logos-enabled=true"})
    class Enabled {

        // MockMvc propre au contexte de la classe imbriquée (celui de la classe englobante a le drapeau éteint).
        @Autowired MockMvc enabledMockMvc;

        @Test
        void enabledFlagIsServed_whenPropertyIsTrue() throws Exception {
            enabledMockMvc.perform(get("/config/shopping-enabled"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.enabled").value(true))
                    .andExpect(jsonPath("$.strayPickupDays").value(30));
        }

        @Test
        void cashAllowedIsServed_whenPropertyIsTrue() throws Exception {
            enabledMockMvc.perform(get("/config/shopping-enabled"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.cashAllowed").value(true));
        }

        @Test
        void logosEnabledIsServed_whenPropertyIsTrue() throws Exception {
            enabledMockMvc.perform(get("/config/shopping-enabled"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.logosEnabled").value(true));
        }
    }
}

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

/** {@code GET /config/shopping-enabled} : public (sans authentification), éteint par défaut. */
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
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Nested
    @TestPropertySource(properties = "yadony.shopping.enabled=true")
    class Enabled {

        // MockMvc propre au contexte de la classe imbriquée (celui de la classe englobante a le drapeau éteint).
        @Autowired MockMvc enabledMockMvc;

        @Test
        void enabledFlagIsServed_whenPropertyIsTrue() throws Exception {
            enabledMockMvc.perform(get("/config/shopping-enabled"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.enabled").value(true));
        }
    }
}

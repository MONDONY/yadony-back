package com.yadony.api.shopping;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /config/shopping-merchants} : public (anonyme et invité), servi drapeau éteint, JSON sans champ nul, boutiques
 * inactives omises. Un catalogue de test remplace le vrai fichier pour fixer le contenu exact.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "yadony.shopping.enabled=false")
class ShoppingMerchantsControllerTest {

    @TestConfiguration
    static class FixedCatalog {
        @Bean
        @Primary
        ShoppingMerchantCatalog fixedCatalog() {
            return ShoppingMerchantCatalog.parse("fixe.yml", """
                    merchants:
                      - code: zara
                        name: Zara
                        startUrl: https://www.zara.com/fr/
                        categories: [fashion]
                        deliveryDaysMin: 3
                        deliveryDaysMax: 7
                        deliveryCountry: FR
                        order: 3
                      - code: nu
                        name: Sans delai
                        startUrl: https://www.nu.fr/
                        categories: [home, other]
                        deliveryCountry: FR
                        order: 1
                      - code: ferme
                        name: Fermee
                        startUrl: https://www.ferme.fr/
                        categories: [fashion]
                        deliveryCountry: FR
                        order: 2
                        active: false
                      - code: temu
                        name: Temu
                        startUrl: https://www.temu.com/fr
                        categories: [home, fashion, electronics, other]
                        deliveryDaysMin: 10
                        deliveryDaysMax: 25
                        deliveryCountry: FR
                        order: 7
                    """);
        }
    }

    @Autowired MockMvc mockMvc;
    @Autowired ShoppingMerchantCatalog catalog;

    @Test
    void anonymous_gets200_flagOffIncluded() throws Exception {
        mockMvc.perform(get("/config/shopping-merchants"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchants.length()").value(3));
    }

    @Test
    void guest_gets200() throws Exception {
        UsernamePasswordAuthenticationToken guest = new UsernamePasswordAuthenticationToken(
                "uid-invite-001", null, List.of(new SimpleGrantedAuthority("ROLE_GUEST")));

        mockMvc.perform(get("/config/shopping-merchants").with(authentication(guest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchants[0].code").value("nu"));
    }

    @Test
    void exactJson_sortedByOrder_nullsAbsent_inactiveOmitted() throws Exception {
        mockMvc.perform(get("/config/shopping-merchants"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"merchants":[
                          {"code":"nu","name":"Sans delai","startUrl":"https://www.nu.fr/",
                           "categories":["home","other"],"deliveryCountry":"FR","order":1},
                          {"code":"zara","name":"Zara","startUrl":"https://www.zara.com/fr/",
                           "categories":["fashion"],"deliveryDaysMin":3,"deliveryDaysMax":7,"slowDelivery":false,
                           "deliveryCountry":"FR","deliveryDays":7,"order":3},
                          {"code":"temu","name":"Temu","startUrl":"https://www.temu.com/fr",
                           "categories":["home","fashion","electronics","other"],"deliveryDaysMin":10,
                           "deliveryDaysMax":25,"slowDelivery":true,"deliveryCountry":"FR","deliveryDays":25,"order":7}
                        ]}
                        """, true));
    }

    @Test
    void nullFieldsAreAbsent_notNull() throws Exception {
        MvcResult result = mockMvc.perform(get("/config/shopping-merchants")).andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("null").doesNotContain("ferme");
        assertThat(catalog.active()).hasSize(3);
    }

    /** Fourchette, étiquette « livraison lente » et {@code deliveryDays} (fin de fourchette) pour les builds ≤ lot 2c. */
    @Test
    void merchantsServeRangesAndLegacyField() throws Exception {
        mockMvc.perform(get("/config/shopping-merchants"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchants[?(@.code=='temu')].slowDelivery").value(true))
                .andExpect(jsonPath("$.merchants[?(@.code=='temu')].deliveryDays").value(25))
                .andExpect(jsonPath("$.merchants[?(@.code=='temu')].deliveryDaysMin").value(10))
                .andExpect(jsonPath("$.merchants[?(@.code=='zara')].deliveryDays").value(7))
                .andExpect(jsonPath("$.merchants[?(@.code=='zara')].slowDelivery").value(false));
    }
}

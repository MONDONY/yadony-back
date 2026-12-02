package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.company.dto.InviteLinkResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Page publique {@code /i/{token}} (écrans 21 et 25), sans compte. Mêmes propriétés que
 * {@code ParcelScanControllerIntegrationTest} : le contexte Spring est partagé.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "yadony.support.whatsapp-number=+33 6 00 00 00 00",
        "yadony.support.email=support@yadony.com",
        "app.store.ios=https://apps.apple.com/app/yadony/id0000000000"
})
class InviteLinkPageControllerTest {

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired StoreRepository storeRepository;
    @Autowired InviteLinkService service;
    @Autowired JdbcTemplate jdbc;

    private UserEntity company;
    private StoreEntity store;

    @BeforeEach
    void setUp() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        UserEntity co = new UserEntity();
        co.setFirebaseUid("uid-invpage-co");
        co.setUsername("invpageco");
        co.setStatus(UserStatus.ACTIVE);
        co.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        co.setKycStatus(KycStatus.VERIFIED);
        co.setGpPro(true);
        co.setBusinessName("ETS <b>KONE</b>");
        co.setBusinessCountry("FR");
        company = userRepository.save(co);
        store = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Paris <script>alert(1)</script>",
                "12 rue Marcadet", "Paris", "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"),
                "+33612345678", "Europe/Paris", "{}"));
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    private static String tokenOf(InviteLinkResponse r) {
        return r.url().substring(r.url().lastIndexOf('/') + 1);
    }

    @Test
    void valid_link_shows_company_and_store_buttons() throws Exception {
        InviteLinkResponse r = service.create(company.getId(), CompanyMemberRole.STOREKEEPER, store.getId());

        mockMvc.perform(get("/i/" + tokenOf(r)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-Robots-Tag", containsString("noindex")))
                .andExpect(content().string(containsString("ETS &lt;b&gt;KONE&lt;/b&gt;")))
                .andExpect(content().string(containsString("Magasinier")))
                .andExpect(content().string(containsString("Paris &lt;script&gt;")))
                .andExpect(content().string(not(containsString("<script>alert"))))
                .andExpect(content().string(containsString("https://apps.apple.com/app/yadony/id0000000000")))
                .andExpect(content().string(containsString("noindex")))
                .andExpect(content().string(containsString("no-referrer")))
                .andExpect(content().string(not(containsString("+33612345678"))));
    }

    @Test
    void valid_link_offers_open_in_yadony_above_store_buttons_token_only_in_the_link() throws Exception {
        InviteLinkResponse r = service.create(company.getId(), CompanyMemberRole.STOREKEEPER, store.getId());
        String token = tokenOf(r);

        String html = mockMvc.perform(get("/i/" + token))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-Robots-Tag", containsString("noindex")))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andReturn().getResponse().getContentAsString();

        String deepLink = "href=\"yadony://invite?token=" + token + "\"";
        assertThat(html).contains(deepLink).contains("Ouvrir dans Yadony");
        // Le jeton n'apparaît qu'une fois, dans le lien, jamais en texte affiché.
        assertThat(html.split(java.util.regex.Pattern.quote(token), -1)).hasSize(2);
        assertThat(html.indexOf("Ouvrir dans Yadony")).isLessThan(html.indexOf("Télécharger sur l'App Store"));
    }

    @Test
    void invalid_link_shows_generic_page() throws Exception {
        InviteLinkResponse revoked = service.create(company.getId(), null, null);
        service.revoke(company.getId(), revoked.linkId());
        InviteLinkResponse expired = service.create(company.getId(), null, null);
        jdbc.update("UPDATE company_invite_links SET expires_at = ? WHERE id = ?",
                java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(60)), expired.linkId());

        List<String> pages = new ArrayList<>();
        for (String token : List.of("D".repeat(43), "nimporte-quoi", tokenOf(revoked), tokenOf(expired))) {
            pages.add(mockMvc.perform(get("/i/" + token))
                    .andExpect(status().isGone())
                    .andExpect(content().string(not(containsString("KONE"))))
                    .andExpect(content().string(containsString("noindex")))
                    .andExpect(content().string(not(containsString("yadony://invite"))))
                    .andExpect(content().string(not(containsString(token))))
                    .andReturn().getResponse().getContentAsString());
        }
        assertThat(pages).containsOnly(pages.get(0));
    }
}

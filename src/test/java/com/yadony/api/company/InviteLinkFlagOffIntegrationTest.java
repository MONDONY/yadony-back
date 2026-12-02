package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Drapeau {@code yadony.company.stores.enabled} éteint : endpoints des liens en 404, page publique générique (même
 * réponse qu'un lien invalide). Mêmes propriétés que {@code CompanyMemberStoresFlagOffIntegrationTest}.
 */
@SpringBootTest(properties = "yadony.company.stores.enabled=false")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class InviteLinkFlagOffIntegrationTest {

    private static final String COMPANY_UID = "uid-invlink-off-co";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        UserEntity u = new UserEntity();
        u.setFirebaseUid(COMPANY_UID);
        u.setUsername("invlinkoffco");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        u.setGpPro(true);
        u.setBusinessName("ETS KONE");
        u.setBusinessCountry("FR");
        userRepository.save(u);
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    @Test
    void invite_link_endpoints_are_404_and_page_is_generic() throws Exception {
        String token = "E".repeat(43);
        mockMvc.perform(post("/company/invite-links").with(as(COMPANY_UID)).contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/company/invite-links").with(as(COMPANY_UID))).andExpect(status().isNotFound());
        mockMvc.perform(post("/company/invite-links/" + UUID.randomUUID() + "/revoke").with(as(COMPANY_UID)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/company/invite-links/by-token/" + token).with(as(COMPANY_UID)))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/accept").with(as(COMPANY_UID)))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/refuse").with(as(COMPANY_UID)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/i/" + token))
                .andExpect(status().isGone())
                .andExpect(content().string(containsString("noindex")));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM company_invite_links", Integer.class)).isZero();
    }
}

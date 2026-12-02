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

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Drapeau {@code yadony.company.stores.enabled} éteint : les quatre endpoints répondent 404, comme un introuvable. */
@SpringBootTest(properties = "yadony.company.stores.enabled=false")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class StoreControllerFlagOffIntegrationTest {

    private static final String COMPANY_UID = "uid-stores-flagoff-co";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        UserEntity u = new UserEntity();
        u.setFirebaseUid(COMPANY_UID);
        u.setUsername("stflagoff");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        u.setGpPro(true);
        u.setBusinessName("Acme");
        u.setBusinessCountry("FR");
        userRepository.save(u);
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    private static RequestPostProcessor company() {
        return authentication(new UsernamePasswordAuthenticationToken(COMPANY_UID, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    @Test
    void drapeau_eteint_les_quatre_endpoints_repondent_404() throws Exception {
        UUID id = UUID.randomUUID();
        mockMvc.perform(get("/company/stores").with(company()))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("store-not-found"));
        mockMvc.perform(post("/company/stores").with(company())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(put("/company/stores/" + id).with(company())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/company/stores/" + id + "/archive").with(company()))
                .andExpect(status().isNotFound());
    }

    @Test
    void drapeau_eteint_liste_des_trajets_confies_repond_comme_le_detail() throws Exception {
        // Correctifs app, point g : la liste suit le drapeau du détail (même 404), jamais une liste sans détail.
        mockMvc.perform(get("/me/carrier-assignments/" + UUID.randomUUID()).with(company()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("announcement-not-found"));
        mockMvc.perform(get("/me/carrier-assignments").with(company()))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("announcement-not-found"));
    }

    @Test
    void drapeau_eteint_sans_jeton_reste_401() throws Exception {
        mockMvc.perform(get("/company/stores")).andExpect(status().isUnauthorized());
    }
}

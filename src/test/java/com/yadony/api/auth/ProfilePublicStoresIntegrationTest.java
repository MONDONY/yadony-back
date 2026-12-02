package com.yadony.api.auth;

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

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Profil public d'un GP Pro société : section « Magasins » (magasins ACTIVE, horaires, ouvert/fermé, sans téléphone). */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ProfilePublicStoresIntegrationTest {

    private static final String COMPANY_UID = "uid-profile-stores-co";
    private static final String VISITOR_UID = "uid-profile-stores-visitor";
    private static final String PHONE = "+33142000000";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired JdbcTemplate jdbc;

    private UserEntity company;
    private UserEntity visitor;

    @BeforeEach
    void setUp() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        UserEntity co = base(COMPANY_UID, "pscompany");
        co.setGpPro(true);
        co.setBusinessName("Ets Kone");
        co.setBusinessCountry("FR");
        company = userRepository.save(co);
        visitor = userRepository.save(base(VISITOR_UID, "psvisitor"));
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    private static UserEntity base(String uid, String username) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setFirstName("Awa");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(new HashSet<>(Set.of(Role.SENDER, Role.TRAVELER)));
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private String createStore(String name) throws Exception {
        String body = """
                {"name":"%s","addressLabel":"12 rue Marcadet, 75018 Paris","city":"Paris","country":"FR",
                 "lat":48.8912,"lng":2.3456,"phoneE164":"%s","timezone":"Europe/Paris",
                 "openingHours":{"monday":[{"open":"00:00","close":"24:00"}],"tuesday":[{"open":"00:00","close":"24:00"}],
                   "wednesday":[{"open":"00:00","close":"24:00"}],"thursday":[{"open":"00:00","close":"24:00"}],
                   "friday":[{"open":"00:00","close":"24:00"}],"saturday":[{"open":"00:00","close":"24:00"}],
                   "sunday":[{"open":"00:00","close":"24:00"}]}}""".formatted(name, PHONE);
        String json = mockMvc.perform(post("/company/stores").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(json).get("id").asText();
    }

    @Test
    void public_profile_lists_active_stores_without_phone() throws Exception {
        createStore("Magasin de Paris 18e");
        String archived = createStore("Ancien magasin");
        mockMvc.perform(post("/company/stores/" + archived + "/archive").with(as(COMPANY_UID)))
                .andExpect(status().isNoContent());

        String body = mockMvc.perform(get("/users/" + company.getId() + "/profile-public").with(as(VISITOR_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stores.length()").value(1))
                .andExpect(jsonPath("$.stores[0].name").value("Magasin de Paris 18e"))
                .andExpect(jsonPath("$.stores[0].city").value("Paris"))
                .andExpect(jsonPath("$.stores[0].addressLabel").value("12 rue Marcadet, 75018 Paris"))
                .andExpect(jsonPath("$.stores[0].openNow").value(true))
                .andExpect(jsonPath("$.stores[0].openingHours.monday[0].open").value("00:00"))
                .andExpect(jsonPath("$.stores[0].phoneE164").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(PHONE);

        // Un compte qui n'est pas une société : liste vide.
        mockMvc.perform(get("/users/" + visitor.getId() + "/profile-public").with(as(COMPANY_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stores.length()").value(0));
    }
}

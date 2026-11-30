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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class StoreControllerIntegrationTest {

    private static final String COMPANY_UID = "uid-stores-co";
    private static final String OTHER_UID = "uid-stores-other";
    private static final String PLAIN_UID = "uid-stores-plain";

    private static final String BODY = """
            {"name":"Magasin de Paris 18e","addressLabel":"12 rue Marcadet, 75018 Paris","city":"Paris",
             "country":"FR","lat":48.8912,"lng":2.3456,"phoneE164":"+33142000000","timezone":"Europe/Paris",
             "openingHours":{"monday":[{"open":"00:00","close":"24:00"}],"tuesday":[{"open":"00:00","close":"24:00"}],
               "wednesday":[{"open":"00:00","close":"24:00"}],"thursday":[{"open":"00:00","close":"24:00"}],
               "friday":[{"open":"00:00","close":"24:00"}],"saturday":[{"open":"00:00","close":"24:00"}],
               "sunday":[{"open":"00:00","close":"24:00"}]}}""";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean StoreRepository storeRepository;

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    @BeforeEach
    void setUp() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        userRepository.save(company(COMPANY_UID, "stcompany"));
        userRepository.save(company(OTHER_UID, "stother"));
        userRepository.save(base(PLAIN_UID, "stplain"));
    }

    private static UserEntity base(String uid, String username) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private static UserEntity company(String uid, String username) {
        UserEntity u = base(uid, username);
        u.setGpPro(true);
        u.setBusinessName("Acme");
        u.setBusinessCountry("FR");
        return u;
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(
                uid, null, List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private String createStore(String uid) throws Exception {
        String response = mockMvc.perform(post("/company/stores").with(as(uid))
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(response).get("id").asText();
    }

    @Test
    void sans_jeton_401_sur_les_quatre_endpoints() throws Exception {
        UUID id = UUID.randomUUID();
        mockMvc.perform(get("/company/stores")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/company/stores").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(put("/company/stores/" + id).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/company/stores/" + id + "/archive")).andExpect(status().isUnauthorized());
    }

    @Test
    void creation_201_avec_ouvert_maintenant_et_telephone_pour_la_societe() throws Exception {
        mockMvc.perform(post("/company/stores").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").exists())
                .andExpect(jsonPath("$.name").value("Magasin de Paris 18e"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.openNow").value(true))
                .andExpect(jsonPath("$.phoneE164").value("+33142000000"))
                .andExpect(jsonPath("$.openingHours.sunday[0].close").value("00:00"));
    }

    @Test
    void liste_puis_modification_puis_archivage() throws Exception {
        String id = createStore(COMPANY_UID);
        createStore(OTHER_UID);

        mockMvc.perform(get("/company/stores").with(as(COMPANY_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(id));

        mockMvc.perform(put("/company/stores/" + id).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(BODY.replace("Paris 18e", "Paris 19e")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Magasin de Paris 19e"));

        // la requête « magasin utilisé » lit une colonne de annonces qui arrive avec la tâche 3
        doReturn(false).when(storeRepository).isUsedByUnfinishedTrip(any());
        mockMvc.perform(post("/company/stores/" + id + "/archive").with(as(COMPANY_UID)))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/company/stores").with(as(COMPANY_UID)))
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void archivage_refuse_409_si_le_magasin_sert_a_un_trajet() throws Exception {
        String id = createStore(COMPANY_UID);
        doReturn(true).when(storeRepository).isUsedByUnfinishedTrip(any());
        mockMvc.perform(post("/company/stores/" + id + "/archive").with(as(COMPANY_UID)))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("store-in-use"));
    }

    @Test
    void horaires_faux_422_en_problem_json() throws Exception {
        mockMvc.perform(post("/company/stores").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY.replace("\"sunday\":[{\"open\":\"00:00\",\"close\":\"24:00\"}]",
                                "\"sunday\":[{\"open\":\"19:00\",\"close\":\"09:00\"}]")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("store-hours-invalid"));
    }

    @Test
    void telephone_faux_422_sans_le_numero_dans_la_reponse() throws Exception {
        String resp = mockMvc.perform(post("/company/stores").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY.replace("+33142000000", "0142000000")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("store-phone-invalid"))
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(resp).doesNotContain("0142000000");
    }

    @Test
    void champs_obligatoires_manquants_422() throws Exception {
        mockMvc.perform(post("/company/stores").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    @Test
    void non_societe_403_company_required() throws Exception {
        mockMvc.perform(post("/company/stores").with(as(PLAIN_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("company-required"));
    }

    @Test
    void magasin_dune_autre_societe_404() throws Exception {
        String id = createStore(OTHER_UID);
        mockMvc.perform(put("/company/stores/" + id).with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("store-not-found"));
        mockMvc.perform(post("/company/stores/" + id + "/archive").with(as(COMPANY_UID)))
                .andExpect(status().isNotFound());
    }

    @Test
    void utilisateur_inconnu_404() throws Exception {
        mockMvc.perform(get("/company/stores").with(as("uid-inconnu"))).andExpect(status().isNotFound());
    }
}

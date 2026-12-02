package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;
import java.util.Set;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class CompanyMemberControllerIntegrationTest {

    private static final String COMPANY_UID = "uid-company-members-co";
    private static final String TRAVELER_UID = "uid-company-members-tr";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired CompanyMemberRepository memberRepository;

    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate cleanupJdbc;

    @org.junit.jupiter.api.AfterEach
    void wipeCompanyRows() {
        com.yadony.api.common.CompanyTestData.wipe(cleanupJdbc);
    }

    @BeforeEach
    void setUp() {
        memberRepository.deleteAll();
        userRepository.deleteAll();
        UserEntity company = base(COMPANY_UID, "cmcompany");
        company.setGpPro(true);
        company.setBusinessName("Acme");
        company.setBusinessCountry("FR");
        userRepository.save(company);
        userRepository.save(base(TRAVELER_UID, "cmtraveler"));
    }

    private static UserEntity base(String uid, String username) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private static RequestPostProcessor asSenderOnly(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(
                uid, null, List.of(new SimpleGrantedAuthority("ROLE_SENDER"))));
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(
                uid, null, List.of(new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    @Test
    void sansJeton_401() throws Exception {
        mockMvc.perform(get("/company/members")).andExpect(status().isUnauthorized());
    }

    @Test
    void nonSociete_invite_403() throws Exception {
        mockMvc.perform(post("/company/members").with(as(TRAVELER_UID))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"cmcompany\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void societe_invite_puis_liste_200_et_voyageur_accepte() throws Exception {
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"cmtraveler\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("INVITED"));

        mockMvc.perform(get("/company/members").with(as(COMPANY_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].username").value("cmtraveler"));

        String linkId = memberRepository.findAll().get(0).getId().toString();
        mockMvc.perform(get("/company/invitations").with(as(TRAVELER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].companyName").value("Acme"));
        mockMvc.perform(post("/company/invitations/" + linkId + "/accept").with(as(TRAVELER_UID)))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/company/memberships/" + linkId + "/leave").with(as(TRAVELER_UID)))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/company/members").with(as(COMPANY_UID)))
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void voyageur_refuse_une_invitation() throws Exception {
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"cmtraveler\"}"))
                .andExpect(status().isCreated());
        String linkId = memberRepository.findAll().get(0).getId().toString();

        mockMvc.perform(post("/company/invitations/" + linkId + "/refuse").with(as(TRAVELER_UID)))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/company/invitations").with(as(TRAVELER_UID)))
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void societe_retire_un_membre_accepte() throws Exception {
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"cmtraveler\"}"))
                .andExpect(status().isCreated());
        String linkId = memberRepository.findAll().get(0).getId().toString();
        mockMvc.perform(post("/company/invitations/" + linkId + "/accept").with(as(TRAVELER_UID)))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/company/members/" + linkId).with(as(COMPANY_UID)))
                .andExpect(status().isNoContent());
    }

    @Test
    void utilisateur_inconnu_404() throws Exception {
        mockMvc.perform(get("/company/members").with(as("uid-inconnu")))
                .andExpect(status().isNotFound());
    }

    @Test
    void compte_expediteur_seul_liste_ses_invitations_accepte_et_voit_ses_appartenances() throws Exception {
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"cmtraveler\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("TRAVELER"));
        String linkId = memberRepository.findAll().get(0).getId().toString();

        mockMvc.perform(get("/company/invitations").with(asSenderOnly(TRAVELER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].companyName").value("Acme"))
                .andExpect(jsonPath("$[0].role").value("TRAVELER"));
        mockMvc.perform(post("/company/invitations/" + linkId + "/accept").with(asSenderOnly(TRAVELER_UID)))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/me/memberships").with(asSenderOnly(TRAVELER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].role").value("TRAVELER"))
                .andExpect(jsonPath("$[0].companyName").value("Acme"))
                .andExpect(jsonPath("$[0].storeId").doesNotExist());
    }

    @Test
    void sans_jeton_401_sur_les_nouveaux_endpoints() throws Exception {
        java.util.UUID id = java.util.UUID.randomUUID();
        mockMvc.perform(get("/me/memberships")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/company/members/" + id + "/confirm")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/company/members/" + id + "/reject")).andExpect(status().isUnauthorized());
    }

    @Test
    void existing_links_default_to_traveler_in_the_mapping() {
        com.yadony.api.company.CompanyMemberEntity legacy = new com.yadony.api.company.CompanyMemberEntity(
                userRepository.findByFirebaseUid(COMPANY_UID).orElseThrow().getId(),
                userRepository.findByFirebaseUid(TRAVELER_UID).orElseThrow().getId(), java.time.OffsetDateTime.now());
        CompanyMemberEntity saved = memberRepository.saveAndFlush(legacy);
        org.assertj.core.api.Assertions.assertThat(memberRepository.findById(saved.getId()).orElseThrow().getRole())
                .isEqualTo(CompanyMemberRole.TRAVELER);
        org.assertj.core.api.Assertions.assertThat(memberRepository.findById(saved.getId()).orElseThrow().getStoreId())
                .isNull();
    }
}

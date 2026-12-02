package com.yadony.api.gppro;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.account.AdminRole;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AdminCompanyProofControllerIntegrationTest {

    private static final UUID ADMIN_ID = UUID.randomUUID();
    private static final String NUMBER = "SN-DKR-2024-B-4242";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired CompanyProofRepository proofs;
    @Autowired GpProApplicationRepository applications;
    @Autowired GpProDocumentRepository documents;
    @Autowired JdbcTemplate jdbc;

    @MockBean StorageService storage;
    @SpyBean UserRepository spyUsers;

    private UserEntity company;

    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate cleanupJdbc;

    @org.junit.jupiter.api.AfterEach
    void wipeCompanyRows() {
        com.yadony.api.common.CompanyTestData.wipe(cleanupJdbc);
    }

    @BeforeEach
    void setUp() {
        doAnswer(inv -> spyUsers.findById(inv.getArgument(0))).when(spyUsers).findByIdForUpdate(any());
        when(storage.generatePresignedUrl(any(), any(Duration.class)))
                .thenAnswer(inv -> "https://r2.test/" + inv.getArgument(0));
        jdbc.update("UPDATE gp_pro_documents SET company_proof_id = NULL");
        jdbc.update("DELETE FROM company_proofs");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-acp-" + suffix);
        u.setUsername("acp" + suffix);
        u.setFirstName("Awa");
        u.setLastName("Diallo");
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.VERIFIED);
        u.setRoles(new HashSet<>(Set.of(Role.TRAVELER)));
        u.setGpPro(true);
        u.becomeProfessional("Acme Transit", null, "SN", "2026-11-10");
        company = userRepository.saveAndFlush(u);
    }

    private UsernamePasswordAuthenticationToken adminAuth(AdminRole role) {
        AdminPrincipal principal = new AdminPrincipal(ADMIN_ID, "admin@yadony.test", role, false, "uid-admin-cp");
        List<SimpleGrantedAuthority> authorities = new ArrayList<>(
                role.permissions().stream().map(p -> new SimpleGrantedAuthority(p.name())).toList());
        authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
        return new UsernamePasswordAuthenticationToken(principal, null, authorities);
    }

    private RequestPostProcessor traveler() {
        return authentication(new UsernamePasswordAuthenticationToken(
                company.getFirebaseUid(), null, List.of(new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private CompanyProofEntity pendingProof(String number) {
        return proofs.saveAndFlush(new CompanyProofEntity(company.getId(), number));
    }

    @Test
    void non_admin_gets_403_on_admin_endpoints() throws Exception {
        CompanyProofEntity proof = pendingProof(NUMBER);
        for (RequestPostProcessor who : List.of(authentication(adminAuth(AdminRole.SUPPORT)), traveler())) {
            mockMvc.perform(get("/admin/gp-pro/company-proofs").with(who)).andExpect(status().isForbidden());
            mockMvc.perform(post("/admin/gp-pro/company-proofs/{id}/decision", proof.getId()).with(who)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"accept\":true}"))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post("/admin/gp-pro/company-proofs/remind/{userId}", company.getId()).with(who))
                    .andExpect(status().isForbidden());
        }
        assertThat(proofs.findById(proof.getId()).orElseThrow().getStatus()).isEqualTo(CompanyProofStatus.PENDING);
    }

    @Test
    void list_shows_pending_proofs_with_number_and_documents_to_review() throws Exception {
        CompanyProofEntity proof = pendingProof(NUMBER);
        GpProDocumentEntity doc = new GpProDocumentEntity();
        doc.setOwnerId(company.getId());
        doc.setDocType(GpProDocumentType.COMPANY_PROOF);
        doc.setStorageKey("gp_pro/x/kbis.jpg");
        doc.setCompanyProofId(proof.getId());
        documents.saveAndFlush(doc);

        mockMvc.perform(get("/admin/gp-pro/company-proofs").param("status", "PENDING")
                        .with(authentication(adminAuth(AdminRole.ADMIN))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].proofId").value(proof.getId().toString()))
                .andExpect(jsonPath("$.content[0].userId").value(company.getId().toString()))
                .andExpect(jsonPath("$.content[0].displayName").value("Awa Diallo"))
                .andExpect(jsonPath("$.content[0].businessName").value("Acme Transit"))
                .andExpect(jsonPath("$.content[0].businessRegistrationNumber").value(NUMBER))
                .andExpect(jsonPath("$.content[0].documents[0].type").value("COMPANY_PROOF"))
                .andExpect(jsonPath("$.content[0].documents[0].url").value("https://r2.test/gp_pro/x/kbis.jpg"));
    }

    @Test
    void decision_accepts_once_then_conflicts() throws Exception {
        CompanyProofEntity proof = pendingProof(NUMBER);
        var admin = authentication(adminAuth(AdminRole.ADMIN));

        mockMvc.perform(post("/admin/gp-pro/company-proofs/{id}/decision", proof.getId()).with(admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"accept\":true}"))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/admin/gp-pro/company-proofs/{id}/decision", proof.getId()).with(admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"accept\":false,\"reason\":\"Doublon\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("company-proof-not-pending"));

        assertThat(proofs.findById(proof.getId()).orElseThrow().getStatus()).isEqualTo(CompanyProofStatus.ACCEPTED);
        assertThat(userRepository.findById(company.getId()).orElseThrow().getBusinessRegistrationNumber())
                .isEqualTo(NUMBER);
    }

    @Test
    void refusal_requires_a_reason() throws Exception {
        CompanyProofEntity proof = pendingProof(NUMBER);

        mockMvc.perform(post("/admin/gp-pro/company-proofs/{id}/decision", proof.getId())
                        .with(authentication(adminAuth(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"accept\":false}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("gp-pro-reason-required"));
    }

    @Test
    void remind_now_returns_204_and_notifies_the_company() throws Exception {
        mockMvc.perform(post("/admin/gp-pro/company-proofs/remind/{userId}", company.getId())
                        .with(authentication(adminAuth(AdminRole.ADMIN))))
                .andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id = ? AND type = ?",
                Integer.class, company.getId(), CompanyProofNotifications.REMINDER)).isEqualTo(1);
    }

    @Test
    void company_submits_a_proof_and_sees_it_pending() throws Exception {
        mockMvc.perform(get("/gp-pro/me").with(traveler()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("ACTIVE"))
                .andExpect(jsonPath("$.companyProofState").value("NONE"));

        mockMvc.perform(post("/gp-pro/company-proof").with(traveler())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"documentIds\":[]}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("company-proof-empty"));

        mockMvc.perform(post("/gp-pro/company-proof").with(traveler())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"businessRegistrationNumber\":\"" + NUMBER + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.companyProofState").value("PENDING"));

        mockMvc.perform(get("/gp-pro/me").with(traveler()))
                .andExpect(jsonPath("$.companyProofState").value("PENDING"));
    }

    @Test
    void application_detail_flags_company_without_number() throws Exception {
        UserEntity applicant = userRepository.saveAndFlush(applicant());
        GpProApplicationEntity withoutNumber = application(applicant.getId(), null);

        mockMvc.perform(get("/admin/gp-pro/applications/{id}", withoutNumber.getId())
                        .with(authentication(adminAuth(AdminRole.ADMIN))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.companyWithoutNumber").value(true));

        withoutNumber.setStatus(GpProApplicationStatus.CANCELLED);
        applications.saveAndFlush(withoutNumber);
        GpProApplicationEntity withNumber = application(applicant.getId(), NUMBER);
        mockMvc.perform(get("/admin/gp-pro/applications/{id}", withNumber.getId())
                        .with(authentication(adminAuth(AdminRole.ADMIN))))
                .andExpect(jsonPath("$.companyWithoutNumber").value(false));
    }

    private static UserEntity applicant() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-acp-app-" + suffix);
        u.setUsername("acpapp" + suffix);
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.VERIFIED);
        u.setRoles(new HashSet<>(Set.of(Role.TRAVELER)));
        return u;
    }

    private GpProApplicationEntity application(UUID userId, String number) {
        GpProApplicationEntity a = new GpProApplicationEntity();
        a.setUserId(userId);
        a.setStatus(GpProApplicationStatus.PENDING);
        a.setSource(GpProApplicationSource.PROFILE);
        a.setTravelFrequency(GpProTravelFrequency.WEEKLY);
        a.setCommercialName("Acme Transit");
        a.setBusinessRegistrationNumber(number);
        a.setBusinessCountry("SN");
        return applications.saveAndFlush(a);
    }
}

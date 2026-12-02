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
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Drapeau {@code yadony.company.stores.enabled} éteint : inviter un magasinier ou changer de magasin répond 404. */
@SpringBootTest(properties = "yadony.company.stores.enabled=false")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class CompanyMemberStoresFlagOffIntegrationTest {

    private static final String COMPANY_UID = "uid-keeper-flagoff-co";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired StoreRepository storeRepository;

    @BeforeEach
    void setUp() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        userRepository.save(user(COMPANY_UID, "kfocompany", true));
        userRepository.save(user("uid-keeper-flagoff-kp", "kfokeeper", false));
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    private static UserEntity user(String uid, String username, boolean company) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        if (company) {
            u.setGpPro(true);
            u.setBusinessName("Acme");
            u.setBusinessCountry("FR");
        }
        return u;
    }

    private static RequestPostProcessor company() {
        return authentication(new UsernamePasswordAuthenticationToken(COMPANY_UID, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    @Test
    void drapeau_eteint_magasinier_et_changement_de_magasin_repondent_404_le_voyageur_reste_possible()
            throws Exception {
        mockMvc.perform(post("/company/members").with(company()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"kfokeeper\",\"role\":\"STOREKEEPER\",\"storeId\":\""
                                + UUID.randomUUID() + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("store-not-found"));
        mockMvc.perform(put("/company/members/" + UUID.randomUUID() + "/store").with(company())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"storeId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("store-not-found"));

        mockMvc.perform(post("/company/members").with(company()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"kfokeeper\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    void drapeau_eteint_apres_allumage_les_lectures_masquent_les_liens_magasinier() throws Exception {
        UserEntity co = userRepository.findByFirebaseUid(COMPANY_UID).orElseThrow();
        UserEntity keeperA = userRepository.findByFirebaseUid("uid-keeper-flagoff-kp").orElseThrow();
        UserEntity keeperB = userRepository.save(user("uid-keeper-flagoff-kb", "kfokeeperb", false));
        StoreEntity store = storeRepository.saveAndFlush(new StoreEntity(co.getId(), "Paris 18e", "12 rue Marcadet",
                "Paris", "FR", new java.math.BigDecimal("48.891200"), new java.math.BigDecimal("2.345600"), null,
                "Europe/Paris", "{}"));
        // Un lien magasinier accepté et un voyageur accepté pour A, un magasinier invité pour B : écrits drapeau allumé.
        link(co, keeperA, CompanyMemberRole.STOREKEEPER, store.getId(), CompanyMemberStatus.ACCEPTED);
        link(co, keeperA, CompanyMemberRole.TRAVELER, null, CompanyMemberStatus.ACCEPTED);
        link(co, keeperB, CompanyMemberRole.STOREKEEPER, store.getId(), CompanyMemberStatus.INVITED);

        String members = mockMvc.perform(get("/company/members").with(company()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].role").value("TRAVELER"))
                .andReturn().getResponse().getContentAsString();
        assertThat(members).doesNotContain("STOREKEEPER").doesNotContain(store.getId().toString())
                .doesNotContain("Paris 18e");

        mockMvc.perform(get("/company/invitations").with(as("uid-keeper-flagoff-kb")))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        String memberships = mockMvc.perform(get("/me/memberships").with(as("uid-keeper-flagoff-kp")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].role").value("TRAVELER"))
                .andExpect(jsonPath("$[0].storeId").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(memberships).doesNotContain("STOREKEEPER").doesNotContain("Paris 18e");
    }

    private void link(UserEntity company, UserEntity member, CompanyMemberRole role, UUID storeId,
                      CompanyMemberStatus status) {
        CompanyMemberEntity l = new CompanyMemberEntity(company.getId(), member.getId(),
                java.time.OffsetDateTime.now(), role, storeId);
        l.moveTo(status, java.time.OffsetDateTime.now());
        memberRepository.saveAndFlush(l);
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }
}

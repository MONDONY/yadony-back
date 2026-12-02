package com.yadony.api.company;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Liens d'invitation par HTTP : création, liste, aperçu, acceptation, confirmation par la société, révocation. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class InviteLinkControllerIntegrationTest {

    private static final String COMPANY_UID = "uid-invlink-co";
    private static final String AWA_UID = "uid-invlink-awa";
    private static final String MOUSSA_UID = "uid-invlink-moussa";

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository userRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired InviteLinkRepository linkRepository;
    @Autowired StoreRepository storeRepository;
    @Autowired JdbcTemplate jdbc;

    private UserEntity company;
    private UserEntity awa;
    private StoreEntity paris;

    @BeforeEach
    void setUp() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        UserEntity co = base(COMPANY_UID, "invlinkco", "Kone", "Kone");
        co.setGpPro(true);
        co.setBusinessName("ETS KONE");
        co.setBusinessCountry("FR");
        company = userRepository.save(co);
        awa = userRepository.save(base(AWA_UID, "invlinkawa", "Awa", "Sow"));
        userRepository.save(base(MOUSSA_UID, "invlinkmoussa", "Moussa", "Keita"));
        paris = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Paris 18e", "12 rue Marcadet", "Paris",
                "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"), "+33612345678", "Europe/Paris", "{}"));
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    private static UserEntity base(String uid, String username, String first, String last) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setFirstName(first);
        u.setLastName(last);
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private static RequestPostProcessor asSenderOnly(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"))));
    }

    private JsonNode createLink(String body) throws Exception {
        String json = mockMvc.perform(post("/company/invite-links").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(json);
    }

    private static String tokenOf(JsonNode created) {
        String url = created.get("url").asText();
        return url.substring(url.lastIndexOf('/') + 1);
    }

    @Test
    void accept_creates_pending_confirmation_and_notifies_company() throws Exception {
        JsonNode created = createLink("{\"role\":\"STOREKEEPER\",\"storeId\":\"" + paris.getId() + "\"}");
        assertThat(created.get("url").asText()).contains("/i/");
        assertThat(created.get("expiresAt").asText()).isNotBlank();
        String token = tokenOf(created);
        // Seule l'empreinte est en base.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM company_invite_links WHERE token_hash = ?",
                Integer.class, token)).isZero();

        mockMvc.perform(get("/company/invite-links").with(as(COMPANY_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(created.get("linkId").asText()))
                .andExpect(jsonPath("$[0].role").value("STOREKEEPER"))
                .andExpect(jsonPath("$[0].storeName").value("Paris 18e"))
                .andExpect(jsonPath("$[0].url").doesNotExist())
                .andExpect(content().string(not(containsString(token))));

        mockMvc.perform(get("/company/invite-links/by-token/" + token).with(asSenderOnly(AWA_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.companyName").value("ETS KONE"))
                .andExpect(jsonPath("$.role").value("STOREKEEPER"))
                .andExpect(jsonPath("$.storeName").value("Paris 18e"))
                .andExpect(content().string(not(containsString("+33612345678"))));

        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/accept").with(asSenderOnly(AWA_UID)))
                .andExpect(status().isNoContent());

        CompanyMemberEntity link = memberRepository.findAll().get(0);
        assertThat(link.getStatus()).isEqualTo(CompanyMemberStatus.PENDING_CONFIRMATION);
        assertThat(link.getRole()).isEqualTo(CompanyMemberRole.STOREKEEPER);
        assertThat(link.getStoreId()).isEqualTo(paris.getId());
        assertThat(jdbc.queryForList("SELECT type FROM notifications WHERE user_id = ?", String.class,
                company.getId())).contains("COMPANY_INVITE_LINK_ACCEPTED");
        // La société voit qui confirmer (écran 4), le lien d'invitation n'est plus actif.
        mockMvc.perform(get("/company/members").with(as(COMPANY_UID)))
                .andExpect(jsonPath("$[0].status").value("PENDING_CONFIRMATION"))
                .andExpect(jsonPath("$[0].firstName").value("Awa"));
        mockMvc.perform(get("/company/invite-links").with(as(COMPANY_UID)))
                .andExpect(jsonPath("$.length()").value(0));
        // Audit sans jeton.
        // Lecture brute (H2 relit mal le jsonb en Map) : entrées de création et d'acceptation, sans jeton.
        List<String> payloads = jdbc.query("SELECT payload FROM audit_log WHERE entity_type = 'COMPANY_INVITE_LINK'",
                (rs, i) -> rs.getString(1));
        assertThat(payloads).hasSizeGreaterThanOrEqualTo(2).allSatisfy(p -> assertThat(p).doesNotContain(token)
                .doesNotContain(com.yadony.api.company.InviteLinkService.hash(token)));

        mockMvc.perform(post("/company/members/" + link.getId() + "/confirm").with(as(COMPANY_UID)))
                .andExpect(status().isNoContent());
        assertThat(memberRepository.findById(link.getId()).orElseThrow().getStatus())
                .isEqualTo(CompanyMemberStatus.ACCEPTED);
    }

    @Test
    void invalid_links_answer_the_same_410_body() throws Exception {
        JsonNode revoked = createLink("{}");
        mockMvc.perform(post("/company/invite-links/" + revoked.get("linkId").asText() + "/revoke")
                        .with(as(COMPANY_UID)))
                .andExpect(status().isNoContent());
        JsonNode used = createLink("{\"role\":\"TRAVELER\"}");
        mockMvc.perform(post("/company/invite-links/by-token/" + tokenOf(used) + "/accept").with(as(AWA_UID)))
                .andExpect(status().isNoContent());

        String unknown = "B".repeat(43);
        List<String> bodies = new java.util.ArrayList<>();
        for (String token : List.of(unknown, tokenOf(revoked), tokenOf(used))) {
            bodies.add(mockMvc.perform(get("/company/invite-links/by-token/" + token).with(as(MOUSSA_UID)))
                    .andExpect(status().isGone())
                    .andExpect(jsonPath("$.code").value("invite-link-invalid"))
                    .andReturn().getResponse().getContentAsString());
            bodies.add(mockMvc.perform(post("/company/invite-links/by-token/" + token + "/accept")
                            .with(as(MOUSSA_UID)))
                    .andExpect(status().isGone())
                    .andReturn().getResponse().getContentAsString());
        }
        assertThat(bodies).containsOnly(bodies.get(0));
        assertThat(bodies.get(0)).doesNotContain(tokenOf(revoked)).doesNotContain(unknown);
    }

    @Test
    void business_refusals_keep_the_link_usable() throws Exception {
        JsonNode created = createLink("{}");
        String token = tokenOf(created);
        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/accept").with(as(COMPANY_UID)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invite-self"));
        awa.setKycStatus(KycStatus.PENDING);
        awa = userRepository.save(awa);
        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/accept").with(as(AWA_UID)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("kyc-required"));
        // Déjà invité par identifiant, même rôle : 409, le lien reste utilisable par un autre.
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"invlinkmoussa\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/accept").with(as(MOUSSA_UID)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("company-member-exists"));

        awa = userRepository.findById(awa.getId()).orElseThrow();
        awa.setKycStatus(KycStatus.VERIFIED);
        awa = userRepository.save(awa);
        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/accept").with(as(AWA_UID)))
                .andExpect(status().isNoContent());
    }

    @Test
    void company_endpoints_are_for_companies_and_revoke_is_scoped() throws Exception {
        mockMvc.perform(post("/company/invite-links").with(as(AWA_UID)).contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("company-required"));
        mockMvc.perform(post("/company/invite-links").with(as(COMPANY_UID)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"STOREKEEPER\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("store-required-for-storekeeper"));
        JsonNode created = createLink("{}");
        mockMvc.perform(post("/company/invite-links/" + created.get("linkId").asText() + "/revoke")
                        .with(as(AWA_UID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("invite-link-not-found"));
    }

    @Test
    void unauthenticated_cannot_use_the_api() throws Exception {
        mockMvc.perform(get("/company/invite-links/by-token/" + "C".repeat(43)))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(post("/company/invite-links/by-token/" + "C".repeat(43) + "/accept"))
                .andExpect(status().is4xxClientError());
        assertThat(memberRepository.count()).isZero();
    }

    @Test
    void archiving_the_store_revokes_its_links() throws Exception {
        JsonNode created = createLink("{\"role\":\"STOREKEEPER\",\"storeId\":\"" + paris.getId() + "\"}");
        mockMvc.perform(post("/company/stores/" + paris.getId() + "/archive").with(as(COMPANY_UID)))
                .andExpect(status().isNoContent());
        assertThat(linkRepository.findById(UUID.fromString(created.get("linkId").asText())).orElseThrow()
                .getRevokedAt()).isNotNull();
        mockMvc.perform(get("/company/invite-links/by-token/" + tokenOf(created)).with(as(AWA_UID)))
                .andExpect(status().isGone());
    }

    // ── Refus d'un lien (correctifs app, point j) ───────────────────────────

    @Test
    void refuse_revokes_the_link_is_idempotent_and_audited_without_token() throws Exception {
        JsonNode created = createLink("{\"role\":\"STOREKEEPER\",\"storeId\":\"" + paris.getId() + "\"}");
        String token = tokenOf(created);
        UUID linkId = UUID.fromString(created.get("linkId").asText());

        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/refuse").with(asSenderOnly(AWA_UID)))
                .andExpect(status().isNoContent());
        // Idempotent : le second refus répond pareil, sans nouvel audit.
        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/refuse").with(asSenderOnly(AWA_UID)))
                .andExpect(status().isNoContent());

        assertThat(linkRepository.findById(linkId).orElseThrow().getRevokedAt()).isNotNull();
        mockMvc.perform(get("/company/invite-links/by-token/" + token).with(as(MOUSSA_UID)))
                .andExpect(status().isGone());
        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/accept").with(as(AWA_UID)))
                .andExpect(status().isGone());
        mockMvc.perform(get("/company/invite-links").with(as(COMPANY_UID)))
                .andExpect(jsonPath("$.length()").value(0));
        assertThat(memberRepository.count()).isZero();

        List<String> payloads = jdbc.queryForList("SELECT CAST(payload AS TEXT) FROM audit_log"
                + " WHERE action = 'INVITE_LINK_REFUSED' AND entity_id = ? AND actor_id = ?", String.class,
                linkId, awa.getId());
        assertThat(payloads).singleElement().satisfies(p -> assertThat(p)
                .contains(company.getId().toString()).contains("STOREKEEPER").doesNotContain(token));
    }

    @Test
    void refuse_of_unknown_used_or_malformed_link_is_204_and_changes_nothing() throws Exception {
        JsonNode created = createLink("{}");
        String token = tokenOf(created);
        mockMvc.perform(post("/company/invite-links/by-token/" + token + "/accept").with(as(AWA_UID)))
                .andExpect(status().isNoContent());

        for (String t : List.of(token, "F".repeat(43), "pas-un-jeton")) {
            mockMvc.perform(post("/company/invite-links/by-token/" + t + "/refuse").with(as(MOUSSA_UID)))
                    .andExpect(status().isNoContent());
        }
        var link = linkRepository.findById(UUID.fromString(created.get("linkId").asText())).orElseThrow();
        assertThat(link.getUsedAt()).isNotNull();
        assertThat(link.getRevokedAt()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = 'INVITE_LINK_REFUSED'"
                + " AND actor_id = (SELECT id FROM users WHERE firebase_uid = ?)", Long.class, MOUSSA_UID)).isZero();
    }

    @Test
    void refuse_needs_an_account() throws Exception {
        JsonNode created = createLink("{}");
        mockMvc.perform(post("/company/invite-links/by-token/" + tokenOf(created) + "/refuse"))
                .andExpect(status().is4xxClientError());
        assertThat(linkRepository.findById(UUID.fromString(created.get("linkId").asText())).orElseThrow()
                .getRevokedAt()).isNull();
    }
}

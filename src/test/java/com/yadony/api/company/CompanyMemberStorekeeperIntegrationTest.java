package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.company.events.StoreArchivedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Magasiniers dans l'équipe : invitation, changement de magasin, confirmation, appartenances, archivage du magasin. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class CompanyMemberStorekeeperIntegrationTest {

    private static final String COMPANY_UID = "uid-keeper-co";
    private static final String KEEPER_UID = "uid-keeper-kp";
    private static final String OTHER_UID = "uid-keeper-other";

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired StoreRepository storeRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired PlatformTransactionManager transactionManager;

    private UserEntity company;
    private UserEntity keeper;
    private StoreEntity paris;
    private StoreEntity lyon;

    @BeforeEach
    void setUp() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        UserEntity co = base(COMPANY_UID, "kpcompany");
        co.setGpPro(true);
        co.setBusinessName("Acme");
        co.setBusinessCountry("FR");
        company = userRepository.save(co);
        keeper = userRepository.save(base(KEEPER_UID, "kpkeeper"));
        userRepository.save(base(OTHER_UID, "kpother"));
        paris = storeRepository.saveAndFlush(store(company.getId(), "Paris 18e"));
        lyon = storeRepository.saveAndFlush(store(company.getId(), "Lyon 3e"));
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    private static StoreEntity store(UUID companyId, String name) {
        return new StoreEntity(companyId, name, "12 rue Marcadet", "Paris", "FR", new BigDecimal("48.891200"),
                new BigDecimal("2.345600"), null, "Europe/Paris", "{}");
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

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private static RequestPostProcessor asSenderOnly(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"))));
    }

    private String inviteBody(String username, String role, UUID storeId) {
        return "{\"username\":\"" + username + "\"" + (role == null ? "" : ",\"role\":\"" + role + "\"")
                + (storeId == null ? "" : ",\"storeId\":\"" + storeId + "\"") + "}";
    }

    private UUID inviteKeeper(StoreEntity store) throws Exception {
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID)).contentType(MediaType.APPLICATION_JSON)
                        .content(inviteBody("kpkeeper", "STOREKEEPER", store.getId())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("STOREKEEPER"))
                .andExpect(jsonPath("$.storeId").value(store.getId().toString()))
                .andExpect(jsonPath("$.storeName").value(store.getName()));
        return memberRepository.findAll().stream().filter(l -> l.getRole() == CompanyMemberRole.STOREKEEPER)
                .findFirst().orElseThrow().getId();
    }

    @Test
    void magasinier_invite_accepte_sans_kyc_puis_voit_son_magasin() throws Exception {
        keeper.setKycStatus(KycStatus.PENDING);
        userRepository.save(keeper);
        UUID linkId = inviteKeeper(paris);

        mockMvc.perform(get("/company/invitations").with(asSenderOnly(KEEPER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].role").value("STOREKEEPER"))
                .andExpect(jsonPath("$[0].storeName").value("Paris 18e"));
        mockMvc.perform(post("/company/invitations/" + linkId + "/accept").with(asSenderOnly(KEEPER_UID)))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/me/memberships").with(asSenderOnly(KEEPER_UID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].role").value("STOREKEEPER"))
                .andExpect(jsonPath("$[0].storeId").value(paris.getId().toString()))
                .andExpect(jsonPath("$[0].storeName").value("Paris 18e"))
                .andExpect(jsonPath("$[0].companyName").value("Acme"));
    }

    @Test
    void invitations_invalides_422_et_404() throws Exception {
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID)).contentType(MediaType.APPLICATION_JSON)
                        .content(inviteBody("kpkeeper", "STOREKEEPER", null)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("store-required-for-storekeeper"));
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID)).contentType(MediaType.APPLICATION_JSON)
                        .content(inviteBody("kpkeeper", "TRAVELER", paris.getId())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("store-not-allowed-for-traveler"));
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID)).contentType(MediaType.APPLICATION_JSON)
                        .content(inviteBody("kpkeeper", "STOREKEEPER", UUID.randomUUID())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("store-not-found"));
        assertThat(memberRepository.count()).isZero();
    }

    @Test
    void meme_personne_voyageur_et_magasinier_mais_pas_deux_fois_le_meme_role() throws Exception {
        inviteKeeper(paris);
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID)).contentType(MediaType.APPLICATION_JSON)
                        .content(inviteBody("kpkeeper", null, null)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("TRAVELER"));
        mockMvc.perform(post("/company/members").with(as(COMPANY_UID)).contentType(MediaType.APPLICATION_JSON)
                        .content(inviteBody("kpkeeper", "STOREKEEPER", lyon.getId())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("company-member-exists"));
        mockMvc.perform(get("/company/members").with(as(COMPANY_UID)))
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void societe_change_le_magasin_du_magasinier_et_refuse_celui_d_une_autre_societe() throws Exception {
        UUID linkId = inviteKeeper(paris);
        UserEntity otherCompany = base("uid-keeper-co2", "kpcompany2");
        otherCompany.setGpPro(true);
        otherCompany.setBusinessName("Globex");
        otherCompany.setBusinessCountry("FR");
        otherCompany = userRepository.save(otherCompany);
        StoreEntity foreign = storeRepository.saveAndFlush(store(otherCompany.getId(), "Chez Globex"));

        mockMvc.perform(put("/company/members/" + linkId + "/store").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"storeId\":\"" + lyon.getId() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storeId").value(lyon.getId().toString()))
                .andExpect(jsonPath("$.storeName").value("Lyon 3e"));
        assertThat(memberRepository.findById(linkId).orElseThrow().getStoreId()).isEqualTo(lyon.getId());

        mockMvc.perform(put("/company/members/" + linkId + "/store").with(as(COMPANY_UID))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"storeId\":\"" + foreign.getId() + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("store-not-found"));
        // Un autre que la société du lien : le lien est introuvable.
        mockMvc.perform(put("/company/members/" + linkId + "/store").with(as("uid-keeper-co2"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"storeId\":\"" + foreign.getId() + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("company-member-not-found"));
    }

    @Test
    void societe_confirme_ou_refuse_un_lien_en_attente_et_le_reste_est_409() throws Exception {
        CompanyMemberEntity toConfirm = pending();
        mockMvc.perform(post("/company/members/" + toConfirm.getId() + "/confirm").with(as(COMPANY_UID)))
                .andExpect(status().isNoContent());
        assertThat(memberRepository.findById(toConfirm.getId()).orElseThrow().getStatus())
                .isEqualTo(CompanyMemberStatus.ACCEPTED);
        mockMvc.perform(post("/company/members/" + toConfirm.getId() + "/confirm").with(as(COMPANY_UID)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("company-member-state"));
        mockMvc.perform(post("/company/members/" + toConfirm.getId() + "/reject").with(as(COMPANY_UID)))
                .andExpect(status().isConflict());

        CompanyMemberEntity toReject = pendingStorekeeper();
        mockMvc.perform(post("/company/members/" + toReject.getId() + "/reject").with(as(COMPANY_UID)))
                .andExpect(status().isNoContent());
        assertThat(memberRepository.findById(toReject.getId()).orElseThrow().getStatus())
                .isEqualTo(CompanyMemberStatus.REFUSED);
        // Le membre ne peut pas confirmer son propre lien : c'est la société qui décide.
        CompanyMemberEntity other = pending();
        mockMvc.perform(post("/company/members/" + other.getId() + "/confirm").with(as(KEEPER_UID)))
                .andExpect(status().isNotFound());
    }

    private CompanyMemberEntity pending() {
        memberRepository.deleteAll();
        CompanyMemberEntity l = new CompanyMemberEntity(company.getId(), keeper.getId(), OffsetDateTime.now());
        l.moveTo(CompanyMemberStatus.PENDING_CONFIRMATION, OffsetDateTime.now());
        return memberRepository.saveAndFlush(l);
    }

    private CompanyMemberEntity pendingStorekeeper() {
        memberRepository.deleteAll();
        CompanyMemberEntity l = new CompanyMemberEntity(company.getId(), keeper.getId(), OffsetDateTime.now(),
                CompanyMemberRole.STOREKEEPER, paris.getId());
        l.moveTo(CompanyMemberStatus.PENDING_CONFIRMATION, OffsetDateTime.now());
        return memberRepository.saveAndFlush(l);
    }

    @Test
    void store_archived_event_removes_only_its_storekeepers_after_commit() throws Exception {
        UUID inParis = inviteKeeper(paris);
        mockMvc.perform(post("/company/invitations/" + inParis + "/accept").with(asSenderOnly(KEEPER_UID)))
                .andExpect(status().isNoContent());
        CompanyMemberEntity inLyon = new CompanyMemberEntity(company.getId(), userRepository
                .findByFirebaseUid(OTHER_UID).orElseThrow().getId(), OffsetDateTime.now(),
                CompanyMemberRole.STOREKEEPER, lyon.getId());
        inLyon.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        memberRepository.saveAndFlush(inLyon);
        CompanyMemberEntity asTraveler = new CompanyMemberEntity(company.getId(), keeper.getId(),
                OffsetDateTime.now());
        asTraveler.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        memberRepository.saveAndFlush(asTraveler);

        new TransactionTemplate(transactionManager).executeWithoutResult(
                s -> publisher.publishEvent(new StoreArchivedEvent(company.getId(), paris.getId())));

        assertThat(memberRepository.findById(inParis).orElseThrow().getStatus()).isEqualTo(CompanyMemberStatus.REMOVED);
        assertThat(memberRepository.findById(inLyon.getId()).orElseThrow().getStatus())
                .isEqualTo(CompanyMemberStatus.ACCEPTED);
        assertThat(memberRepository.findById(asTraveler.getId()).orElseThrow().getStatus())
                .isEqualTo(CompanyMemberStatus.ACCEPTED);
        Integer audits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE action = 'COMPANY_MEMBER_REMOVED' AND entity_id = ?",
                Integer.class, inParis);
        assertThat(audits).isEqualTo(1);
    }
}

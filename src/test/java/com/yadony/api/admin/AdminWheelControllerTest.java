package com.yadony.api.admin;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.account.AdminRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Droits, contrat JSON et enregistrement de {@code /admin/rewards/wheels} sur la base de test H2 : le jsonb
 * se relit comme sur PostgreSQL (la version est écrite puis relue par {@code GET}). Le verrou consultatif
 * est PostgreSQL seulement : il est couvert par {@code WheelConfigPostgresIT}.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DisplayName("AdminWheelController : /admin/rewards/wheels")
class AdminWheelControllerTest {

    private static final String PATH = "/admin/rewards/wheels";

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired CacheManager cacheManager;

    @AfterEach
    void clean() {
        jdbc.update("delete from reward_config_versions");
        jdbc.update("delete from audit_log where action = 'WHEEL_CONFIG_UPDATED'");
        cacheManager.getCache("wheel-config").clear();
    }

    private static UsernamePasswordAuthenticationToken as(AdminRole role) {
        List<SimpleGrantedAuthority> authorities = new ArrayList<>(
                role.permissions().stream().map(p -> new SimpleGrantedAuthority(p.name())).toList());
        authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
        return new UsernamePasswordAuthenticationToken(
                new AdminPrincipal(UUID.randomUUID(), "a@yadony.test", role, false, "uid-" + role), null, authorities);
    }

    private static final String NORMAL_BODY = """
            {"active":true,"chances":4,"cooldownMinutes":120,"monthlyWinCap":3,"minAge":18,"chancesExpiryDays":30,
             "prizes":[{"type":"FEE_CODE","percent":50,"validityDays":14,"probabilityBp":1200,"audience":"ALL","active":true}]}""";

    @Test
    @DisplayName("SUPPORT : 403 sur la lecture et l'écriture")
    void support_403() throws Exception {
        mockMvc.perform(get(PATH).with(authentication(as(AdminRole.SUPPORT)))).andExpect(status().isForbidden());
        mockMvc.perform(get(PATH + "/stats").with(authentication(as(AdminRole.SUPPORT))))
                .andExpect(status().isForbidden());
        mockMvc.perform(put(PATH + "/normal").with(authentication(as(AdminRole.SUPPORT)))
                .contentType(MediaType.APPLICATION_JSON).content(NORMAL_BODY)).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("sans authentification : 401 ou 403")
    void anonymous_refused() throws Exception {
        mockMvc.perform(get(PATH)).andExpect(result ->
                assertThat(result.getResponse().getStatus()).isIn(401, 403));
    }

    @Test
    @DisplayName("GET : les six sections par défaut, roues éteintes, champs nuls absents")
    void getDefaults() throws Exception {
        mockMvc.perform(get(PATH).with(authentication(as(AdminRole.ADMIN))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.normal.active").value(false))
                .andExpect(jsonPath("$.normal.chances").value(3))
                .andExpect(jsonPath("$.normal.cooldownMinutes").value(300))
                .andExpect(jsonPath("$.normal.prizes.length()").value(4))
                .andExpect(jsonPath("$.normal.prizes[0].type").value("FEE_CODE"))
                .andExpect(jsonPath("$.normal.prizes[0].probabilityBp").value(200))
                .andExpect(jsonPath("$.normal.prizes[0].audience").value("ALL"))
                .andExpect(jsonPath("$.normal.prizes[0].id").isNotEmpty())
                .andExpect(jsonPath("$.normal.prizes[0].amount").doesNotExist())
                .andExpect(jsonPath("$.gold.active").value(false))
                .andExpect(jsonPath("$.gold.monthlyWalletWinCap").value(2))
                .andExpect(jsonPath("$.gold.prizes[0].type").value("WALLET"))
                .andExpect(jsonPath("$.gold.prizes[0].amount").value(1.0))
                .andExpect(jsonPath("$.gold.prizes[0].percent").doesNotExist())
                .andExpect(jsonPath("$.objectives.length()").value(4))
                .andExpect(jsonPath("$.objectives[1].type").value("PAYMENT_METHOD_ADDED"))
                .andExpect(jsonPath("$.objectives[1].active").value(false))
                .andExpect(jsonPath("$.goldSources[0].type").value("PARCEL_DELIVERED"))
                .andExpect(jsonPath("$.countries.length()").value(9))
                .andExpect(jsonPath("$.countries[0].callingCode").value("33"))
                .andExpect(jsonPath("$.countries[0].open").value(true))
                .andExpect(jsonPath("$.countries[0].legalStatus").value("OPEN"))
                .andExpect(jsonPath("$.countries[2].legalStatus").value("AUTHORIZATION_REQUIRED"))
                .andExpect(jsonPath("$.countries[7].country").value("US/CA"))
                .andExpect(jsonPath("$.display.maxPerDay").value(2))
                .andExpect(jsonPath("$.display.moments.length()").value(7));
    }

    @Test
    @DisplayName("PUT normal : enregistre, attribue l'id du lot, rend la section, GET la relit, audit écrit")
    void putNormalThenGet() throws Exception {
        mockMvc.perform(put(PATH + "/normal").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON).content(NORMAL_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.chances").value(4))
                .andExpect(jsonPath("$.prizes[0].id").isNotEmpty());

        mockMvc.perform(get(PATH).with(authentication(as(AdminRole.SUPER_ADMIN))))
                .andExpect(jsonPath("$.normal.active").value(true))
                .andExpect(jsonPath("$.normal.cooldownMinutes").value(120))
                .andExpect(jsonPath("$.normal.prizes.length()").value(1))
                .andExpect(jsonPath("$.gold.active").value(false));

        assertThat(jdbc.queryForObject("select count(*) from reward_config_versions where section = 'normal'",
                Integer.class)).isEqualTo(1);
        // Lecture par SQL : l'entité d'audit relit son payload jsonb, illisible sous H2.
        assertThat(jdbc.queryForObject("select count(*) from audit_log where action = 'WHEEL_CONFIG_UPDATED'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("PUT gold : le lot en solde garde son montant, le champ percent reste absent")
    void putGoldWallet() throws Exception {
        mockMvc.perform(put(PATH + "/gold").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"active":true,"chances":3,"monthlyWinCap":4,"monthlyWalletWinCap":2,"minAge":18,
                                 "chancesExpiryDays":30,"prizes":[
                                 {"type":"WALLET","amount":2.50,"probabilityBp":1000,"audience":"TRAVELER","active":true}]}"""))
                .andExpect(status().isOk());

        mockMvc.perform(get(PATH).with(authentication(as(AdminRole.ADMIN))))
                .andExpect(jsonPath("$.gold.prizes[0].amount").value(2.5))
                .andExpect(jsonPath("$.gold.prizes[0].percent").doesNotExist())
                .andExpect(jsonPath("$.gold.prizes[0].validityDays").doesNotExist());
    }

    @Test
    @DisplayName("PUT objectives, gold-sources, countries, display : réponse = la section (tableau ou objet)")
    void putOtherSections() throws Exception {
        mockMvc.perform(put(PATH + "/objectives").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"type\":\"PARCEL_SENT\",\"chances\":5,\"active\":true}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].chances").value(5));
        mockMvc.perform(put(PATH + "/gold-sources").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"type\":\"REFEREE_DELIVERED\",\"chances\":2,\"active\":false}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].active").value(false));
        mockMvc.perform(put(PATH + "/countries").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"callingCode\":\"225\",\"open\":true,\"legalStatus\":\"OPEN\",\"country\":\"XX\"}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].country").value("CI"))
                .andExpect(jsonPath("$[0].legalStatus").value("AUTHORIZATION_REQUIRED"));
        mockMvc.perform(put(PATH + "/display").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"maxPerDay":1,"laterBeforePause":2,"pauseDays":3,"moments":[
                                 {"moment":"APP_OPEN","content":"NORMAL","delaySeconds":5,"frequency":"WEEKLY","active":true}]}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.moments[0].frequency").value("WEEKLY"));

        mockMvc.perform(get(PATH).with(authentication(as(AdminRole.ADMIN))))
                .andExpect(jsonPath("$.objectives.length()").value(1))
                .andExpect(jsonPath("$.goldSources[0].type").value("REFEREE_DELIVERED"))
                .andExpect(jsonPath("$.countries[0].callingCode").value("225"))
                .andExpect(jsonPath("$.display.maxPerDay").value(1));
    }

    @Test
    @DisplayName("PUT : valeur hors bornes → 422 problem+json, code reward-settings-invalid, field = chemin")
    void invalid_422() throws Exception {
        mockMvc.perform(put(PATH + "/normal").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(NORMAL_BODY.replace("\"chances\":4", "\"chances\":11")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("reward-settings-invalid"))
                .andExpect(jsonPath("$.field").value("chances"));
        mockMvc.perform(put(PATH + "/normal").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(NORMAL_BODY.replace("\"probabilityBp\":1200", "\"probabilityBp\":10001")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.field").value("prizes[0].probabilityBp"));
        assertThat(jdbc.queryForObject("select count(*) from reward_config_versions", Integer.class)).isZero();
    }

    @Test
    @DisplayName("PUT : énumération inconnue → 422 avec le chemin ; section inconnue → 404")
    void unknownEnumAndSection() throws Exception {
        mockMvc.perform(put(PATH + "/objectives").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"type\":\"PARCEL_SENT\",\"chances\":3,\"active\":true},"
                                + "{\"type\":\"NOPE\",\"chances\":3,\"active\":true}]"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.field").value("objectives[1].type"));
        mockMvc.perform(put(PATH + "/inconnue").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
    }
}

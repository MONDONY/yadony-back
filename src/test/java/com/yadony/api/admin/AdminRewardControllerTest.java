package com.yadony.api.admin;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.account.AdminRole;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Droits, paramètres et refus de {@code /admin/rewards}. L'enregistrement réussi verrouille la ligne
 * ({@code FOR NO KEY UPDATE}, inexécutable sous H2) : il est couvert par {@link AdminRewardStatsServiceIT}.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DisplayName("AdminRewardController : /admin/rewards")
class AdminRewardControllerTest {

    private static final String VALID = """
            {"walletAmount":5.00,"discountPercent":80,"welcomePercent":100,"codeValidityMonths":6,
             "maxRewardedReferees":50,"feeDiscountEnabled":true,"monthlyBudgetEur":200.00,"budgetAlertPercent":80}""";

    @Autowired MockMvc mockMvc;

    private static UsernamePasswordAuthenticationToken as(AdminRole role) {
        List<SimpleGrantedAuthority> authorities = new ArrayList<>(
                role.permissions().stream().map(p -> new SimpleGrantedAuthority(p.name())).toList());
        authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
        return new UsernamePasswordAuthenticationToken(
                new AdminPrincipal(UUID.randomUUID(), "a@yadony.test", role, false, "uid-" + role), null, authorities);
    }

    private void assertForbiddenEverywhere(UsernamePasswordAuthenticationToken auth) throws Exception {
        mockMvc.perform(get("/admin/rewards/settings").with(authentication(auth))).andExpect(status().isForbidden());
        mockMvc.perform(put("/admin/rewards/settings").with(authentication(auth))
                .contentType(MediaType.APPLICATION_JSON).content(VALID)).andExpect(status().isForbidden());
        mockMvc.perform(get("/admin/rewards/stats").with(authentication(auth))).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("SUPPORT : 403 sur les trois routes")
    void support_403() throws Exception {
        assertForbiddenEverywhere(as(AdminRole.SUPPORT));
    }

    @Test
    @DisplayName("ROLE_ADMIN sans REWARD_MANAGE : 403 ; REWARD_MANAGE sans ROLE_ADMIN : 403")
    void missingPermissionOrRole_403() throws Exception {
        assertForbiddenEverywhere(new UsernamePasswordAuthenticationToken("uid-a", null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"), new SimpleGrantedAuthority("PROMO_MANAGE"))));
        assertForbiddenEverywhere(new UsernamePasswordAuthenticationToken("uid-b", null,
                List.of(new SimpleGrantedAuthority("REWARD_MANAGE"))));
    }

    @ParameterizedTest
    @EnumSource(value = AdminRole.class, names = {"ADMIN", "SUPER_ADMIN"})
    void adminReadsSettings(AdminRole role) throws Exception {
        mockMvc.perform(get("/admin/rewards/settings").with(authentication(as(role))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.walletAmount").value(5.0))
                .andExpect(jsonPath("$.discountPercent").value(5))
                .andExpect(jsonPath("$.feeDiscountEnabled").value(false))
                .andExpect(jsonPath("$.budgetAlertPercent").value(80));
    }

    @Test
    @DisplayName("valeur hors bornes : 422 problem+json avec le champ refusé")
    void invalidSettings_422() throws Exception {
        mockMvc.perform(put("/admin/rewards/settings").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID.replace("\"feeDiscountEnabled\":true", "\"feeDiscountEnabled\":false")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("reward-settings-invalid"))
                .andExpect(jsonPath("$.title").value("Réglage des récompenses invalide"))
                .andExpect(jsonPath("$.field").value("discountPercent"));
    }

    @Test
    @DisplayName("réglages incomplets : 422, jamais une valeur devinée")
    void missingField_422() throws Exception {
        mockMvc.perform(put("/admin/rewards/settings").with(authentication(as(AdminRole.ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"walletAmount\":5}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.field").value("feeDiscountEnabled"));
    }

    @Test
    @DisplayName("suivi : mois en cours (Paris) par défaut, mois demandé sinon, 400 si illisible")
    void statsMonth() throws Exception {
        var admin = authentication(as(AdminRole.ADMIN));
        mockMvc.perform(get("/admin/rewards/stats").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.month").value(YearMonth.now(ZoneId.of("Europe/Paris")).toString()));
        mockMvc.perform(get("/admin/rewards/stats").param("month", "2031-02").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.month").value("2031-02"))
                .andExpect(jsonPath("$.spentEur").value(0.0))
                .andExpect(jsonPath("$.codesIssued").value(0));
        mockMvc.perform(get("/admin/rewards/stats").param("month", "janvier").with(admin))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.parameter").value("month"));
    }

    @Test
    @DisplayName("suivi : un mois hors 2020-2100 est refusé comme un mois illisible, les bornes passent")
    void statsMonthOutOfRange() throws Exception {
        var admin = authentication(as(AdminRole.ADMIN));
        for (String month : new String[] {"2019-12", "2101-01", "0001-01", "+99999-01"}) {
            mockMvc.perform(get("/admin/rewards/stats").param("month", month).with(admin))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.parameter").value("month"));
        }
        for (String month : new String[] {"2020-01", "2100-12"}) {
            mockMvc.perform(get("/admin/rewards/stats").param("month", month).with(admin))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.month").value(month));
        }
    }
}

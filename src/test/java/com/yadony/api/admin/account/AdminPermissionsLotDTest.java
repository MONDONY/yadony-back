package com.yadony.api.admin.account;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lot D — deux permissions neuves pour la plateforme :
 *
 * <ul>
 *   <li>{@code NOTIFICATION_SEND} : envoi d'un broadcast de notifications.</li>
 *   <li>{@code CONFIG_MANAGE} : modification des parametres plateforme.</li>
 * </ul>
 *
 * <p>Aucune des deux ne va au support : couper les SMS, c'est couper la connexion par
 * OTP ({@code SmsOtpService:76,105}), et ecrire a tous les utilisateurs n'est pas un
 * geste de support. L'escalade reste possible au cas par cas via
 * {@code permissionOverrides}.
 */
class AdminPermissionsLotDTest {

    @Test
    void adminAndSuperAdmin_receiveBothNewPermissions() {
        Set<AdminPermission> admin = AdminPermissions.effective(AdminRole.ADMIN, Map.of());
        Set<AdminPermission> superAdmin = AdminPermissions.effective(AdminRole.SUPER_ADMIN, Map.of());

        assertThat(admin).contains(AdminPermission.NOTIFICATION_SEND, AdminPermission.CONFIG_MANAGE);
        assertThat(superAdmin).contains(AdminPermission.NOTIFICATION_SEND, AdminPermission.CONFIG_MANAGE);
    }

    @Test
    void support_receivesNeitherNewPermission() {
        Set<AdminPermission> support = AdminPermissions.effective(AdminRole.SUPPORT, Map.of());

        assertThat(support).doesNotContain(
                AdminPermission.NOTIFICATION_SEND, AdminPermission.CONFIG_MANAGE);
    }

    @Test
    void support_canReceiveConfigManageViaExplicitOverride() {
        Set<AdminPermission> support = AdminPermissions.effective(
                AdminRole.SUPPORT, Map.of("CONFIG_MANAGE", true));

        assertThat(support).contains(AdminPermission.CONFIG_MANAGE);
        assertThat(support).doesNotContain(AdminPermission.NOTIFICATION_SEND);
    }

    @Test
    void assistantManage_grantedToAdminAndSuperAdmin_neverToSupport() {
        assertThat(AdminPermissions.effective(AdminRole.ADMIN, Map.of())).contains(AdminPermission.ASSISTANT_MANAGE);
        assertThat(AdminPermissions.effective(AdminRole.SUPER_ADMIN, Map.of())).contains(AdminPermission.ASSISTANT_MANAGE);
        assertThat(AdminPermissions.effective(AdminRole.SUPPORT, Map.of())).doesNotContain(AdminPermission.ASSISTANT_MANAGE);
    }

    @Test
    void dac7Report_grantedToAdminAndSuperAdmin_neverToSupport() {
        assertThat(AdminPermissions.effective(AdminRole.ADMIN, Map.of())).contains(AdminPermission.DAC7_REPORT);
        assertThat(AdminPermissions.effective(AdminRole.SUPER_ADMIN, Map.of())).contains(AdminPermission.DAC7_REPORT);
        assertThat(AdminPermissions.effective(AdminRole.SUPPORT, Map.of())).doesNotContain(AdminPermission.DAC7_REPORT);
    }

    @Test
    void rewardManage_grantedToAdminAndSuperAdmin_neverToSupport() {
        assertThat(AdminPermissions.effective(AdminRole.ADMIN, Map.of())).contains(AdminPermission.REWARD_MANAGE);
        assertThat(AdminPermissions.effective(AdminRole.SUPER_ADMIN, Map.of())).contains(AdminPermission.REWARD_MANAGE);
        assertThat(AdminPermissions.effective(AdminRole.SUPPORT, Map.of())).doesNotContain(AdminPermission.REWARD_MANAGE);
    }

    @Test
    void enumHolds42Permissions() {
        // USER_DELETE ajoutee en tache 3 (feature/suppression-compte-admin) — 29 → 30.
        // USER_PRO_GRANT ajoutee en tache 2 du lot billing (feature/pro-saas-abonnement) — 30 → 31.
        // SUPPORT_TICKET_VIEW + SUPPORT_TICKET_MANAGE (messagerie support) — 31 → 33.
        // REPORT_DELETE (suppression des signalements, admin-reports-search-delete) — 33 → 34.
        // WALLET_ADJUST (correction de solde wallet, admin-wallet-ajustement) — 34 → 35.
        // KYC_DECIDE (décisions de la file KYC, admin-kyc-file-decisions) — 35 → 36.
        // TOPUP_CODE_MANAGE (codes de recharge du solde) — 36 → 37.
        // ASSISTANT_MANAGE (fournisseurs d'IA de l'assistant) — 37 → 38.
        // GP_PRO_REVIEW — 38 → 39. DAC7_REPORT (déclaration DAC7, lot 3b) — 39 → 40.
        // USER_PHONE_VERIFY (validation d'un numéro déclaré) — 40 → 41.
        // REWARD_MANAGE (récompenses de parrainage) — 41 → 42.
        assertThat(AdminPermission.values()).hasSize(42);
    }
}

package com.yadony.api.admin.account;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Lot B : CONTENT_REMOVE et USER_MESSAGE_MUTE ne sont pas des permissions de support. */
class AdminPermissionsLotBTest {

    @Test
    void superAdmin_hasBothNewPermissions() {
        Set<AdminPermission> perms = AdminPermissions.effective(AdminRole.SUPER_ADMIN, Map.of());
        assertThat(perms).contains(AdminPermission.CONTENT_REMOVE, AdminPermission.USER_MESSAGE_MUTE);
    }

    @Test
    void admin_hasBothNewPermissions() {
        Set<AdminPermission> perms = AdminPermissions.effective(AdminRole.ADMIN, Map.of());
        assertThat(perms).contains(AdminPermission.CONTENT_REMOVE, AdminPermission.USER_MESSAGE_MUTE);
    }

    @Test
    // Lot C : USER_MESSAGE_MUTE a ete accordee au support sur decision du proprietaire du
    // produit — il peut deja bannir, la coupure de messagerie en est l'alternative
    // proportionnee. CONTENT_REMOVE, elle, lui reste fermee.
    void support_hasNoContentRemove() {
        Set<AdminPermission> perms = AdminPermissions.effective(AdminRole.SUPPORT, Map.of());
        assertThat(perms).doesNotContain(AdminPermission.CONTENT_REMOVE);
    }

    @Test
    void support_canReceiveContentRemoveViaOverride() {
        Set<AdminPermission> perms = AdminPermissions.effective(
                AdminRole.SUPPORT, Map.of("CONTENT_REMOVE", true));
        assertThat(perms).contains(AdminPermission.CONTENT_REMOVE);
    }

    @Test
    // Etait 27 depuis le Lot C (RATING_DELETE detachee de RATING_MODERATE). Passe a 29
    // avec le Lot D, qui ajoute NOTIFICATION_SEND et CONFIG_MANAGE. Passe a 30 avec la
    // tache 3 de feature/suppression-compte-admin, qui ajoute USER_DELETE. Passe a 31
    // avec la tache 2 du lot billing (feature/pro-saas-abonnement), qui ajoute
    // USER_PRO_GRANT. Passe a 33 avec la messagerie support, qui ajoute
    // SUPPORT_TICKET_VIEW et SUPPORT_TICKET_MANAGE. Passe a 34 avec REPORT_DELETE, puis a 35
    // avec WALLET_ADJUST (correction de solde wallet), puis a 36 avec KYC_DECIDE, puis a 37 avec TOPUP_CODE_MANAGE, puis a 38 avec ASSISTANT_MANAGE.
    // GP_PRO_REVIEW — 38 → 39. DAC7_REPORT (déclaration DAC7, lot 3b) — 39 → 40. USER_PHONE_VERIFY — 40 → 41.
    // REWARD_MANAGE (récompenses de parrainage) — 41 → 42.
    void enumHasExactly42Values() {
        assertThat(AdminPermission.values()).hasSize(42);
    }
}

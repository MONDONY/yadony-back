package com.yadony.api.company;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyNotFoundException;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Appelant des contrôleurs du paquet {@code company/} : son identifiant (lu seul, sans charger l'utilisateur ni ses
 * rôles) et le drapeau des magasins.
 */
@Component
class CompanyCaller {

    private final UserRepository users;
    private final CompanyProperties properties;

    CompanyCaller(UserRepository users, CompanyProperties properties) {
        this.users = users;
        this.properties = properties;
    }

    /** Identifiant de l'appelant ; inconnu : 404 {@code problem.kyc.user-not-found}. */
    UUID currentId(String firebaseUid) {
        return currentId(firebaseUid, () -> YadonyNotFoundException.localized("problem.kyc.user-not-found"));
    }

    /** Identifiant de l'appelant ; inconnu : l'erreur propre au contrôleur. */
    UUID currentId(String firebaseUid, Supplier<? extends RuntimeException> unknown) {
        return users.findIdByFirebaseUid(firebaseUid).orElseThrow(unknown);
    }

    /** Drapeau {@code yadony.company.stores.enabled} éteint : les routes des magasins n'existent pas (404). */
    void requireStoresEnabled() {
        if (!properties.storesEnabled()) {
            throw StoreRules.storeNotFound();
        }
    }
}

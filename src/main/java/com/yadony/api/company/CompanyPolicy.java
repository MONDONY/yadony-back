package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Qui est une « société » : un GP Pro validé avec une raison sociale et un pays. Le numéro d'entreprise est
 * facultatif ; il ne sert que de preuve ({@link #hasProof}).
 */
@Component
public class CompanyPolicy {

    private final UserRepository users;

    public CompanyPolicy(UserRepository users) {
        this.users = users;
    }

    public boolean isCompany(UserEntity user) {
        return user != null && user.isGpPro()
                && notBlank(user.getBusinessName()) && notBlank(user.getBusinessCountry());
    }

    public boolean isCompany(UUID userId) {
        return userId != null && users.findById(userId).map(this::isCompany).orElse(false);
    }

    /** Provisoire : un numéro d'entreprise renseigné. Étendu avec les justificatifs. */
    public boolean hasProof(UserEntity user) {
        return user != null && notBlank(user.getBusinessRegistrationNumber());
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}

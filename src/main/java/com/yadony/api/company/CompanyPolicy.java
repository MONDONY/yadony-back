package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.gppro.CompanyProofRepository;
import com.yadony.api.gppro.CompanyProofStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Qui est une « société » : un GP Pro validé avec une raison sociale et un pays. Le numéro d'entreprise est
 * facultatif ; il ne sert que de preuve ({@link #hasProof}). Lit les justificatifs de société de {@code gppro/}
 * par leur repository (lecture seule, tolérée entre paquets).
 */
@Component
public class CompanyPolicy {

    private final UserRepository users;
    private final CompanyProofRepository proofs;

    public CompanyPolicy(UserRepository users, CompanyProofRepository proofs) {
        this.users = users;
        this.proofs = proofs;
    }

    public boolean isCompany(UserEntity user) {
        return user != null && user.isGpPro()
                && notBlank(user.getBusinessName()) && notBlank(user.getBusinessCountry());
    }

    public boolean isCompany(UUID userId) {
        return userId != null && users.findById(userId).map(this::isCompany).orElse(false);
    }

    /**
     * Justificatif de société exigé avant le premier versement : un justificatif accepté par l'admin, OU (règle
     * d'antériorité) un GP Pro validé avec un numéro d'entreprise. Un compte validé ainsi n'est jamais gelé ni
     * relancé. Sans justificatif, la société est gelée ({@code PayoutHoldReason.COMPANY_PROOF_MISSING}).
     */
    public boolean hasProof(UserEntity user) {
        if (user == null) {
            return false;
        }
        if (user.isGpPro() && notBlank(user.getBusinessRegistrationNumber())) {
            return true;
        }
        return user.getId() != null && proofs.existsByUserIdAndStatus(user.getId(), CompanyProofStatus.ACCEPTED);
    }

    /**
     * Nom affiché d'une société : sa raison sociale, sinon {@code fallback} (chaque écran garde le sien : pseudo ou
     * prénom + initiale).
     */
    static String companyName(UserEntity company, String fallback) {
        String name = company.getBusinessName();
        return notBlank(name) ? name : fallback;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}

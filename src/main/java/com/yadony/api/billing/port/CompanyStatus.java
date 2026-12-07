package com.yadony.api.billing.port;

import java.util.UUID;

/**
 * Savoir si un compte est une société, vu depuis {@code billing/}. Implémenté dans {@code company/}
 * ({@code CompanyStatusAdapter}), qui délègue à {@code CompanyPolicy} : {@code billing/} n'injecte
 * aucun service de ce paquet.
 */
public interface CompanyStatus {

    /** Vrai si ce compte est une société (GP Pro validé avec raison sociale et pays). */
    boolean isCompany(UUID userId);
}

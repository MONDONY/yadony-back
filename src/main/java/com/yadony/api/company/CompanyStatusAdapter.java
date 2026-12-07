package com.yadony.api.company;

import com.yadony.api.billing.port.CompanyStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Adaptateur du port {@link CompanyStatus} de {@code billing/} : la règle reste dans {@link CompanyPolicy}. */
@Component
public class CompanyStatusAdapter implements CompanyStatus {

    private final CompanyPolicy policy;

    public CompanyStatusAdapter(CompanyPolicy policy) {
        this.policy = policy;
    }

    @Override
    public boolean isCompany(UUID userId) {
        return policy.isCompany(userId);
    }
}

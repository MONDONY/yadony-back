package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.gppro.CompanyProofRepository;
import com.yadony.api.gppro.CompanyProofStatus;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CompanyPolicyTest {

    private final UserRepository users = Mockito.mock(UserRepository.class);
    private final CompanyProofRepository proofs = Mockito.mock(CompanyProofRepository.class);
    private final CompanyPolicy policy = new CompanyPolicy(users, proofs);

    private static UserEntity user(boolean gpPro, String name, String number, String country) {
        UserEntity u = new UserEntity();
        u.setGpPro(gpPro);
        u.setBusinessName(name);
        u.setBusinessRegistrationNumber(number);
        u.setBusinessCountry(country);
        return u;
    }

    @Test
    void gpPro_with_name_and_country_is_company() {
        assertThat(policy.isCompany(user(true, "Acme", "SIREN 123", "FR"))).isTrue();
    }

    @Test
    void gpPro_without_number_is_company() {
        UserEntity u = user(true, "Acme", null, "FR");
        assertThat(policy.isCompany(u)).isTrue();
        assertThat(policy.hasProof(u)).isFalse();
        assertThat(policy.hasProof(user(true, "Acme", "  ", "FR"))).isFalse();
        assertThat(policy.hasProof(user(true, "Acme", "SIREN 123", "FR"))).isTrue();
    }

    @Test
    void gpPro_without_name_is_not_company() {
        assertThat(policy.isCompany(user(true, null, "SIREN 123", "FR"))).isFalse();
        assertThat(policy.isCompany(user(true, "Acme", null, " "))).isFalse();
        assertThat(policy.isCompany((UserEntity) null)).isFalse();
    }

    @Test
    void not_gpPro_with_business_data_is_not_company() {
        assertThat(policy.isCompany(user(false, "Acme", "SIREN 123", "FR"))).isFalse();
    }

    @Test
    void isCompany_by_id_loads_the_user() {
        UUID id = UUID.randomUUID();
        Mockito.when(users.findById(id)).thenReturn(Optional.of(user(true, "Acme", null, "FR")));
        assertThat(policy.isCompany(id)).isTrue();
        assertThat(policy.isCompany(UUID.randomUUID())).isFalse();
    }

    @Test
    void accepted_proof_is_a_proof_even_without_number() {
        UserEntity u = user(true, "Acme", null, "CI");
        UUID id = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(u, "id", id);
        assertThat(policy.hasProof(u)).isFalse();

        Mockito.when(proofs.existsByUserIdAndStatus(id, CompanyProofStatus.ACCEPTED)).thenReturn(true);

        assertThat(policy.hasProof(u)).isTrue();
        assertThat(policy.hasProof(null)).isFalse();
    }

    @Test
    void legacy_number_counts_only_for_a_gp_pro() {
        assertThat(policy.hasProof(user(false, "Acme", "SIREN 123", "FR"))).isFalse();
    }
}

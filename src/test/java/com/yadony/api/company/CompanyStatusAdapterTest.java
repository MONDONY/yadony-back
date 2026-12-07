package com.yadony.api.company;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("CompanyStatusAdapter : le port de billing/ délègue à CompanyPolicy")
class CompanyStatusAdapterTest {

    private static final UUID USER_ID = UUID.randomUUID();

    @Mock CompanyPolicy policy;

    @Test
    @DisplayName("une société selon CompanyPolicy est une société pour billing/")
    void delegatesTrue() {
        when(policy.isCompany(USER_ID)).thenReturn(true);

        assertThat(new CompanyStatusAdapter(policy).isCompany(USER_ID)).isTrue();
    }

    @Test
    @DisplayName("un compte qui n'est pas une société reste faux")
    void delegatesFalse() {
        when(policy.isCompany(USER_ID)).thenReturn(false);

        assertThat(new CompanyStatusAdapter(policy).isCompany(USER_ID)).isFalse();
    }
}

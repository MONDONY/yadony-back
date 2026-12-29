package com.yadony.api.config;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Nouveaux numéros par pays et par heure pour les codes SMS, réglé dans le back-office (28/12/2026). */
@ExtendWith(MockitoExtension.class)
class PlatformSettingsSmsOtpCountryBurstKeyTest {

    private static final String KEY = "sms_otp_max_new_numbers_per_country_per_hour";

    @Mock PlatformSettingRepository repository;
    @Mock PlatformSettingsCache cache;
    @Mock AuditService auditService;
    @Mock(answer = org.mockito.Answers.RETURNS_DEEP_STUBS) YadonyConfigProperties config;

    PlatformSettingsService service;

    @BeforeEach
    void setUp() {
        service = new PlatformSettingsService(repository, cache, auditService, config,
                false, false, "", false);
    }

    @Test
    void ligneAbsente_defaut5() {
        when(cache.all()).thenReturn(Map.of());
        assertThat(service.smsOtpMaxNewNumbersPerCountryPerHour()).isEqualTo(5);
    }

    @Test
    void valeurEnBase_lue() {
        when(cache.all()).thenReturn(Map.of(KEY, "12"));
        assertThat(service.smsOtpMaxNewNumbersPerCountryPerHour()).isEqualTo(12);
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "0", "-5", "501"})
    void illisibleOuHorsBornes_defaut5(String raw) {
        when(cache.all()).thenReturn(Map.of(KEY, raw));
        assertThat(service.smsOtpMaxNewNumbersPerCountryPerHour()).isEqualTo(5);
    }

    @Test
    void modification_normalisee() {
        PlatformSettingEntity row = new PlatformSettingEntity(KEY, "5", PlatformSettingType.INTEGER);
        when(repository.findBySettingKey(KEY)).thenReturn(Optional.of(row));

        service.update(Map.of(PlatformSettingKey.SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR, " 20 "),
                UUID.randomUUID());

        assertThat(row.getSettingValue()).isEqualTo("20");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "501", "dix"})
    void horsBornes_refusee422(String value) {
        assertThatThrownBy(() -> service.update(
                Map.of(PlatformSettingKey.SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR, value), UUID.randomUUID()))
                .isInstanceOf(YadonyBusinessException.class)
                .hasMessageContaining("entre 1 et 500");
        verifyNoInteractions(auditService);
    }

    @Test
    void ligneManquante_vueAdminServieAvecLeDefaut() {
        when(cache.all()).thenReturn(Map.of());
        when(repository.findAll()).thenReturn(List.of());
        assertThat(service.listByKey())
                .filteredOn(v -> v.key() == PlatformSettingKey.SMS_OTP_MAX_NEW_NUMBERS_PER_COUNTRY_PER_HOUR)
                .extracting(PlatformSettingView::value)
                .containsExactly("5");
    }
}

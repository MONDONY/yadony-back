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

/** Codes de connexion par WhatsApp : pays servis et plafonds propres, réglés dans le back-office. */
@ExtendWith(MockitoExtension.class)
class PlatformSettingsWhatsAppOtpKeysTest {

    private static final String COUNTRIES = "whatsapp_otp_country_codes";
    private static final String PER_HOUR = "whatsapp_otp_max_sends_per_hour_global";
    private static final String PER_DAY = "whatsapp_otp_max_sends_per_day_global";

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
    void ligneAbsente_aucunPaysServi() {
        when(cache.all()).thenReturn(Map.of());
        assertThat(service.whatsappOtpCountryCodes()).isEmpty();
        assertThat(service.whatsappOtpCallingCode("+2250700000000")).isEmpty();
    }

    @Test
    void indicatifServi_reconnuAuDebutDuNumero() {
        when(cache.all()).thenReturn(Map.of(COUNTRIES, "225,221"));
        assertThat(service.whatsappOtpCallingCode("+2250700000000")).contains("225");
        assertThat(service.whatsappOtpCallingCode("+221701234567")).contains("221");
        assertThat(service.whatsappOtpCallingCode("+33612345678")).isEmpty();
    }

    @Test
    void saisieDesPays_normaliseeEtVideAcceptee() {
        PlatformSettingEntity row = new PlatformSettingEntity(COUNTRIES, "", PlatformSettingType.CALLING_CODES);
        when(repository.findBySettingKey(COUNTRIES)).thenReturn(Optional.of(row));

        service.update(Map.of(PlatformSettingKey.WHATSAPP_OTP_COUNTRY_CODES, "+225, 221"), UUID.randomUUID());
        assertThat(row.getSettingValue()).isEqualTo("225,221");

        service.update(Map.of(PlatformSettingKey.WHATSAPP_OTP_COUNTRY_CODES, " "), UUID.randomUUID());
        assertThat(row.getSettingValue()).isEmpty();
    }

    @Test
    void plafonds_defauts100Et250() {
        when(cache.all()).thenReturn(Map.of());
        assertThat(service.whatsappOtpMaxSendsPerHourGlobal()).isEqualTo(100);
        assertThat(service.whatsappOtpMaxSendsPerDayGlobal()).isEqualTo(250);
    }

    @Test
    void plafonds_valeursEnBaseLues() {
        when(cache.all()).thenReturn(Map.of(PER_HOUR, "40", PER_DAY, "2000"));
        assertThat(service.whatsappOtpMaxSendsPerHourGlobal()).isEqualTo(40);
        assertThat(service.whatsappOtpMaxSendsPerDayGlobal()).isEqualTo(2000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "0", "-5", "10001"})
    void plafonds_illisiblesOuHorsBornes_defauts(String raw) {
        when(cache.all()).thenReturn(Map.of(PER_HOUR, raw, PER_DAY, raw));
        assertThat(service.whatsappOtpMaxSendsPerHourGlobal()).isEqualTo(100);
        assertThat(service.whatsappOtpMaxSendsPerDayGlobal()).isEqualTo(250);
    }

    @Test
    void plafonds_modificationNormalisee() {
        PlatformSettingEntity hour = new PlatformSettingEntity(PER_HOUR, "100", PlatformSettingType.INTEGER);
        PlatformSettingEntity day = new PlatformSettingEntity(PER_DAY, "250", PlatformSettingType.INTEGER);
        when(repository.findBySettingKey(PER_HOUR)).thenReturn(Optional.of(hour));
        when(repository.findBySettingKey(PER_DAY)).thenReturn(Optional.of(day));

        service.update(Map.of(PlatformSettingKey.WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL, " 60 ",
                PlatformSettingKey.WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL, "2000"), UUID.randomUUID());

        assertThat(hour.getSettingValue()).isEqualTo("60");
        assertThat(day.getSettingValue()).isEqualTo("2000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "dix", "10001"})
    void plafonds_horsBornes_refuses422(String value) {
        assertThatThrownBy(() -> service.update(
                Map.of(PlatformSettingKey.WHATSAPP_OTP_MAX_SENDS_PER_HOUR_GLOBAL, value), UUID.randomUUID()))
                .isInstanceOf(YadonyBusinessException.class).hasMessageContaining("entre 1 et 1000");
        assertThatThrownBy(() -> service.update(
                Map.of(PlatformSettingKey.WHATSAPP_OTP_MAX_SENDS_PER_DAY_GLOBAL, value), UUID.randomUUID()))
                .isInstanceOf(YadonyBusinessException.class).hasMessageContaining("entre 1 et 10000");
        verifyNoInteractions(auditService);
    }

    @Test
    void lignesManquantes_vueAdminServieAvecLesDefauts() {
        when(cache.all()).thenReturn(Map.of());
        when(repository.findAll()).thenReturn(List.of());
        assertThat(service.listByKey())
                .filteredOn(v -> v.key().key().startsWith("whatsapp_otp_"))
                .extracting(PlatformSettingView::value)
                .containsExactly("", "100", "250");
    }
}

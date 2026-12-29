package com.yadony.api.admin;

import com.yadony.api.smsotp.SmsOtpCountryBurstEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.matches;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Alerte « rafale de nouveaux numéros vers un pays » (pompage de SMS du 28/12/2026). */
@DisplayName("SmsOtpCountryBurstAlertListener")
class SmsOtpCountryBurstAlertListenerTest {

    private final AdminAlertEscalator alerts = mock(AdminAlertEscalator.class);
    private final SmsOtpCountryBurstAlertListener listener = new SmsOtpCountryBurstAlertListener(alerts);

    @Test
    @DisplayName("rafale → alerte CRITICAL, une par pays et par jour, qui nomme l'indicatif et le réglage")
    void burst_raisesCriticalAlert() {
        listener.onCountryBurst(new SmsOtpCountryBurstEvent("225", 5, 5, 1));

        verify(alerts).raiseOnce(matches("SMS_OTP_COUNTRY_225_\\d{4}-\\d{2}-\\d{2}"), eq("CRITICAL"),
                argThat(detail -> detail.contains("+225") && detail.contains("5 nouveaux numéros en 1 h")
                        && detail.contains("Paramètres")),
                argThat(ctx -> "225".equals(ctx.get("callingCode"))
                        && Long.valueOf(5).equals(ctx.get("unverifiedNumbers"))
                        && Integer.valueOf(5).equals(ctx.get("threshold"))
                        && Integer.valueOf(1).equals(ctx.get("windowHours"))));
    }

    @Test
    @DisplayName("alerte en échec → rien ne remonte au demandeur")
    void alertFailure_neverThrows() {
        when(alerts.raiseOnce(anyString(), anyString(), anyString(), anyMap()))
                .thenThrow(new IllegalStateException("base indisponible"));

        assertThatCode(() -> listener.onCountryBurst(new SmsOtpCountryBurstEvent("225", 5, 5, 1)))
                .doesNotThrowAnyException();
    }
}

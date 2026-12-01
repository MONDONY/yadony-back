package com.yadony.api.common.customs;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.customs.CustomsValuePolicy.Assessment;
import com.yadony.api.payments.currency.ExchangeRateService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CustomsValuePolicyTest {

    private final ExchangeRateService rates = mock(ExchangeRateService.class);
    private final CustomsValuePolicy policy = new CustomsValuePolicy(rates);

    private Assessment assessWith(String amount, String currency, String eur) {
        BigDecimal value = new BigDecimal(amount);
        when(rates.toEurPivot(value, currency)).thenReturn(new BigDecimal(eur));
        return policy.assess(value, currency);
    }

    @Test
    void assess_null_amount_returns_null() {
        assertThat(policy.assess(null, "EUR")).isNull();
        verifyNoInteractions(rates);
    }

    @Test
    void assess_500_euros_is_not_high_value() {
        Assessment a = assessWith("500", "EUR", "500.0000");

        assertThat(a.highValue()).isFalse();
        assertThat(a.eur()).isEqualByComparingTo("500");
        assertThat(a.amount()).isEqualByComparingTo("500");
        assertThat(a.currency()).isEqualTo("EUR");
    }

    @Test
    void assess_500_01_euros_is_high_value() {
        Assessment a = assessWith("500.01", "EUR", "500.0100");

        assertThat(a.highValue()).isTrue();
    }

    @Test
    void assess_xof_uses_exact_eur_not_rounded_threshold() {
        Assessment below = assessWith("327979", "XOF", "499.9981");
        Assessment above = assessWith("327990", "XOF", "500.0149");

        assertThat(below.highValue()).isFalse();
        assertThat(above.highValue()).isTrue();
    }

    @Test
    void requireAcknowledgement_high_value_without_ack_throws_422_customs_risk_not_acknowledged() {
        Assessment high = new Assessment(new BigDecimal("600"), "EUR", new BigDecimal("600.0000"), true);

        assertThatThrownBy(() -> policy.requireAcknowledgement(high, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo("customs-risk-not-acknowledged");
                });
        assertThatThrownBy(() -> policy.requireAcknowledgement(high, false))
                .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    void requireAcknowledgement_high_value_with_ack_passes() {
        Assessment high = new Assessment(new BigDecimal("600"), "EUR", new BigDecimal("600.0000"), true);

        assertThatCode(() -> policy.requireAcknowledgement(high, true)).doesNotThrowAnyException();
    }

    @Test
    void requireAcknowledgement_low_value_without_ack_passes() {
        Assessment low = new Assessment(new BigDecimal("50"), "EUR", new BigDecimal("50.0000"), false);

        assertThatCode(() -> policy.requireAcknowledgement(low, null)).doesNotThrowAnyException();
        assertThatCode(() -> policy.requireAcknowledgement(low, false)).doesNotThrowAnyException();
    }

    @Test
    void requireAcknowledgement_null_assessment_passes() {
        assertThatCode(() -> policy.requireAcknowledgement(null, null)).doesNotThrowAnyException();
    }

    @Test
    void assess_propagates_exchange_rate_missing() {
        YadonyBusinessException missing = new YadonyBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                ExchangeRateService.RATE_MISSING_CODE, "Taux manquant", "Taux manquant");
        when(rates.toEurPivot(any(), any())).thenThrow(missing);

        assertThatThrownBy(() -> policy.assess(new BigDecimal("10"), "ZZZ"))
                .isSameAs(missing);
    }
}

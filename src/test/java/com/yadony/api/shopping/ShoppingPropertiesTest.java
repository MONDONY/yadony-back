package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ShoppingPropertiesTest {

    @Test
    void requireEnabled_off_throws404FeatureDisabled() {
        var properties = new ShoppingProperties(false, 2, 60, 30, 10, 25, true, true);

        assertThatThrownBy(properties::requireEnabled)
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
                });
    }

    @Test
    void requireEnabled_on_passes() {
        assertThatCode(() -> new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true).requireEnabled())
                .doesNotThrowAnyException();
    }

    /** Fourchette « Autre site » mal réglée : démarrage refusé plutôt qu'une fenêtre de livraison fausse. */
    @Test
    void unknownMerchantRange_outOfBoundsOrInverted_refused() {
        assertThatThrownBy(() -> new ShoppingProperties(true, 2, 60, 30, 0, 25, true, true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ShoppingProperties(true, 2, 60, 30, 10, 61, true, true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ShoppingProperties(true, 2, 60, 30, 20, 10, true, true))
                .isInstanceOf(IllegalStateException.class);
    }
}

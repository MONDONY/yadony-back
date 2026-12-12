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
        var properties = new ShoppingProperties(false, 2, 60, 30);

        assertThatThrownBy(properties::requireEnabled)
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
                });
    }

    @Test
    void requireEnabled_on_passes() {
        assertThatCode(() -> new ShoppingProperties(true, 2, 60, 30).requireEnabled()).doesNotThrowAnyException();
    }
}

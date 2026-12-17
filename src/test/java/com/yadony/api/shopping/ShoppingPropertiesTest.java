package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.http.HttpStatus;

import java.util.Map;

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

    /** Espèces à la livraison fermées sans réglage (lot 4), formulaire classique ouvert : défauts du record. */
    @Test
    void defaults_cashClosed_classicPathOpen() {
        ShoppingProperties properties = new Binder(new MapConfigurationPropertySource(
                Map.of("yadony.shopping.enabled", "true")))
                .bind("yadony.shopping", ShoppingProperties.class).get();

        assertThat(properties.cashAllowed()).isFalse();
        assertThat(properties.classicPathEnabled()).isTrue();
    }

    /**
     * CFG-06 : marge avant le départ hors de [0 ; 365] refusée au démarrage. Négative, elle ferait lister des trajets
     * qui partent avant la livraison et accepter une livraison après le départ.
     */
    @Test
    void minDaysBeforeDeparture_outOfBounds_refusedAtStartup() {
        for (int refused : new int[]{-1, -30, 366, Integer.MAX_VALUE}) {
            assertThatThrownBy(() -> new ShoppingProperties(true, refused, 60, 30, 10, 25, true, true))
                    .as(String.valueOf(refused))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("min-days-before-departure");
        }
        for (int accepted : new int[]{0, 2, 365}) {
            assertThatCode(() -> new ShoppingProperties(true, accepted, 60, 30, 10, 25, true, true))
                    .as(String.valueOf(accepted)).doesNotThrowAnyException();
        }
        // Par la liaison des réglages (YADONY_SHOPPING_MIN_DAYS=-3) : le démarrage échoue.
        assertThatThrownBy(() -> new Binder(new MapConfigurationPropertySource(
                Map.of("yadony.shopping.min-days-before-departure", "-3")))
                .bind("yadony.shopping", ShoppingProperties.class).get())
                .hasRootCauseInstanceOf(IllegalStateException.class);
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

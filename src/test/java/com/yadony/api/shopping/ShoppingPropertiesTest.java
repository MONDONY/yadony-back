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

    /**
     * Filtre des comptes par le drapeau PostHog : éteint par défaut, sans clé, hôte européen. Un déploiement sans les
     * variables garde le comportement d'avant (tout compte quand le shopping est allumé, aucun appel PostHog).
     */
    @Test
    void posthogGate_defaults_offWithoutKeyOnEuHost() {
        ShoppingProperties bound = new Binder(new MapConfigurationPropertySource(
                Map.of("yadony.shopping.enabled", "true")))
                .bind("yadony.shopping", ShoppingProperties.class).get();
        ShoppingProperties legacy = new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true);

        for (ShoppingProperties properties : new ShoppingProperties[]{bound, legacy}) {
            assertThat(properties.posthogGateEnabled()).isFalse();
            assertThat(properties.posthogProjectKey()).isEmpty();
            assertThat(properties.posthogHost()).isEqualTo("https://eu.i.posthog.com");
        }
    }

    /** Clé et hôte lus des variables : espaces retirés, barre finale de l'hôte retirée, hôte vide = hôte européen. */
    @Test
    void posthogGate_boundFromVariables_normalized() {
        ShoppingProperties properties = new Binder(new MapConfigurationPropertySource(Map.of(
                "yadony.shopping.posthog-gate-enabled", "true",
                "yadony.shopping.posthog-project-key", "  phc_cle_projet  ",
                "yadony.shopping.posthog-host", " https://us.i.posthog.com/ ")))
                .bind("yadony.shopping", ShoppingProperties.class).get();

        assertThat(properties.posthogGateEnabled()).isTrue();
        assertThat(properties.posthogProjectKey()).isEqualTo("phc_cle_projet");
        assertThat(properties.posthogHost()).isEqualTo("https://us.i.posthog.com");

        ShoppingProperties blankHost = new Binder(new MapConfigurationPropertySource(Map.of(
                "yadony.shopping.posthog-host", "  ")))
                .bind("yadony.shopping", ShoppingProperties.class).get();
        assertThat(blankHost.posthogHost()).isEqualTo("https://eu.i.posthog.com");
    }

    /** La clé de projet PostHog n'apparaît jamais dans la représentation texte (journaux, rapports d'erreur). */
    @Test
    void toString_neverShowsTheProjectKey() {
        ShoppingProperties properties = new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true, true,
                "phc_cle_secrete_de_test", "https://eu.i.posthog.com");

        assertThat(properties.toString()).doesNotContain("phc_cle_secrete_de_test").contains("posthogGateEnabled=true");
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

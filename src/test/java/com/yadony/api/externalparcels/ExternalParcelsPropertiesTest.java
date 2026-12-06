package com.yadony.api.externalparcels;

import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Réglages des colis hors Yadony : défauts, application.yml (éteint), profil test (allumé) et refus 404. */
class ExternalParcelsPropertiesTest {

    private static Binder binderOf(String... yamlFiles) throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        for (String file : yamlFiles) {
            List<PropertySource<?>> loaded = new org.springframework.boot.env.YamlPropertySourceLoader()
                    .load(file, new ClassPathResource(file));
            for (PropertySource<?> ps : loaded) sources.addFirst(ps);
        }
        return new Binder(ConfigurationPropertySources.from(sources),
                new PropertySourcesPlaceholdersResolver(sources));
    }

    @Test
    void defaultsBindWithoutAnyConfiguration() {
        Binder binder = new Binder(ConfigurationPropertySources.from(new MapPropertySource("vide", Map.of())));
        ExternalParcelsProperties props = binder.bindOrCreate("yadony.external-parcels",
                ExternalParcelsProperties.class);

        assertThat(props.enabled()).isFalse();
        assertThat(props.maxPerTrip()).isEqualTo(50);
        assertThat(props.deliveryQuestionDelay()).isEqualTo(Duration.ofHours(24));
        assertThat(props.retention()).isEqualTo(Duration.ofDays(365));
        assertThat(props.publicBaseUrl()).isEqualTo("https://yadony.com");
        assertThat(props.appDownloadUrl()).isEqualTo("https://yadony.com/app");
        assertThat(props.cron()).isNotBlank();
    }

    @Test
    void trackingUrl_joinsBaseAndTokenWithoutDoubleSlash() {
        ExternalParcelsProperties plain = new ExternalParcelsProperties(true, 50, Duration.ofHours(24),
                Duration.ofDays(365), "https://yadony.com", "https://yadony.com/app", "0 0/15 * * * *");
        ExternalParcelsProperties slash = new ExternalParcelsProperties(true, 50, Duration.ofHours(24),
                Duration.ofDays(365), "https://yadony.com/", "https://yadony.com/app", "0 0/15 * * * *");

        assertThat(plain.trackingUrl("abc")).isEqualTo("https://yadony.com/c/abc");
        assertThat(slash.trackingUrl("abc")).isEqualTo("https://yadony.com/c/abc");
    }

    @Test
    void mainApplicationYmlKeepsTheFlagOff() throws IOException {
        ExternalParcelsProperties props = binderOf("application.yml")
                .bindOrCreate("yadony.external-parcels", ExternalParcelsProperties.class);

        assertThat(props.enabled()).isFalse();
        assertThat(props.maxPerTrip()).isEqualTo(50);
        assertThat(props.retention()).isEqualTo(Duration.ofDays(365));
    }

    @Test
    void testProfileTurnsTheFlagOnWithoutScheduler() throws IOException {
        ExternalParcelsProperties props = binderOf("application.yml", "application-test.yml")
                .bindOrCreate("yadony.external-parcels", ExternalParcelsProperties.class);

        assertThat(props.enabled()).isTrue();
        assertThat(props.cron()).isEqualTo("-");
    }

    @Test
    void requireEnabled_whenOff_throwsFeatureDisabled404() {
        ExternalParcelsProperties off = new ExternalParcelsProperties(false, 50, Duration.ofHours(24),
                Duration.ofDays(365), "https://yadony.com", "https://yadony.com/app", "-");

        assertThatThrownBy(off::requireEnabled).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(e.getErrorCode()).isEqualTo("feature-disabled");
        });
    }

    @Test
    void requireEnabled_whenOn_doesNothing() {
        ExternalParcelsProperties on = new ExternalParcelsProperties(true, 50, Duration.ofHours(24),
                Duration.ofDays(365), "https://yadony.com", "https://yadony.com/app", "-");

        assertThatCode(on::requireEnabled).doesNotThrowAnyException();
    }
}

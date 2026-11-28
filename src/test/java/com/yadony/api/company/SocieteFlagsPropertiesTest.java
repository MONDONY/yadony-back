package com.yadony.api.company;

import static org.assertj.core.api.Assertions.assertThat;

import com.yadony.api.travelerstatus.WeeklyCapProperties;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** Les drapeaux société et plafond hebdomadaire se lient avec leurs valeurs par défaut et celles du profil test. */
class SocieteFlagsPropertiesTest {

    private static Binder binderOf(String... yamlFiles) throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        // Le dernier fichier est le plus prioritaire (comme un profil par-dessus application.yml).
        for (String file : yamlFiles) {
            List<PropertySource<?>> loaded = new YamlPropertySourceLoader().load(file, new ClassPathResource(file));
            for (PropertySource<?> ps : loaded) sources.addFirst(ps);
        }
        return new Binder(ConfigurationPropertySources.from(sources),
                new PropertySourcesPlaceholdersResolver(sources));
    }

    @Test
    void defaultsBindWithoutAnyConfiguration() {
        Binder binder = new Binder(ConfigurationPropertySources.from(
                new MapPropertySource("vide", java.util.Map.of())));
        WeeklyCapProperties cap = binder.bindOrCreate("yadony.weekly-cap", WeeklyCapProperties.class);
        CompanyProperties company = binder.bindOrCreate("yadony.company", CompanyProperties.class);

        assertThat(cap.enabled()).isFalse();
        assertThat(cap.limit()).isEqualTo(3);
        assertThat(cap.effectiveFrom()).isNull();
        assertThat(company.carrierDeadlineHours()).isEqualTo(48);
        assertThat(company.proofReminderDays()).isEqualTo(7);
    }

    @Test
    void mainApplicationYmlKeepsTheFlagOffWithoutEffectiveDate() throws IOException {
        Binder binder = binderOf("application.yml");
        WeeklyCapProperties cap = binder.bindOrCreate("yadony.weekly-cap", WeeklyCapProperties.class);
        assertThat(cap.enabled()).isFalse();
        assertThat(cap.limit()).isEqualTo(3);
        assertThat(cap.effectiveFrom()).isNull();
    }

    @Test
    void testProfileTurnsTheCapOn() throws IOException {
        Binder binder = binderOf("application.yml", "application-test.yml");
        WeeklyCapProperties cap = binder.bindOrCreate("yadony.weekly-cap", WeeklyCapProperties.class);
        CompanyProperties company = binder.bindOrCreate("yadony.company", CompanyProperties.class);

        assertThat(cap.enabled()).isTrue();
        assertThat(cap.limit()).isEqualTo(3);
        assertThat(cap.effectiveFrom()).isEqualTo(LocalDate.of(2000, 1, 1));
        assertThat(company.carrierDeadlineHours()).isEqualTo(48);
        assertThat(company.proofReminderDays()).isEqualTo(7);
    }
}

package com.yadony.api.travelerstatus;

import java.time.LocalDate;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Plafond hebdomadaire de trajets publiés. Détecté par {@code @ConfigurationPropertiesScan}.
 * Éteint par défaut ; {@code effectiveFrom} vide = jamais actif.
 */
@ConfigurationProperties(prefix = "yadony.weekly-cap")
public record WeeklyCapProperties(@DefaultValue("false") boolean enabled, @DefaultValue("3") int limit,
                                  LocalDate effectiveFrom) {
}

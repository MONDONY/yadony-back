package com.yadony.api.company;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Réglages des sociétés et de leurs porteurs. Détecté par {@code @ConfigurationPropertiesScan}. */
@ConfigurationProperties(prefix = "yadony.company")
public record CompanyProperties(@DefaultValue("48") int carrierDeadlineHours,
                                @DefaultValue("7") int proofReminderDays,
                                @DefaultValue("7") int invitationCooldownDays,
                                @DefaultValue("50") int maxPendingInvitations) {
}

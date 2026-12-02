package com.yadony.api.config.events;

/** Le partage de numéro dans le chat vient d'être allumé ou éteint (réglage plateforme). */
public record ChatPhoneSharingChangedEvent(boolean enabled) {}

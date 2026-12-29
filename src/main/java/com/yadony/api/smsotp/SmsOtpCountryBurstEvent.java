package com.yadony.api.smsotp;

/**
 * Trop de nouveaux numéros d'un même pays ont demandé un code SMS sans en valider aucun : pompage
 * probable. Les numéros sans compte de ce pays sont refusés, les autres envois continuent. Écouté
 * par le package {@code admin}, qui lève l'alerte du back-office.
 *
 * @param callingCode       indicatif sans « + »
 * @param unverifiedNumbers numéros différents sans code validé sur la fenêtre
 * @param threshold         plafond atteint sur cette fenêtre
 * @param windowHours       fenêtre glissante : 1 ou 24 heures
 */
public record SmsOtpCountryBurstEvent(String callingCode, long unverifiedNumbers, int threshold, int windowHours) {
}

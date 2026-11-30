package com.yadony.api.payments.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Corps (optionnel) du {@code POST /payments/connect/account}.
 *
 * @param accountToken identifiant de l'account token Stripe v2 créé par l'application avec la
 *                     clé publiable. Obligatoire pour les pays qui exigent la configuration
 *                     marchande (US, Canada) ; ignoré ailleurs. Absent ou {@code null} = pas de
 *                     token ; une chaîne vide ou contenant autre chose que des lettres, des
 *                     chiffres et {@code _} est refusée.
 */
public record CreateConnectAccountRequest(
        @Size(max = 255)
        @Pattern(regexp = "[A-Za-z0-9_]+")
        String accountToken
) {
}

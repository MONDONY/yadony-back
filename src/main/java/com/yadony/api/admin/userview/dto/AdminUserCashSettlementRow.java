package com.yadony.api.admin.userview.dto;

import com.yadony.api.admin.userview.dto.AdminUserOverviewResponse.MoneyAmount;

import java.time.Instant;
import java.util.UUID;

/**
 * Un colis réglé en espèces, de la main à la main : aucune ligne {@code payments} n'existe, seule la
 * commission du voyageur passe par Yadony. {@code id} est celui du colis, {@code role} vaut {@code SENDER}
 * ou {@code TRAVELER}, {@code status} est le statut du colis.
 *
 * @param amount           net du voyageur ; {@code null} si inconnu
 * @param commissionCents  commission réellement prélevée, en centièmes de la devise du colis ; {@code null}
 *                         avant le prélèvement et pour les colis antérieurs à V348 (jamais 0)
 * @param commissionStatus statut de la commission ; {@code null} si elle n'a jamais été demandée
 * @param chargedVia       {@code WALLET} ou {@code CARD} ; {@code null} avant le prélèvement
 */
public record AdminUserCashSettlementRow(
        UUID id,
        String trackingNumber,
        String corridor,
        String role,
        String status,
        Instant createdAt,
        MoneyAmount amount,
        Long commissionCents,
        String commissionStatus,
        String chargedVia
) {}

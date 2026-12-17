package com.yadony.api.matching.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

/**
 * Nouvelle capacité TOTALE du trajet, en kilos. Le voyageur l'augmente pour pouvoir accepter une demande
 * plus lourde que les kilos restants ; les kilos déjà pris par les colis acceptés restent pris.
 */
public record IncreaseCapacityRequest(
        @NotNull @DecimalMin(value = "0.1", message = "{validation.trip.capacity.min}") BigDecimal totalKg) {}

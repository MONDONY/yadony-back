package com.yadony.api.company.dto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/**
 * Création ou modification d'un magasin. Les horaires et le téléphone sont validés par le service
 * ({@code store-hours-invalid}, {@code store-phone-invalid}), le fuseau aussi ({@code store-timezone-invalid}).
 */
public record StoreRequest(
        @NotBlank @Size(max = 80) String name,
        @NotBlank @Size(max = 500) String addressLabel,
        @NotBlank @Size(max = 120) String city,
        @NotBlank @Pattern(regexp = "^[A-Za-z]{2}$") String country,
        @NotNull @DecimalMin("-90") @DecimalMax("90") BigDecimal lat,
        @NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal lng,
        @Size(max = 20) String phoneE164,
        @NotBlank @Size(max = 64) String timezone,
        JsonNode openingHours) {}

package com.yadony.api.company.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.UUID;

/** Un magasin vu par sa société (téléphone compris). */
public record StoreResponse(UUID id, String name, String addressLabel, String city, String country,
                            BigDecimal lat, BigDecimal lng, String phoneE164, String timezone,
                            JsonNode openingHours, String status, boolean openNow, String nextChangeLabel) {}

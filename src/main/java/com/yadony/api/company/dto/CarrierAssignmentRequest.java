package com.yadony.api.company.dto;

import java.util.UUID;

/** Porteur à associer au trajet ; {@code null} le retire (la société redevient le voyageur). */
public record CarrierAssignmentRequest(UUID carrierId) {}

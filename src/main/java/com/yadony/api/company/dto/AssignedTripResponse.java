package com.yadony.api.company.dto;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

/**
 * Un trajet confié au porteur (« mes trajets assignés ») : de quoi s'y retrouver et scanner, jamais de numéro
 * de téléphone (ni de la société, ni des expéditeurs).
 */
public record AssignedTripResponse(UUID announcementId, UUID companyId, String companyName,
                                   String departureCity, String arrivalCity, LocalDate departureDate,
                                   @JsonFormat(pattern = "HH:mm") LocalTime departureTime,
                                   String departureTimezone, String status, String transportMode,
                                   String pickupAddressLabel, String deliveryAddressLabel) {}

package com.yadony.api.company.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.yadony.api.matching.AnnouncementEntity;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

/**
 * Un trajet confié au porteur (« mes trajets assignés », et en tête de son détail) : de quoi s'y retrouver et
 * scanner, jamais de numéro de téléphone (ni de la société, ni des expéditeurs).
 */
public record AssignedTripResponse(UUID announcementId, UUID companyId, String companyName,
                                   String departureCity, String arrivalCity, LocalDate departureDate,
                                   @JsonFormat(pattern = "HH:mm") LocalTime departureTime,
                                   String departureTimezone, String status, String transportMode,
                                   String pickupAddressLabel, String deliveryAddressLabel) {

    /** Le trajet tel que le voit son porteur ; {@code companyName} nul si la société est introuvable. */
    public static AssignedTripResponse of(AnnouncementEntity trip, String companyName) {
        return new AssignedTripResponse(trip.getId(), trip.getTravelerId(), companyName,
                trip.getDepartureCity(), trip.getArrivalCity(), trip.getDepartureDate(), trip.getDepartureTime(),
                trip.getTimezone(), trip.getStatus().name(),
                trip.getTransportMode() == null ? null : trip.getTransportMode().name(),
                trip.getPickupAddressLabel(), trip.getDeliveryAddressLabel());
    }
}

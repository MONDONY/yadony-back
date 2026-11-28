package com.yadony.api.matching;

import com.yadony.api.matching.dto.AddressDto;
import com.yadony.api.matching.dto.AnnouncementRequest;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Voyage à étapes d'une société : un seul porteur, le même pour chaque étape. */
class TripGroupServiceCarrierTest {

    private static AnnouncementRequest leg(String from, String to, UUID carrierId) {
        AnnouncementRequest base = new AnnouncementRequest(from, to, LocalDate.of(2026, 12, 10), LocalTime.NOON,
                null, new AddressDto(from, 48.8, 2.3), new AddressDto(to, 5.3, -4.0),
                new BigDecimal("10"), new BigDecimal("5"), TransportMode.PLANE, null, null, null, null, null, null,
                null, null, null, null, null, "EUR");
        return carrierId == null ? base : base.withCarrierId(carrierId);
    }

    @Test
    void the_first_carrier_given_applies_to_every_leg() {
        UUID carrier = UUID.randomUUID();

        List<AnnouncementRequest> legs = TripGroupService.sameCarrierForAllLegs(List.of(
                leg("Paris", "Casablanca", null), leg("Casablanca", "Dakar", carrier), leg("Dakar", "Bamako", null)));

        assertThat(legs).extracting(AnnouncementRequest::carrierId).containsOnly(carrier);
        assertThat(legs).extracting(AnnouncementRequest::arrivalCity).containsExactly("Casablanca", "Dakar", "Bamako");
    }

    @Test
    void without_carrier_the_legs_are_unchanged() {
        List<AnnouncementRequest> legs = List.of(leg("Paris", "Casablanca", null), leg("Casablanca", "Dakar", null));

        assertThat(TripGroupService.sameCarrierForAllLegs(legs)).isSameAs(legs);
    }
}

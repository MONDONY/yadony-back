package com.yadony.api.company;

import com.yadony.api.matching.AnnouncementEntity;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CarrierStatesTest {

    /** Samedi 28/11/2026 11:00 à Paris. */
    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");

    private static AnnouncementEntity departingOn(LocalDate date, LocalTime time) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(UUID.randomUUID());
        a.setDepartureDate(date);
        a.setDepartureTime(time);
        a.setTimezone("Europe/Paris");
        return a;
    }

    @Test
    void a_trip_with_a_carrier_is_assigned_even_if_the_creator_is_no_longer_a_company() {
        AnnouncementEntity a = departingOn(LocalDate.of(2026, 11, 29), LocalTime.NOON);
        ReflectionTestUtils.setField(a, "carrierId", UUID.randomUUID());

        assertThat(CarrierStates.of(a, true, NOW, 48)).isEqualTo(CarrierState.ASSIGNED);
        assertThat(CarrierStates.of(a, false, NOW, 48)).isEqualTo(CarrierState.ASSIGNED);
    }

    @Test
    void an_ordinary_trip_has_no_carrier_state() {
        assertThat(CarrierStates.of(departingOn(LocalDate.of(2026, 12, 20), LocalTime.NOON), false, NOW, 48))
                .isNull();
    }

    @Test
    void a_company_trip_departing_after_the_deadline_is_pending() {
        // Lundi 30/11 11:01 Paris = 48 h 01 après maintenant.
        assertThat(CarrierStates.of(departingOn(LocalDate.of(2026, 11, 30), LocalTime.of(11, 1)), true, NOW, 48))
                .isEqualTo(CarrierState.PENDING);
    }

    @Test
    void a_company_trip_departing_within_48h_falls_back_on_the_company() {
        assertThat(CarrierStates.of(departingOn(LocalDate.of(2026, 11, 30), LocalTime.of(11, 0)), true, NOW, 48))
                .isEqualTo(CarrierState.COMPANY_FALLBACK);
        assertThat(CarrierStates.of(departingOn(LocalDate.of(2026, 11, 27), LocalTime.NOON), true, NOW, 48))
                .isEqualTo(CarrierState.COMPANY_FALLBACK);
    }

    @Test
    void a_trip_without_departure_time_counts_from_the_start_of_its_day() {
        assertThat(CarrierStates.of(departingOn(LocalDate.of(2026, 11, 30), null), true, NOW, 48))
                .isEqualTo(CarrierState.COMPANY_FALLBACK);
        assertThat(CarrierStates.of(departingOn(LocalDate.of(2026, 12, 1), null), true, NOW, 48))
                .isEqualTo(CarrierState.PENDING);
    }

    @Test
    void a_trip_the_company_already_left_on_falls_back_on_the_company() {
        AnnouncementEntity a = departingOn(LocalDate.of(2026, 12, 20), LocalTime.NOON);
        a.setDepartedAt(OffsetDateTime.parse("2026-11-28T09:00:00Z"));

        assertThat(CarrierStates.of(a, true, NOW, 48)).isEqualTo(CarrierState.COMPANY_FALLBACK);
    }
}

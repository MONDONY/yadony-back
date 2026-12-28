package com.yadony.api.matching;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** Un trajet n'est annoncé qu'une fois par couple villes + date de départ (V451). */
class AnnouncementAnnouncedTripTest {

    @Test
    void tripCreatedPublished_isAlreadyAnnounced() {
        AnnouncementEntity trip = trip(AnnouncementStatus.ACTIVE);

        trip.stampPublishedAtOnCreate();

        assertThat(trip.markAnnounced()).isFalse();
    }

    @Test
    void draft_isNotAnnouncedUntilItsPublication() {
        AnnouncementEntity draft = trip(AnnouncementStatus.DRAFT);

        draft.stampPublishedAtOnCreate();

        assertThat(draft.markAnnounced()).isTrue();
        assertThat(draft.markAnnounced()).isFalse();
    }

    @Test
    void anotherCityOrDate_isANewOffer() {
        AnnouncementEntity trip = trip(AnnouncementStatus.ACTIVE);
        trip.markAnnounced();

        trip.setArrivalCity("Bamako");
        assertThat(trip.markAnnounced()).isTrue();
        trip.setDepartureDate(LocalDate.of(2027, 1, 9));
        assertThat(trip.markAnnounced()).isTrue();
    }

    private static AnnouncementEntity trip(AnnouncementStatus status) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(LocalDate.of(2027, 1, 5));
        a.setStatus(status);
        return a;
    }
}

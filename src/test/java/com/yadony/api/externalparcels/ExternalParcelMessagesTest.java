package com.yadony.api.externalparcels;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.externalparcels.port.TripPort;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** Textes des colis hors Yadony : refus d'étape lisible et heure locale des étapes de la page publique. */
class ExternalParcelMessagesTest {

    private static final DateTimeFormatter FR = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    @Test
    void invalidTransition_hasAReadableTextForEveryStatus_inFrenchAndEnglish() {
        for (Messages m : List.of(TestMessages.fr(), TestMessages.en())) {
            for (ExternalParcelStatus status : ExternalParcelStatus.values()) {
                String key = "problem.external-parcel-invalid-transition." + status.name();
                assertThat(m.find(key + ".title")).as("%s %s", key, m.language()).isPresent();
                assertThat(m.find(key + ".detail")).as("%s %s", key, m.language()).hasValueSatisfying(detail ->
                        assertThat(detail).doesNotContain(status.name()).doesNotContain("—")
                                .doesNotContain("{0}"));
            }
        }
    }

    @Test
    void localTime_namesTheCity_withFrenchElision() {
        LocalDateTime utc = LocalDateTime.of(2026, 7, 1, 12, 0);

        assertThat(ExternalParcelPageController.localTime(utc, Optional.of(new TripPort.LocalZone(ZoneId.of("Europe/Paris"), true)), "Paris", FR,
                TestMessages.fr())).isEqualTo("01/07/2026 14:00 (heure de Paris)");
        assertThat(ExternalParcelPageController.localTime(utc, Optional.of(new TripPort.LocalZone(ZoneId.of("Africa/Abidjan"), true)), " Abidjan ",
                FR, TestMessages.fr())).isEqualTo("01/07/2026 12:00 (heure d'Abidjan)");
        assertThat(ExternalParcelPageController.localTime(utc, Optional.of(new TripPort.LocalZone(ZoneId.of("Africa/Abidjan"), true)), "Abidjan",
                FR, TestMessages.en())).isEqualTo("01/07/2026 12:00 (Abidjan time)");
    }

    @Test
    void localTime_yIsNotElided_heureDeYaounde() {
        LocalDateTime utc = LocalDateTime.of(2026, 7, 1, 12, 0);

        assertThat(ExternalParcelPageController.localTime(utc,
                Optional.of(new TripPort.LocalZone(ZoneId.of("Africa/Douala"), true)), "Yaoundé", FR,
                TestMessages.fr())).isEqualTo("01/07/2026 13:00 (heure de Yaoundé)");
        assertThat(ExternalParcelPageController.localTime(utc,
                Optional.of(new TripPort.LocalZone(ZoneId.of("Africa/Abidjan"), true)), "Éloka", FR,
                TestMessages.fr())).isEqualTo("01/07/2026 12:00 (heure d'Éloka)");
    }

    @Test
    void localTime_zoneNotSurelyTheCitys_orCityUnknown_namesTheZone_unknownZone_saysUtc() {
        LocalDateTime utc = LocalDateTime.of(2026, 12, 1, 12, 0);

        // Fuseau principal d'un pays à plusieurs fuseaux : jamais « heure de Springfield ».
        assertThat(ExternalParcelPageController.localTime(utc,
                Optional.of(new TripPort.LocalZone(ZoneId.of("America/New_York"), false)), "Springfield", FR,
                TestMessages.en())).isEqualTo("01/12/2026 07:00 (EST)");
        assertThat(ExternalParcelPageController.localTime(utc,
                Optional.of(new TripPort.LocalZone(ZoneId.of("Europe/Paris"), true)), " ", FR, TestMessages.en()))
                .isEqualTo("01/12/2026 13:00 (CET)");
        assertThat(ExternalParcelPageController.localTime(utc, Optional.empty(), "Dakar", FR, TestMessages.fr()))
                .isEqualTo("01/12/2026 12:00 UTC");
    }

    @Test
    void sideOf_departureStepsAtDeparture_arrivalStepsAtArrival_returnFollowsTheArrival() {
        assertThat(ExternalParcelPageController.sideOf("CREATED", false)).isEqualTo(
                com.yadony.api.externalparcels.port.TripPort.Side.DEPARTURE);
        assertThat(ExternalParcelPageController.sideOf("HANDED_TO_TRAVELER", false)).isEqualTo(
                com.yadony.api.externalparcels.port.TripPort.Side.DEPARTURE);
        assertThat(ExternalParcelPageController.sideOf("CANCELLED", false)).isEqualTo(
                com.yadony.api.externalparcels.port.TripPort.Side.DEPARTURE);
        assertThat(ExternalParcelPageController.sideOf("ARRIVED", true)).isEqualTo(
                com.yadony.api.externalparcels.port.TripPort.Side.ARRIVAL);
        assertThat(ExternalParcelPageController.sideOf("DELIVERED", true)).isEqualTo(
                com.yadony.api.externalparcels.port.TripPort.Side.ARRIVAL);
        assertThat(ExternalParcelPageController.sideOf("RETURNED", false)).isEqualTo(
                com.yadony.api.externalparcels.port.TripPort.Side.DEPARTURE);
        assertThat(ExternalParcelPageController.sideOf("RETURNED", true)).isEqualTo(
                com.yadony.api.externalparcels.port.TripPort.Side.ARRIVAL);
    }
}

package com.yadony.api.company;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StoreHoursTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final ZoneId ABIDJAN = ZoneId.of("Africa/Abidjan");

    // 2026-11-30 est un lundi.
    private static ZonedDateTime at(ZoneId zone, int dayOffsetFromMonday, int hour, int minute) {
        return LocalDate.of(2026, 11, 30).plusDays(dayOffsetFromMonday).atTime(hour, minute).atZone(zone);
    }

    private static StoreHours hours(String json) {
        try {
            return StoreHours.parse(MAPPER.readTree(json));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertInvalid(String json) {
        assertThatThrownBy(() -> hours(json))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo("store-hours-invalid");
                });
    }

    private static final String WEEK_9_19 = """
            {"monday":[{"open":"09:00","close":"19:00"}],"tuesday":[{"open":"09:00","close":"19:00"}],
             "wednesday":[{"open":"09:00","close":"19:00"}],"thursday":[{"open":"09:00","close":"19:00"}],
             "friday":[{"open":"09:00","close":"19:00"}],"saturday":[{"open":"09:00","close":"19:00"}],
             "sunday":[]}""";

    @Test
    void closed_day_is_closed() {
        StoreHours h = hours(WEEK_9_19);
        assertThat(h.openAt(at(PARIS, 6, 12, 0))).isFalse(); // dimanche
        assertThat(hours("{}").openAt(at(PARIS, 0, 12, 0))).isFalse();
    }

    @Test
    void open_inside_range() {
        StoreHours h = hours(WEEK_9_19);
        assertThat(h.openAt(at(PARIS, 0, 9, 0))).isTrue();
        assertThat(h.openAt(at(PARIS, 0, 12, 30))).isTrue();
        assertThat(h.openAt(at(PARIS, 0, 8, 59))).isFalse();
    }

    @Test
    void closed_at_exact_close_time() {
        StoreHours h = hours(WEEK_9_19);
        assertThat(h.openAt(at(PARIS, 0, 18, 59))).isTrue();
        assertThat(h.openAt(at(PARIS, 0, 19, 0))).isFalse();
    }

    @Test
    void range_ending_at_midnight_is_open_at_2359() {
        StoreHours viaZero = hours("{\"friday\":[{\"open\":\"18:00\",\"close\":\"00:00\"}]}");
        StoreHours via24 = hours("{\"friday\":[{\"open\":\"18:00\",\"close\":\"24:00\"}]}");
        assertThat(viaZero.openAt(at(PARIS, 4, 23, 59))).isTrue();
        assertThat(via24.openAt(at(PARIS, 4, 23, 59))).isTrue();
        // la fermeture à minuit relève du jour suivant : samedi 00:00 est fermé
        assertThat(viaZero.openAt(at(PARIS, 5, 0, 0))).isFalse();
        // normalisé en sortie : jamais « 24:00 » renvoyé aux clients
        assertThat(via24.toJson().get("friday").get(0).get("close").asText()).isEqualTo("00:00");
    }

    @Test
    void abidjan_store_open_when_paris_is_one_hour_ahead() {
        StoreHours h = hours("{\"monday\":[{\"open\":\"09:00\",\"close\":\"19:00\"}]}");
        // 18:30 à Abidjan (UTC) = 19:30 à Paris (UTC+1 en novembre)
        ZonedDateTime inAbidjan = at(ABIDJAN, 0, 18, 30);
        ZonedDateTime sameInstantInParis = inAbidjan.withZoneSameInstant(PARIS);
        assertThat(sameInstantInParis.getHour()).isEqualTo(19);
        assertThat(h.openAt(sameInstantInParis.withZoneSameInstant(ABIDJAN))).isTrue();
        // lu avec l'heure de Paris, le même instant paraîtrait fermé : c'est l'appelant qui convertit au fuseau du magasin
        assertThat(h.openAt(sameInstantInParis)).isFalse();
    }

    @Test
    void next_change_saturday_evening_is_monday_9h_when_sunday_closed() {
        StoreHours h = hours(WEEK_9_19);
        Optional<StoreHours.Change> change = h.nextChange(at(PARIS, 5, 20, 0));
        assertThat(change).contains(new StoreHours.Change(true, DayOfWeek.MONDAY, LocalTime.of(9, 0)));
    }

    @Test
    void next_change_while_open_is_the_closing_time() {
        StoreHours h = hours(WEEK_9_19);
        assertThat(h.nextChange(at(PARIS, 1, 10, 0)))
                .contains(new StoreHours.Change(false, DayOfWeek.TUESDAY, LocalTime.of(19, 0)));
    }

    @Test
    void next_change_before_opening_today_and_between_two_ranges() {
        StoreHours h = hours("{\"monday\":[{\"open\":\"09:00\",\"close\":\"12:00\"},{\"open\":\"14:00\",\"close\":\"18:00\"}]}");
        assertThat(h.nextChange(at(PARIS, 0, 7, 0)))
                .contains(new StoreHours.Change(true, DayOfWeek.MONDAY, LocalTime.of(9, 0)));
        assertThat(h.nextChange(at(PARIS, 0, 12, 30)))
                .contains(new StoreHours.Change(true, DayOfWeek.MONDAY, LocalTime.of(14, 0)));
        // lundi 18:30 : prochaine ouverture lundi suivant
        assertThat(h.nextChange(at(PARIS, 0, 18, 30)))
                .contains(new StoreHours.Change(true, DayOfWeek.MONDAY, LocalTime.of(9, 0)));
    }

    @Test
    void next_change_through_midnight_follows_the_continuing_range() {
        StoreHours h = hours("{\"friday\":[{\"open\":\"18:00\",\"close\":\"00:00\"}],"
                + "\"saturday\":[{\"open\":\"00:00\",\"close\":\"02:00\"}]}");
        assertThat(h.nextChange(at(PARIS, 4, 20, 0)))
                .contains(new StoreHours.Change(false, DayOfWeek.SATURDAY, LocalTime.of(2, 0)));
        StoreHours alone = hours("{\"friday\":[{\"open\":\"18:00\",\"close\":\"00:00\"}]}");
        assertThat(alone.nextChange(at(PARIS, 4, 20, 0)))
                .contains(new StoreHours.Change(false, DayOfWeek.SATURDAY, LocalTime.MIDNIGHT));
    }

    @Test
    void next_change_follows_touching_ranges_within_the_day() {
        StoreHours h = hours("{\"monday\":[{\"open\":\"09:00\",\"close\":\"12:00\"},{\"open\":\"12:00\",\"close\":\"14:00\"},"
                + "{\"open\":\"14:00\",\"close\":\"18:00\"}]}");
        assertThat(h.nextChange(at(PARIS, 0, 10, 0)))
                .contains(new StoreHours.Change(false, DayOfWeek.MONDAY, LocalTime.of(18, 0)));
        assertThat(h.nextChange(at(PARIS, 0, 12, 0)))
                .contains(new StoreHours.Change(false, DayOfWeek.MONDAY, LocalTime.of(18, 0)));
        // une vraie pause (12:00 puis 12:30) reste un changement
        StoreHours gap = hours("{\"monday\":[{\"open\":\"09:00\",\"close\":\"12:00\"},{\"open\":\"12:30\",\"close\":\"14:00\"}]}");
        assertThat(gap.nextChange(at(PARIS, 0, 10, 0)))
                .contains(new StoreHours.Change(false, DayOfWeek.MONDAY, LocalTime.of(12, 0)));
    }

    @Test
    void next_change_is_empty_when_never_open_or_always_open() {
        assertThat(hours("{}").nextChange(at(PARIS, 0, 10, 0))).isEmpty();
        StringBuilder allDay = new StringBuilder("{");
        for (DayOfWeek d : DayOfWeek.values()) {
            allDay.append(allDay.length() > 1 ? "," : "").append('"').append(d.name().toLowerCase())
                    .append("\":[{\"open\":\"00:00\",\"close\":\"24:00\"}]");
        }
        allDay.append('}');
        StoreHours always = hours(allDay.toString());
        assertThat(always.openAt(at(PARIS, 2, 3, 0))).isTrue();
        assertThat(always.nextChange(at(PARIS, 2, 3, 0))).isEmpty();
    }

    @Test
    void parse_normalizes_order_and_fills_every_day() {
        StoreHours h = hours("{\"monday\":[{\"open\":\"14:00\",\"close\":\"18:00\"},{\"open\":\"09:00\",\"close\":\"12:00\"}]}");
        JsonNode json = h.toJson();
        assertThat(json.size()).isEqualTo(7);
        assertThat(json.get("monday").get(0).get("open").asText()).isEqualTo("09:00");
        assertThat(json.get("monday").get(1).get("open").asText()).isEqualTo("14:00");
        assertThat(json.get("sunday").isArray()).isTrue();
        assertThat(json.get("sunday")).isEmpty();
        assertThat(StoreHours.parse(json).toJson()).isEqualTo(json);
    }

    @Test
    void touching_ranges_are_not_an_overlap() {
        StoreHours h = hours("{\"monday\":[{\"open\":\"09:00\",\"close\":\"12:00\"},{\"open\":\"12:00\",\"close\":\"14:00\"}]}");
        assertThat(h.openAt(at(PARIS, 0, 12, 0))).isTrue();
    }

    @Test
    void rejects_overlap() {
        assertInvalid("{\"monday\":[{\"open\":\"09:00\",\"close\":\"12:00\"},{\"open\":\"11:00\",\"close\":\"14:00\"}]}");
    }

    @Test
    void rejects_four_ranges() {
        assertInvalid("{\"monday\":[{\"open\":\"08:00\",\"close\":\"09:00\"},{\"open\":\"10:00\",\"close\":\"11:00\"},"
                + "{\"open\":\"12:00\",\"close\":\"13:00\"},{\"open\":\"14:00\",\"close\":\"15:00\"}]}");
    }

    @Test
    void accepts_three_ranges() {
        StoreHours h = hours("{\"monday\":[{\"open\":\"08:00\",\"close\":\"09:00\"},{\"open\":\"10:00\",\"close\":\"11:00\"},"
                + "{\"open\":\"12:00\",\"close\":\"13:00\"}]}");
        assertThat(h.openAt(at(PARIS, 0, 12, 30))).isTrue();
    }

    @Test
    void rejects_open_after_close() {
        assertInvalid("{\"monday\":[{\"open\":\"19:00\",\"close\":\"09:00\"}]}");
        assertInvalid("{\"monday\":[{\"open\":\"09:00\",\"close\":\"09:00\"}]}");
    }

    @Test
    void rejects_bad_time_format() {
        assertInvalid("{\"monday\":[{\"open\":\"9h\",\"close\":\"19:00\"}]}");
        assertInvalid("{\"monday\":[{\"open\":\"09:00\",\"close\":\"25:00\"}]}");
        assertInvalid("{\"monday\":[{\"open\":\"09:60\",\"close\":\"19:00\"}]}");
        assertInvalid("{\"monday\":[{\"open\":\"24:00\",\"close\":\"24:00\"}]}");
        assertInvalid("{\"monday\":[{\"open\":9,\"close\":\"19:00\"}]}");
    }

    @Test
    void rejects_bad_structure() {
        assertThatThrownBy(() -> StoreHours.parse(null)).isInstanceOf(YadonyBusinessException.class);
        assertInvalid("[]");
        assertInvalid("\"lundi\"");
        assertInvalid("{\"funday\":[]}");
        assertInvalid("{\"monday\":\"09:00-19:00\"}");
        assertInvalid("{\"monday\":[\"09:00\"]}");
        assertInvalid("{\"monday\":[{\"open\":\"09:00\"}]}");
        assertInvalid("{\"monday\":[{\"open\":\"09:00\",\"close\":\"19:00\",\"extra\":1}]}");
    }

    @Test
    void null_day_means_closed() {
        StoreHours h = hours("{\"monday\":null}");
        assertThat(h.openAt(at(PARIS, 0, 12, 0))).isFalse();
    }
}

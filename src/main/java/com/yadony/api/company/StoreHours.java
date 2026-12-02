package com.yadony.api.company;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Horaires d'ouverture d'un magasin : pour chaque jour ({@code monday} à {@code sunday}), au plus 3 plages
 * {@code {"open":"HH:mm","close":"HH:mm"}}, ouverture strictement avant fermeture, sans chevauchement ; un jour
 * absent, nul ou vide est fermé. Fermer à minuit s'écrit {@code "24:00"} ou {@code "00:00"} (relu comme minuit de
 * fin de journée) ; la sortie ({@link #toJson()}) écrit toujours {@code "00:00"}. L'ouverture est exclusive de la
 * fermeture : à 19:00 pile, un magasin qui ferme à 19:00 est fermé.
 *
 * <p>Le fuseau n'est pas porté ici : {@link #openAt} et {@link #nextChange} lisent l'heure locale de l'instant
 * reçu, c'est à l'appelant de le convertir au fuseau du magasin ({@code instant.atZone(zoneDuMagasin)}).
 */
public final class StoreHours {

    static final int MAX_RANGES_PER_DAY = 3;
    private static final int END_OF_DAY = 24 * 60;
    private static final Pattern TIME = Pattern.compile("^([01]\\d|2[0-3]):([0-5]\\d)$");

    /** Plage en minutes depuis minuit ; {@code close} vaut 1440 pour une fermeture à minuit. */
    record Range(int open, int close) {}

    /** Prochain changement d'état : le magasin ouvre ({@code opens}) ou ferme, tel jour à telle heure. */
    public record Change(boolean opens, DayOfWeek day, LocalTime at) {}

    private final Map<DayOfWeek, List<Range>> days;

    private StoreHours(Map<DayOfWeek, List<Range>> days) {
        this.days = days;
    }

    /** Lit et valide les horaires ; 422 {@code store-hours-invalid} au moindre écart. */
    public static StoreHours parse(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw invalid();
        }
        Map<DayOfWeek, List<Range>> parsed = new EnumMap<>(DayOfWeek.class);
        for (DayOfWeek day : DayOfWeek.values()) {
            parsed.put(day, List.of());
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            parsed.put(dayOf(entry.getKey()), parseDay(entry.getValue()));
        }
        return new StoreHours(parsed);
    }

    /** Ouvert à cet instant, d'après l'heure locale portée par {@code at}. */
    public boolean openAt(ZonedDateTime at) {
        return rangeContaining(at.getDayOfWeek(), minuteOf(at)) != null;
    }

    /**
     * Prochain changement à partir de {@code from} : si le magasin est ouvert, sa fermeture (en suivant les plages
     * qui se touchent à minuit) ; sinon sa prochaine ouverture dans les 7 jours. Vide s'il n'ouvre jamais ou s'il est
     * ouvert en permanence.
     */
    public Optional<Change> nextChange(ZonedDateTime from) {
        int minute = minuteOf(from);
        DayOfWeek day = from.getDayOfWeek();
        Range current = rangeContaining(day, minute);
        if (current != null) {
            return closingFrom(day, current);
        }
        for (Range r : days.get(day)) {
            if (r.open() > minute) {
                return Optional.of(new Change(true, day, atMinute(r.open())));
            }
        }
        for (int i = 1; i <= 7; i++) {
            DayOfWeek next = day.plus(i);
            List<Range> ranges = days.get(next);
            if (!ranges.isEmpty()) {
                return Optional.of(new Change(true, next, atMinute(ranges.get(0).open())));
            }
        }
        return Optional.empty();
    }

    /** Forme normalisée : les 7 jours, plages triées, fermeture à minuit écrite {@code "00:00"}. */
    public JsonNode toJson() {
        JsonNodeFactory f = JsonNodeFactory.instance;
        ObjectNode out = f.objectNode();
        for (DayOfWeek day : DayOfWeek.values()) {
            ArrayNode array = out.putArray(day.name().toLowerCase(Locale.ROOT));
            for (Range r : days.get(day)) {
                ObjectNode range = array.addObject();
                range.put("open", format(r.open()));
                range.put("close", format(r.close()));
            }
        }
        return out;
    }

    /**
     * Fermeture réelle à partir de la plage en cours : on enchaîne toute plage qui commence exactement à la fin de la
     * précédente (dans la journée, ou à minuit avec une plage du lendemain qui commence à 00:00).
     */
    private Optional<Change> closingFrom(DayOfWeek startDay, Range current) {
        DayOfWeek day = startDay;
        int end = current.close();
        int steps = 0;
        while (true) {
            if (++steps > 7 * MAX_RANGES_PER_DAY + 7) {
                return Optional.empty(); // ouvert en permanence
            }
            int from = end;
            DayOfWeek nextDay = day;
            if (end == END_OF_DAY) {
                nextDay = day.plus(1);
                from = 0;
            }
            final int wanted = from;
            Range continuation = days.get(nextDay).stream().filter(r -> r.open() == wanted).findFirst().orElse(null);
            if (continuation == null) {
                return Optional.of(end == END_OF_DAY
                        ? new Change(false, nextDay, LocalTime.MIDNIGHT)
                        : new Change(false, day, atMinute(end)));
            }
            day = nextDay;
            end = continuation.close();
        }
    }

    private Range rangeContaining(DayOfWeek day, int minute) {
        for (Range r : days.get(day)) {
            if (minute >= r.open() && minute < r.close()) {
                return r;
            }
        }
        return null;
    }

    private static List<Range> parseDay(JsonNode value) {
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray() || value.size() > MAX_RANGES_PER_DAY) {
            throw invalid();
        }
        List<Range> ranges = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isObject() || item.size() != 2 || !item.has("open") || !item.has("close")) {
                throw invalid();
            }
            int open = minutes(item.get("open"), false);
            int close = minutes(item.get("close"), true);
            if (open >= close) {
                throw invalid();
            }
            ranges.add(new Range(open, close));
        }
        ranges.sort(Comparator.comparingInt(Range::open));
        for (int i = 1; i < ranges.size(); i++) {
            if (ranges.get(i).open() < ranges.get(i - 1).close()) {
                throw invalid();
            }
        }
        return List.copyOf(ranges);
    }

    private static int minutes(JsonNode node, boolean closing) {
        if (node == null || !node.isTextual()) {
            throw invalid();
        }
        String text = node.asText();
        if (closing && "24:00".equals(text)) {
            return END_OF_DAY;
        }
        Matcher m = TIME.matcher(text);
        if (!m.matches()) {
            throw invalid();
        }
        int value = Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2));
        return closing && value == 0 ? END_OF_DAY : value;
    }

    private static DayOfWeek dayOf(String key) {
        for (DayOfWeek day : DayOfWeek.values()) {
            if (day.name().toLowerCase(Locale.ROOT).equals(key)) {
                return day;
            }
        }
        throw invalid();
    }

    private static int minuteOf(ZonedDateTime at) {
        return at.getHour() * 60 + at.getMinute();
    }

    private static LocalTime atMinute(int minute) {
        return LocalTime.of((minute / 60) % 24, minute % 60);
    }

    private static String format(int minute) {
        return String.format("%02d:%02d", (minute / 60) % 24, minute % 60);
    }

    private static YadonyBusinessException invalid() {
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "store-hours-invalid",
                "problem.store-hours-invalid", StoreHours.MAX_RANGES_PER_DAY);
    }
}

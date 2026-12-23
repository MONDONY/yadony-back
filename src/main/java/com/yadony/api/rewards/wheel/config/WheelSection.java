package com.yadony.api.rewards.wheel.config;

import java.util.Arrays;
import java.util.Optional;

/** Les six sections versionnées de réglage. {@link #path()} sert d'URL admin et de clé en base. */
public enum WheelSection {
    NORMAL("normal", "normal", WheelConfig.class),
    GOLD("gold", "gold", GoldWheelConfig.class),
    OBJECTIVES("objectives", "objectives", java.util.List.class),
    GOLD_SOURCES("gold-sources", "goldSources", java.util.List.class),
    COUNTRIES("countries", "countries", java.util.List.class),
    DISPLAY("display", "display", DisplayConfig.class);

    private final String path;
    private final String field;
    private final Class<?> valueType;

    WheelSection(String path, String field, Class<?> valueType) {
        this.path = path;
        this.field = field;
        this.valueType = valueType;
    }

    /** {@code normal}, {@code gold-sources}… : segment d'URL et valeur de {@code reward_config_versions.section}. */
    public String path() {
        return path;
    }

    /** Nom du champ dans les messages d'erreur ({@code goldSources}). */
    public String field() {
        return field;
    }

    /** Classe de la valeur ({@link java.util.List} pour les sections en tableau). */
    public Class<?> valueType() {
        return valueType;
    }

    public static Optional<WheelSection> fromPath(String path) {
        return Arrays.stream(values()).filter(s -> s.path.equals(path)).findFirst();
    }
}

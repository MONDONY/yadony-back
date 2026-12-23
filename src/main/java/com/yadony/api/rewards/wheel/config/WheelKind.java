package com.yadony.api.rewards.wheel.config;

/** Les deux roues : la normale (tous) et celle en or (colis livré). */
public enum WheelKind {
    NORMAL("normal", WheelSection.NORMAL),
    GOLD("gold", WheelSection.GOLD);

    private final String path;
    private final WheelSection section;

    WheelKind(String path, WheelSection section) {
        this.path = path;
        this.section = section;
    }

    /** Segment d'URL ({@code /me/wheels/{normal|gold}}). */
    public String path() {
        return path;
    }

    /** La section de réglage qui porte cette roue. */
    public WheelSection section() {
        return section;
    }
}

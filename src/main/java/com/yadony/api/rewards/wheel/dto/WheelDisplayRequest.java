package com.yadony.api.rewards.wheel.dto;

/** {@code POST /me/wheels/displays}. Textes bruts : une valeur inconnue donne un 422, pas un corps illisible. */
public record WheelDisplayRequest(String moment, String action) {
}

package com.yadony.api.rewards.wheel.dto;

import com.yadony.api.rewards.wheel.WheelSeriesSource;
import com.yadony.api.rewards.wheel.WheelStatus;
import com.yadony.api.rewards.wheel.config.ObjectiveType;

import java.time.Instant;
import java.util.List;

/**
 * État d'une roue. {@code segments} : 10 cases, vide quand la roue ne se dessine pas ({@code CLOSED},
 * {@code LOCKED}). {@code nextAt} seulement en attente, {@code capResetsAt} seulement au plafond.
 */
public record WheelStateResponse(WheelStatus status, int chancesLeft, int chancesTotal, WheelSeriesSource seriesSource,
                                 Instant nextAt, Instant capResetsAt, List<WheelPrizeResponse> segments,
                                 List<Objective> objectives) {

    public record Objective(ObjectiveType type, int chances, String repeat, boolean done) {
    }
}

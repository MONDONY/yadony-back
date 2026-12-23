package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelOdds;

import java.time.LocalDateTime;

/**
 * État d'une roue à un instant. {@code series} : celle qui se joue, à défaut celle attendue ou suspendue
 * (nulle si aucune). {@code odds} : lots tirables pour cette série, nul si la roue ne se dessine pas.
 */
record WheelView(WheelKind kind, WheelStatus status, WheelSeriesEntity series, WheelOdds odds, LocalDateTime now) {
}

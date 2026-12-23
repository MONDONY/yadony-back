package com.yadony.api.admin.dto;

import com.yadony.api.rewards.wheel.config.CountryConfig;
import com.yadony.api.rewards.wheel.config.DisplayConfig;
import com.yadony.api.rewards.wheel.config.GoldSourceConfig;
import com.yadony.api.rewards.wheel.config.GoldWheelConfig;
import com.yadony.api.rewards.wheel.config.ObjectiveConfig;
import com.yadony.api.rewards.wheel.config.WheelConfig;

import java.util.List;

/** Les six sections de réglage de la roue, telles que {@code GET /admin/rewards/wheels} les rend (contrat-roue.md). */
public record AdminWheelsResponse(WheelConfig normal, GoldWheelConfig gold, List<ObjectiveConfig> objectives,
                                  List<GoldSourceConfig> goldSources, List<CountryConfig> countries,
                                  DisplayConfig display) {
}

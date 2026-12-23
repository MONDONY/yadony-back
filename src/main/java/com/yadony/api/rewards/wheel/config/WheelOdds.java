package com.yadony.api.rewards.wheel.config;

import java.util.List;

/**
 * Lots tirables par une personne et probabilité de perdre. Pur : ne dépend que des lots et du public.
 * Le « perdu » est le reste à 10 000 points de base.
 */
public record WheelOdds(List<PrizeConfig> prizes, int losingBp) {

    public static final int TOTAL_BP = 10_000;

    /** Lots actifs qui sortent pour ce public ({@code ALL} compris) et le reste à 10 000. */
    public static WheelOdds of(List<PrizeConfig> prizes, WheelAudience audience) {
        List<PrizeConfig> drawable = prizes.stream()
                .filter(PrizeConfig::enabled)
                .filter(p -> p.appliesTo(audience))
                .toList();
        int sum = drawable.stream().mapToInt(PrizeConfig::probabilityBp).sum();
        return new WheelOdds(drawable, TOTAL_BP - sum);
    }

    /** Faux : aucun lot ne peut sortir, donc jamais de tour (une roue sans chance de gagner n'est pas jouée). */
    public boolean hasPrizes() {
        return !prizes.isEmpty();
    }
}

package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.WheelOdds;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.random.RandomGenerator;
import java.util.stream.IntStream;

/**
 * Les 10 cases dessinées : une par lot tirable, dans l'ordre du réglage, les cases « perdu » ({@code null})
 * réparties entre elles. Pur : mêmes lots, mêmes cases. Le nombre de cases ne dit rien des probabilités.
 */
final class WheelSegments {

    static final int COUNT = 10;

    private WheelSegments() {
    }

    static List<PrizeConfig> of(WheelOdds odds) {
        int prizes = odds.prizes().size();
        if (prizes >= COUNT) {
            throw new IllegalStateException("Trop de lots tirables pour " + COUNT + " cases : " + prizes);
        }
        PrizeConfig[] cells = new PrizeConfig[COUNT];
        for (int i = 0; i < prizes; i++) {
            cells[i * COUNT / prizes] = odds.prizes().get(i);
        }
        return Collections.unmodifiableList(Arrays.asList(cells));
    }

    /** La case du lot tiré ; au hasard parmi les cases « perdu » si {@code drawn} est nul. */
    static int indexOf(List<PrizeConfig> cells, PrizeConfig drawn, RandomGenerator random) {
        int[] matching = IntStream.range(0, cells.size()).filter(i -> cells.get(i) == drawn).toArray();
        return matching[random.nextInt(matching.length)];
    }
}

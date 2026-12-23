package com.yadony.api.rewards.wheel.config;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Bornes des réglages de la roue. Toute valeur refusée donne un 422 {@code reward-settings-invalid} dont la
 * propriété {@code field} est le chemin du champ ({@code prizes[2].probabilityBp}).
 */
final class WheelConfigValidator {

    static final String INVALID_CODE = "reward-settings-invalid";
    private static final String INVALID_KEY = "problem.reward-settings-invalid";

    private static final BigDecimal MIN_WALLET_EUR = new BigDecimal("0.50");
    private static final BigDecimal MAX_WALLET_EUR = new BigDecimal("20");
    private static final int MAX_ACTIVE_PRIZES = 9;

    private WheelConfigValidator() {
    }

    static void validate(WheelSection section, Object value) {
        require(value != null && section.valueType().isInstance(value), section.field(), "non vide");
        switch (section) {
            case NORMAL -> validateNormal((WheelConfig) value);
            case GOLD -> validateGold((GoldWheelConfig) value);
            case OBJECTIVES -> validateObjectives((List<?>) value);
            case GOLD_SOURCES -> validateGoldSources((List<?>) value);
            case COUNTRIES -> validateCountries((List<?>) value);
            case DISPLAY -> validateDisplay((DisplayConfig) value);
        }
    }

    // ── Roues ────────────────────────────────────────────────────────────────────

    private static void validateNormal(WheelConfig c) {
        require(c.active() != null, "active", "true / false");
        range(c.chances(), 1, 10, "chances");
        range(c.cooldownMinutes(), 5, 43_200, "cooldownMinutes");
        range(c.monthlyWinCap(), 1, 100, "monthlyWinCap");
        range(c.minAge(), 18, 99, "minAge");
        range(c.chancesExpiryDays(), 1, 365, "chancesExpiryDays");
        validatePrizes(c.prizes(), false);
    }

    private static void validateGold(GoldWheelConfig c) {
        require(c.active() != null, "active", "true / false");
        range(c.chances(), 1, 10, "chances");
        range(c.monthlyWinCap(), 1, 100, "monthlyWinCap");
        range(c.monthlyWalletWinCap(), 1, 100, "monthlyWalletWinCap");
        require(c.monthlyWalletWinCap() <= c.monthlyWinCap(), "monthlyWalletWinCap", "au plus monthlyWinCap");
        range(c.minAge(), 18, 99, "minAge");
        range(c.chancesExpiryDays(), 1, 365, "chancesExpiryDays");
        validatePrizes(c.prizes(), true);
    }

    /** Faux si le lot est incomplet ou hors bornes : à la relecture d'une version, un tel lot est ignoré. */
    static boolean prizeUsable(PrizeConfig prize, boolean gold) {
        try {
            validatePrize(prize, "prize", gold);
            return true;
        } catch (YadonyBusinessException e) {
            return false;
        }
    }

    private static void validatePrizes(List<PrizeConfig> prizes, boolean gold) {
        require(prizes != null, "prizes", "liste");
        Set<UUID> ids = new HashSet<>();
        for (int i = 0; i < prizes.size(); i++) {
            validatePrize(prizes.get(i), "prizes[" + i + "]", gold);
            UUID id = prizes.get(i).id();
            require(id == null || ids.add(id), "prizes[" + i + "].id", "identifiant unique dans la section");
        }
        for (WheelAudience audience : List.of(WheelAudience.SENDER, WheelAudience.TRAVELER)) {
            // 9 lots actifs au plus pour chaque public : les lots ALL comptent dans les deux.
            long active = prizes.stream().filter(PrizeConfig::enabled).filter(p -> p.appliesTo(audience)).count();
            require(active <= MAX_ACTIVE_PRIZES, "prizes", "au plus " + MAX_ACTIVE_PRIZES + " lots actifs par public");
        }
        // Les lots ALL comptent dans la somme de chaque public ; un lot inactif n'est pas tirable.
        for (WheelAudience audience : List.of(WheelAudience.SENDER, WheelAudience.TRAVELER)) {
            int sum = prizes.stream().filter(PrizeConfig::enabled).filter(p -> p.appliesTo(audience))
                    .mapToInt(PrizeConfig::probabilityBp).sum();
            require(sum < WheelOdds.TOTAL_BP, "prizes", "somme des probabilités actives < " + WheelOdds.TOTAL_BP);
        }
    }

    private static void validatePrize(PrizeConfig p, String path, boolean gold) {
        require(p != null, path, "lot");
        require(p.type() != null && (gold || p.type() == PrizeType.FEE_CODE), path + ".type",
                gold ? "FEE_CODE, WALLET" : "FEE_CODE");
        require(p.audience() != null && (p.type() != PrizeType.WALLET || p.audience() == WheelAudience.TRAVELER),
                path + ".audience", p.type() == PrizeType.WALLET ? "TRAVELER" : "ALL, SENDER, TRAVELER");
        require(p.active() != null, path + ".active", "true / false");
        if (p.type() == PrizeType.FEE_CODE) {
            range(p.percent(), 1, 100, path + ".percent");
            range(p.validityDays(), 1, 365, path + ".validityDays");
        } else {
            require(p.amount() != null && p.amount().compareTo(MIN_WALLET_EUR) >= 0
                    && p.amount().compareTo(MAX_WALLET_EUR) <= 0, path + ".amount",
                    "[" + MIN_WALLET_EUR.toPlainString() + ", " + MAX_WALLET_EUR.toPlainString() + "]");
        }
        range(p.probabilityBp(), 1, WheelOdds.TOTAL_BP, path + ".probabilityBp");
    }

    // ── Objectifs, sources, pays ─────────────────────────────────────────────────

    private static void validateObjectives(List<?> items) {
        Set<ObjectiveType> seen = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            String path = "objectives[" + i + "]";
            require(items.get(i) instanceof ObjectiveConfig, path, "objectif");
            ObjectiveConfig o = (ObjectiveConfig) items.get(i);
            require(o.type() != null && seen.add(o.type()), path + ".type", "un type, une seule fois");
            range(o.chances(), 1, 10, path + ".chances");
            require(o.active() != null, path + ".active", "true / false");
        }
    }

    private static void validateGoldSources(List<?> items) {
        Set<GoldSourceType> seen = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            String path = "goldSources[" + i + "]";
            require(items.get(i) instanceof GoldSourceConfig, path, "source");
            GoldSourceConfig s = (GoldSourceConfig) items.get(i);
            require(s.type() != null && seen.add(s.type()), path + ".type", "un type, une seule fois");
            range(s.chances(), 1, 10, path + ".chances");
            require(s.active() != null, path + ".active", "true / false");
        }
    }

    private static void validateCountries(List<?> items) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            String path = "countries[" + i + "]";
            require(items.get(i) instanceof CountryConfig, path, "pays");
            CountryConfig c = (CountryConfig) items.get(i);
            require(c.callingCode() != null && CountryConfig.KNOWN.containsKey(c.callingCode())
                    && seen.add(c.callingCode()), path + ".callingCode",
                    String.join(", ", CountryConfig.KNOWN.keySet()));
            require(c.open() != null, path + ".open", "true / false");
        }
    }

    // ── Affichage ────────────────────────────────────────────────────────────────

    private static void validateDisplay(DisplayConfig d) {
        range(d.maxPerDay(), 1, 20, "maxPerDay");
        range(d.laterBeforePause(), 1, 20, "laterBeforePause");
        range(d.pauseDays(), 1, 90, "pauseDays");
        require(d.moments() != null, "moments", "liste");
        Set<DisplayConfig.Moment> seen = new HashSet<>();
        for (int i = 0; i < d.moments().size(); i++) {
            String path = "moments[" + i + "]";
            DisplayConfig.MomentConfig m = d.moments().get(i);
            require(m != null, path, "moment");
            require(m.moment() != null && seen.add(m.moment()), path + ".moment", "un moment, une seule fois");
            require(m.content() != null && (m.content() != DisplayConfig.Content.GOLD
                    || m.moment() == DisplayConfig.Moment.DELIVERY_CONFIRMED), path + ".content",
                    m.moment() == DisplayConfig.Moment.DELIVERY_CONFIRMED ? "NORMAL, GOLD, OBJECTIVE"
                            : "NORMAL, OBJECTIVE");
            range(m.delaySeconds(), 0, 60, path + ".delaySeconds");
            require(m.frequency() != null, path + ".frequency", "DAILY, WEEKLY, ALWAYS");
            require(m.active() != null, path + ".active", "true / false");
        }
    }

    // ── Outils ───────────────────────────────────────────────────────────────────

    private static void range(Integer value, int min, int max, String field) {
        require(value != null && value >= min && value <= max, field, "[" + min + ", " + max + "]");
    }

    static void require(boolean ok, String field, String allowed) {
        if (!ok) {
            throw invalid(field, allowed);
        }
    }

    static YadonyBusinessException invalid(String field, String allowed) {
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, INVALID_CODE, INVALID_KEY,
                Map.of("field", field), field, allowed);
    }
}

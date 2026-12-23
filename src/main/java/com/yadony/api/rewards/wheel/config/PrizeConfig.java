package com.yadony.api.rewards.wheel.config;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Un lot de roue. {@code probabilityBp} en points de base (10 000 = 100 %). Selon {@code type} :
 * {@code FEE_CODE} porte {@code percent} et {@code validityDays} ; {@code WALLET} porte {@code amount} (EUR).
 * Les champs de l'autre type sont mis à nul à l'enregistrement. {@code id} est attribué par le serveur s'il manque.
 */
public record PrizeConfig(UUID id, PrizeType type, Integer percent, BigDecimal amount, Integer validityDays,
                          Integer probabilityBp, WheelAudience audience, Boolean active) {

    /** Lot actif (un champ absent compte comme inactif). */
    public boolean enabled() {
        return Boolean.TRUE.equals(active);
    }

    /** Vrai si ce lot peut sortir pour ce public : un lot {@code ALL} sort pour tous, sinon le public doit coïncider. */
    public boolean appliesTo(WheelAudience wanted) {
        return audience == WheelAudience.ALL || audience == wanted;
    }

    static PrizeConfig code(String seed, int percent, int validityDays, int bp, WheelAudience audience) {
        return new PrizeConfig(UUID.nameUUIDFromBytes(("wheel-prize-" + seed).getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                PrizeType.FEE_CODE, percent, null, validityDays, bp, audience, true);
    }

    static PrizeConfig wallet(String seed, String amount, int bp) {
        return new PrizeConfig(UUID.nameUUIDFromBytes(("wheel-prize-" + seed).getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                PrizeType.WALLET, null, new BigDecimal(amount), null, bp, WheelAudience.TRAVELER, true);
    }
}

package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.PrizeType;
import com.yadony.api.rewards.wheel.config.WheelKind;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/** Le solde n'est pas encore crédité par la roue : seuls les codes sont tirables. À remplacer par le budget. */
@Component
class CodesOnlyPrizeFilter implements WheelPrizeFilter {

    @Override
    public List<PrizeConfig> drawable(UUID userId, WheelKind kind, List<PrizeConfig> prizes) {
        return prizes.stream().filter(p -> p.type() == PrizeType.FEE_CODE).toList();
    }
}

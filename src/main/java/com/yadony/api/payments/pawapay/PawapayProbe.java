package com.yadony.api.payments.pawapay;

import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceProbe;
import org.springframework.stereotype.Component;

/** Lecture des soldes marchands : sans effet, et refusée si le jeton n'est plus valable. */
@Component
class PawapayProbe implements ServiceProbe {

    private final PawapayClient client;
    private final PawapayProperties properties;

    PawapayProbe(PawapayClient client, PawapayProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    @Override
    public ObservedService service() {
        return ObservedService.MOBILE_MONEY;
    }

    @Override
    public boolean enabled() {
        return properties.enabled();
    }

    @Override
    public void check() {
        client.walletBalances();
    }
}

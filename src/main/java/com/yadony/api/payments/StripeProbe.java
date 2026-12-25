package com.yadony.api.payments;

import com.stripe.StripeClient;
import com.stripe.exception.StripeException;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceProbe;
import org.springframework.stereotype.Component;

/** Lecture du solde de la plateforme : sans effet, et refusée si la clé n'est plus valable. */
@Component
class StripeProbe implements ServiceProbe {

    private final StripeClient stripeClient;

    StripeProbe(StripeClient stripeClient) {
        this.stripeClient = stripeClient;
    }

    @Override
    public ObservedService service() {
        return ObservedService.STRIPE;
    }

    @Override
    public void check() throws StripeException {
        stripeClient.v1().balance().retrieve();
    }
}

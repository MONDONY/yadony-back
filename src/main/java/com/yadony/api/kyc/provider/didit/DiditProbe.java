package com.yadony.api.kyc.provider.didit;

import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceProbe;
import org.springframework.stereotype.Component;

@Component
class DiditProbe implements ServiceProbe {

    private final DiditClient client;
    private final DiditProperties properties;

    DiditProbe(DiditClient client, DiditProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    @Override
    public ObservedService service() {
        return ObservedService.IDENTITY;
    }

    @Override
    public boolean enabled() {
        return properties.apiKey() != null && !properties.apiKey().isBlank();
    }

    @Override
    public void check() {
        client.ping();
    }
}

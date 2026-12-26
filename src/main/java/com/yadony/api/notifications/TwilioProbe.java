package com.yadony.api.notifications;

import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceProbe;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

/** Lecture de la fiche du compte Twilio : gratuite, sans effet, refusée si le jeton n'est plus valable. */
@Component
class TwilioProbe implements ServiceProbe {

    static final String ACCOUNT_URL = "https://api.twilio.com/2010-04-01/Accounts/";

    private final RestTemplate restTemplate;
    private final String accountSid;
    private final String authToken;

    TwilioProbe(RestTemplate restTemplate, @Value("${app.sms.twilio.account-sid:}") String accountSid,
                @Value("${app.sms.twilio.auth-token:}") String authToken) {
        this.restTemplate = restTemplate;
        this.accountSid = accountSid;
        this.authToken = authToken;
    }

    @Override
    public ObservedService service() {
        return ObservedService.SMS;
    }

    @Override
    public boolean enabled() {
        return !accountSid.isBlank() && !authToken.isBlank();
    }

    @Override
    public void check() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(accountSid, authToken);
        restTemplate.exchange(ACCOUNT_URL + accountSid + ".json", HttpMethod.GET, new HttpEntity<>(headers), Void.class);
    }
}

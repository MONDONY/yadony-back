package com.yadony.api.notifications;

import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCalls;
import com.yadony.api.common.supervision.ServiceProbe;
import org.springframework.stereotype.Component;

/** Envoi à blanc ({@code dryRun}) : Firebase vérifie la clé et le message, sans rien délivrer. */
@Component
class FcmProbe implements ServiceProbe {

    @Override
    public ObservedService service() {
        return ObservedService.NOTIFICATIONS;
    }

    @Override
    public boolean enabled() {
        return !FirebaseApp.getApps().isEmpty();
    }

    @Override
    public void check() {
        long start = System.nanoTime();
        try {
            FirebaseMessaging.getInstance().send(Message.builder().setTopic("supervision").build(), true);
        } catch (FirebaseMessagingException e) {
            FcmCalls.observe(e, ServiceCalls.elapsedMs(start));
        }
    }
}

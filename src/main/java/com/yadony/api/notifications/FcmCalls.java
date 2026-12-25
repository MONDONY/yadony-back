package com.yadony.api.notifications;

import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCalls;

import java.util.Set;

/** Envoi Firebase observé : un jeton périmé n'est pas une panne de Firebase, une clé refusée si. */
final class FcmCalls {

    private static final Set<MessagingErrorCode> TOKEN_ERRORS = Set.of(
            MessagingErrorCode.UNREGISTERED, MessagingErrorCode.INVALID_ARGUMENT,
            MessagingErrorCode.SENDER_ID_MISMATCH);

    private FcmCalls() {
    }

    static String send(Message message) throws FirebaseMessagingException {
        long start = System.nanoTime();
        try {
            String id = FirebaseMessaging.getInstance().send(message);
            ServiceCalls.success(ObservedService.NOTIFICATIONS, ServiceCalls.elapsedMs(start));
            return id;
        } catch (FirebaseMessagingException e) {
            observe(e, ServiceCalls.elapsedMs(start));
            throw e;
        }
    }

    static void observe(FirebaseMessagingException e, long ms) {
        MessagingErrorCode code = e.getMessagingErrorCode();
        if (code != null && TOKEN_ERRORS.contains(code)) {
            ServiceCalls.success(ObservedService.NOTIFICATIONS, ms);
            return;
        }
        String name = code != null ? code.name() : e.getErrorCode() != null ? e.getErrorCode().name() : null;
        ServiceCalls.failure(ObservedService.NOTIFICATIONS, ms, name);
    }
}

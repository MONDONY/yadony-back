package com.yadony.api.notifications;

import com.yadony.api.common.rewards.WheelReadyEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;

/**
 * Rappel « roue prête », choisi par la personne. Push SEUL : {@link FcmService} directement, sans passer par
 * {@link NotificationDispatcher#notifyUser}, qui écrirait une ligne dans le feed et pourrait envoyer un e-mail. La
 * préférence est relue par {@link FcmService#sendToUser} juste avant l'envoi.
 *
 * <p>Le rappel est déjà réservé quand cet écouteur tourne : un échec est journalisé et perdu, jamais repris.
 */
@Component
public class WheelReadyNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(WheelReadyNotificationListener.class);
    static final String ROUTE = "/profile/wheel?kind=normal";

    private final NotificationDispatcher dispatcher;
    private final FcmService fcm;

    public WheelReadyNotificationListener(NotificationDispatcher dispatcher, FcmService fcm) {
        this.dispatcher = dispatcher;
        this.fcm = fcm;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onWheelReady(WheelReadyEvent event) {
        try {
            NotificationText text = NotificationTexts.wheelReady(dispatcher.messagesFor(event.userId()));
            fcm.sendToUser(event.userId(), text.title(), text.body(),
                    Map.of("type", NotificationTypes.WHEEL_READY, "route", ROUTE));
        } catch (RuntimeException e) {
            log.warn("Push « roue prête » perdu, série {}", event.seriesId(), e);
        }
    }
}

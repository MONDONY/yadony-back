package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.events.UserFinalizedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Compte finalisé (RGPD) : chances annulées, codes gagnés désactivés, rappel et compteurs effacés
 * ({@link WheelPersonalDataService#erase}). Après le commit de la suppression et hors d'elle : un échec ici ne la défait
 * ni ne la bloque. Le compte n'existant plus pour l'app, rien de ce qui resterait ne peut être joué ni utilisé.
 *
 * <p>La mise en pause de 30 jours ne passe pas ici : la personne peut revenir et retrouve ses chances et ses codes.
 */
@Component
public class WheelAccountFinalizedListener {

    private static final Logger log = LoggerFactory.getLogger(WheelAccountFinalizedListener.class);

    private final WheelPersonalDataService personalData;

    public WheelAccountFinalizedListener(WheelPersonalDataService personalData) {
        this.personalData = personalData;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onUserFinalized(UserFinalizedEvent event) {
        try {
            personalData.erase(event.getUserId());
        } catch (RuntimeException e) {
            log.error("Roue : données du compte supprimé {} non effacées", event.getUserId(), e);
        }
    }
}

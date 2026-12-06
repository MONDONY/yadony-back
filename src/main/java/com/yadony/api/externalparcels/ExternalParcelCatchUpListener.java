package com.yadony.api.externalparcels;

import com.yadony.api.auth.events.UserPhoneAttachedEvent;
import com.yadony.api.auth.events.UserRegisteredEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.UUID;

/**
 * Rattache les colis hors Yadony au numéro de confiance d'un compte dès qu'il s'inscrit
 * ({@link UserRegisteredEvent}) ou rattache un numéro vérifié ({@link UserPhoneAttachedEvent}), comme le font les
 * réceptions. Après validation et en asynchrone : l'inscription ou l'ajout du numéro est déjà acquis, aucune erreur
 * ici (Firebase injoignable, base) ne doit remonter jusqu'à eux. Les journaux ne portent ni nom ni numéro.
 */
@Component
public class ExternalParcelCatchUpListener {

    private static final Logger log = LoggerFactory.getLogger(ExternalParcelCatchUpListener.class);

    private final ExternalParcelLinker linker;

    public ExternalParcelCatchUpListener(ExternalParcelLinker linker) {
        this.linker = linker;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onUserRegistered(UserRegisteredEvent event) {
        catchUp(event.userId(), "inscription");
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onPhoneAttached(UserPhoneAttachedEvent event) {
        catchUp(event.userId(), "ajout du numéro");
    }

    void catchUp(UUID userId, String trigger) {
        try {
            int linked = linker.catchUp(userId);
            if (linked > 0) {
                log.info("Rattrapage des colis hors Yadony ({}) : {} côté(s) rattaché(s) à {}", trigger, linked, userId);
            }
        } catch (Exception e) {
            log.warn("Rattrapage des colis hors Yadony ({}) impossible pour {} : {}", trigger, userId, e.toString());
        }
    }
}

package com.yadony.api.messaging;

import com.yadony.api.config.PlatformSettingsService;
import com.yadony.api.config.events.ChatPhoneSharingChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Recopie le réglage « partage de numéro dans le chat » dans Firestore ({@code config/chat}).
 *
 * <p>Les messages passent par Firestore sans toucher le back : ce sont les règles Firestore
 * qui acceptent ou refusent un numéro, et elles lisent ce document. Une panne de Firestore ne
 * doit jamais faire échouer l'enregistrement du réglage (déjà commité) : l'erreur est journalisée
 * et le prochain démarrage resynchronise. Document absent = numéros bloqués (position sûre).
 */
@Component
class ChatConfigMirror {

    private static final Logger log = LoggerFactory.getLogger(ChatConfigMirror.class);

    private final FirestoreService firestore;
    private final PlatformSettingsService settings;

    ChatConfigMirror(FirestoreService firestore, PlatformSettingsService settings) {
        this.firestore = firestore;
        this.settings = settings;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void onChanged(ChatPhoneSharingChangedEvent event) {
        mirror(event.enabled());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void syncOnStartup() {
        try {
            mirror(settings.chatPhoneSharingEnabled());
        } catch (RuntimeException e) {
            log.error("Resynchronisation du partage de numéro impossible au démarrage: {}", e.getMessage());
        }
    }

    private void mirror(boolean enabled) {
        try {
            firestore.setChatPhoneSharing(enabled);
        } catch (RuntimeException e) {
            log.error("Recopie Firestore du partage de numéro impossible (enabled={}): {}", enabled, e.getMessage());
        }
    }
}

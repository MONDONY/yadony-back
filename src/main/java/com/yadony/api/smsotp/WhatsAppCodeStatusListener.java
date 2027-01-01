package com.yadony.api.smsotp;

import com.yadony.api.notifications.WhatsAppMessageStatusEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Enregistre avec le code envoyé ce que Meta dit de sa livraison. */
@Component
public class WhatsAppCodeStatusListener {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppCodeStatusListener.class);

    static final int MAX_LOOKUPS = 3;

    private final SmsOtpRepository repository;
    private Duration lookupDelay = Duration.ofSeconds(1);

    public WhatsAppCodeStatusListener(SmsOtpRepository repository) {
        this.repository = repository;
    }

    void setLookupDelay(Duration lookupDelay) {
        this.lookupDelay = lookupDelay;
    }

    /**
     * Meta peut prévenir avant que la transaction de l'envoi soit validée : l'identifiant est alors
     * inconnu un court instant, d'où quelques essais espacés. Hors du fil du webhook, qui répond aussitôt.
     */
    @Async
    @EventListener
    public void onStatus(WhatsAppMessageStatusEvent event) {
        CodeDeliveryStatus status = CodeDeliveryStatus.fromMeta(event.status()).orElse(null);
        if (status == null) {
            return;
        }
        for (int lookup = 1; lookup <= MAX_LOOKUPS; lookup++) {
            if (repository.existsByProviderMessageId(event.messageId())) {
                repository.recordDelivery(event.messageId(), status, event.errorCode(), status.replaceable());
                return;
            }
            if (lookup < MAX_LOOKUPS && !pause()) {
                return;
            }
        }
        log.info("[WhatsApp] Avis {} pour un message inconnu", status);
    }

    private boolean pause() {
        try {
            Thread.sleep(lookupDelay.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}

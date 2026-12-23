package com.yadony.api.addressbook.pickup;

import com.yadony.api.auth.events.UserFinalizedEvent;
import com.yadony.api.common.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

/**
 * RGPD : compte finalisé, les adresses de son carnet (rue, complément, consignes, position) quittent la base, adresses
 * déjà retirées par l'utilisateur comprises : leur suppression en douceur gardait tout. Les lignes restent, vidées.
 *
 * <p>Avant le commit, dans la transaction de la finalisation : le compte et ses adresses disparaissent ensemble, ou pas
 * du tout. Un balayage quotidien reprend les comptes supprimés avant cette règle, dont le carnet était resté. Cron
 * {@code yadony.addressbook.erasure-cron} (« - » = jamais, profils de test).
 */
@Component
public class PickupAddressErasure {

    private static final Logger log = LoggerFactory.getLogger(PickupAddressErasure.class);

    private final PickupAddressRepository addresses;
    private final AuditService auditService;

    public PickupAddressErasure(PickupAddressRepository addresses, AuditService auditService) {
        this.addresses = addresses;
        this.auditService = auditService;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onUserFinalized(UserFinalizedEvent event) {
        int erased = addresses.eraseByUserId(event.getUserId(), LocalDateTime.now(ZoneOffset.UTC));
        if (erased == 0) {
            return;
        }
        auditService.log("PICKUP_ADDRESS", event.getUserId(), "PICKUP_ADDRESS_GDPR_ERASED", event.getUserId(),
                Map.of("count", erased, "reason", event.getReason().name()));
        log.info("Carnet d'adresses effacé : {} adresse(s) du compte finalisé {}", erased, event.getUserId());
    }

    /** Adresses restées sur des comptes déjà supprimés. */
    @Scheduled(cron = "${yadony.addressbook.erasure-cron:0 50 3 * * *}", zone = "UTC")
    @Transactional
    public void eraseLeftovers() {
        int erased = addresses.eraseOfDeletedUsers(LocalDateTime.now(ZoneOffset.UTC));
        if (erased > 0) {
            log.info("Carnet d'adresses effacé : {} adresse(s) de comptes déjà supprimés", erased);
        }
    }
}

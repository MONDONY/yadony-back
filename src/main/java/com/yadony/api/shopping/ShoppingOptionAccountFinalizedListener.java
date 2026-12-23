package com.yadony.api.shopping;

import com.yadony.api.auth.events.UserFinalizedEvent;
import com.yadony.api.matching.AnnouncementRepository;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** RGPD : compte finalisé, le nom et l'adresse où il recevait des achats en ligne quittent ses trajets. */
@Component
public class ShoppingOptionAccountFinalizedListener {

    private final AnnouncementRepository announcements;

    public ShoppingOptionAccountFinalizedListener(AnnouncementRepository announcements) {
        this.announcements = announcements;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onUserFinalized(UserFinalizedEvent event) {
        announcements.clearShoppingOptions(event.getUserId());
    }
}

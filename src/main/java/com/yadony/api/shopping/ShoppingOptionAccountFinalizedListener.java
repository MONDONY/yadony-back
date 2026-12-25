package com.yadony.api.shopping;

import com.yadony.api.auth.events.UserFinalizedEvent;
import com.yadony.api.matching.AnnouncementRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * RGPD : compte finalisé, le nom, le numéro et l'adresse où il recevait des achats en ligne quittent ses trajets.
 *
 * <p>Avant le commit, dans la transaction de la finalisation : l'annulation de ses trajets part au commit, en parallèle,
 * et réécrit toutes les colonnes d'un trajet. Lue après, la ligne est déjà vidée ; effacée après, elle pourrait revenir.
 */
@Component
public class ShoppingOptionAccountFinalizedListener {

    private final AnnouncementRepository announcements;

    public ShoppingOptionAccountFinalizedListener(AnnouncementRepository announcements) {
        this.announcements = announcements;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onUserFinalized(UserFinalizedEvent event) {
        announcements.clearShoppingOptions(event.getUserId());
    }
}

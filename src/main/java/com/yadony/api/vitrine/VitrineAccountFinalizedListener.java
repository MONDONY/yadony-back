package com.yadony.api.vitrine;

import com.yadony.api.auth.events.UserFinalizedEvent;
import com.yadony.api.common.StorageService;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

/**
 * RGPD : à la finalisation du compte, les images des affiches disparaissent du stockage et leurs lignes sont
 * supprimées en douceur. La phrase d'accroche est effacée avec le reste du profil ({@code AccountFinalizationService}).
 */
@Component
public class VitrineAccountFinalizedListener {

    private final VitrinePosterRepository posters;
    private final StorageService storage;

    public VitrineAccountFinalizedListener(VitrinePosterRepository posters, StorageService storage) {
        this.posters = posters;
        this.storage = storage;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onUserFinalized(UserFinalizedEvent event) {
        List<VitrinePosterEntity> mine = posters.findByUserId(event.getUserId());
        for (VitrinePosterEntity poster : mine) {
            storage.deleteQuietly(poster.getStorageKey());
            poster.softDelete();
        }
        posters.saveAll(mine);
    }
}

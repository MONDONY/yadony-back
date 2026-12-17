package com.yadony.api.messaging;

import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.events.BidCardAuthorizationExpiredEvent;
import com.yadony.api.matching.events.BidExpiredOnDepartureEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.UUID;

/**
 * Ferme en écriture le fil du colis quand la demande ne sera jamais acceptée (refusée, expirée,
 * annulée par l'expéditeur avant l'acceptation). Le voyageur peut en effet ouvrir ce fil avant de
 * décider, pour poser ses questions.
 *
 * <p>La lecture seule côté API est lue sur le bid
 * ({@link ConversationService#isClosedByNeverAccepted}) ; ici, après commit, le miroir Firestore
 * ({@link FirestoreService#markReadOnly}, champ {@code readOnlyAt}) pour que les règles refusent
 * tout nouveau message. Même modèle que {@link SenderNoShowConversationListener}. Les fils de
 * questions promus ont leur propre reverrouillage ({@link InquiryPromotionListener}). Aucune
 * exception ne remonte : la fermeture est un bonus, la base fait foi.
 */
@Component
public class NeverAcceptedConversationListener {

    private static final Logger log = LoggerFactory.getLogger(NeverAcceptedConversationListener.class);

    static final String READ_ONLY_REASON = "BID_NOT_ACCEPTED";

    private final ConversationRepository conversationRepository;
    private final BidRepository bidRepository;
    private final FirestoreService firestoreService;

    public NeverAcceptedConversationListener(ConversationRepository conversationRepository,
                                             BidRepository bidRepository,
                                             FirestoreService firestoreService) {
        this.conversationRepository = conversationRepository;
        this.bidRepository = bidRepository;
        this.firestoreService = firestoreService;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onBidRejected(BidRejectedEvent event) {
        lock(event.getBidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onBidExpired(BidExpiredOnDepartureEvent event) {
        lock(event.getBidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onCardAuthorizationExpired(BidCardAuthorizationExpiredEvent event) {
        lock(event.bidId());
    }

    private void lock(UUID bidId) {
        try {
            BidEntity bid = bidRepository.findById(bidId).orElse(null);
            if (bid == null) {
                return;
            }
            for (ConversationEntity conv : conversationRepository.findAllByBidId(bidId)) {
                if (ConversationService.isClosedByNeverAccepted(conv, bid)) {
                    firestoreService.markReadOnly(conv.getFirestoreConversationId(), READ_ONLY_REASON);
                }
            }
        } catch (Exception e) {
            log.error("Fermeture du fil du bid {} (demande jamais acceptée) impossible : {}",
                    bidId, e.getMessage(), e);
        }
    }
}

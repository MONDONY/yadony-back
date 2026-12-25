package com.yadony.api.messaging;

import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.events.BidAcceptedEvent;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.events.MobileMoneyPaymentConfirmedEvent;
import com.yadony.api.shopping.events.ShoppingFirstOrderRecordedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.UUID;

/**
 * Étapes d'un achat en ligne écrites dans la conversation du colis, après le commit (refonte R3) : transport payé ou
 * colis en espèces confirmé (vocaux et appels s'ouvrent à cet instant), puis première commande passée. Les deux
 * parties lisent le même texte, dans la langue de l'expéditeur comme les autres messages système : jamais de prix (le
 * voyageur voit un net, l'expéditeur un brut), de boutique, d'adresse ni de numéro.
 *
 * <p>Un identifiant fixe par étape : un événement rejoué n'écrit pas deux fois la même ligne. Un échec de la messagerie
 * est journalisé et n'atteint jamais le paiement ni la commande, déjà validés.
 */
@Component
public class ShoppingMilestoneConversationListener {

    private static final Logger log = LoggerFactory.getLogger(ShoppingMilestoneConversationListener.class);

    static final String SETTLED_ID = "shopping-settled";
    static final String ORDERED_ID = "shopping-ordered";

    private final BidRepository bidRepository;
    private final ConversationService conversationService;
    private final FirestoreService firestoreService;
    private final MessagesResolver messagesResolver;

    public ShoppingMilestoneConversationListener(BidRepository bidRepository, ConversationService conversationService,
                                                 FirestoreService firestoreService,
                                                 MessagesResolver messagesResolver) {
        this.bidRepository = bidRepository;
        this.conversationService = conversationService;
        this.firestoreService = firestoreService;
        this.messagesResolver = messagesResolver;
    }

    /** Carte et espèces : accepté veut dire réglé. Mobile money : l'accord précède le dépôt, rien n'est annoncé. */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onBidAccepted(BidAcceptedEvent event) {
        if (event.isShopping()) {
            settled(event.getBidId(), event.getTravelerId());
        }
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMobileMoneyConfirmed(MobileMoneyPaymentConfirmedEvent event) {
        if (event.shopping()) {
            settled(event.bidId(), event.travelerId());
        }
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onFirstOrder(ShoppingFirstOrderRecordedEvent event) {
        write(event.bidId(), event.travelerId(), ORDERED_ID, "conversation.shopping.ordered");
    }

    private void settled(UUID bidId, UUID travelerId) {
        write(bidId, travelerId, SETTLED_ID, null);
    }

    /** @param key texte à écrire ; {@code null} : celui du règlement, selon le moyen, une fois le colis accepté. */
    private void write(UUID bidId, UUID travelerId, String messageId, String key) {
        try {
            BidEntity bid = bidRepository.findById(bidId).orElse(null);
            if (bid == null || bid.getParcelKind() != ParcelKind.SHOPPING) {
                return;
            }
            ConversationEntity conversation =
                    conversationService.openShoppingConversation(bidId, bid.getSenderId(), travelerId);
            if (key == null && bid.getStatus() != BidStatus.ACCEPTED) {
                return;
            }
            String textKey = key != null ? key : bid.getPaymentMethod() == PaymentMethod.CASH
                    ? "conversation.shopping.settled.cash" : "conversation.shopping.settled.paid";
            firestoreService.addSystemMessageOnce(conversation.getFirestoreConversationId(), messageId,
                    messagesResolver.inEveryLanguage(bid.getSenderId(), m -> m.get(textKey)));
        } catch (Exception e) {
            log.warn("Shopping: étape {} non écrite dans la conversation du colis {} ({})", messageId, bidId,
                    e.getClass().getSimpleName());
        }
    }
}

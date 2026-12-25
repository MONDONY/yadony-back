package com.yadony.api.messaging;

import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.tracking.declaration.events.DeclarationChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Trace dans la conversation du colis chaque changement d'une déclaration de remise ou de livraison, après le
 * commit : un message système par changement, dans la langue de l'expéditeur comme les autres messages système du
 * colis.
 *
 * <p>Le texte est la clé {@code conversation.declaration.<étape>.<statut>} (minuscules, {@code _} devenu
 * {@code -}). Un statut sans clé n'écrit rien : la question posée à l'expéditeur ({@code ASKED}, aussi rejouée
 * par « Pas encore ») et le remplacement par un scan ({@code SUPERSEDED}) ne sont pas des événements pour l'autre
 * partie. Sans conversation expéditeur-voyageur pour le colis, rien n'est écrit.
 */
@Component
public class DeclarationSystemMessageListener {

    private static final Logger log = LoggerFactory.getLogger(DeclarationSystemMessageListener.class);

    static final String KEY_PREFIX = "conversation.declaration.";

    private final ConversationRepository conversationRepository;
    private final BidRepository bidRepository;
    private final FirestoreService firestoreService;
    private final MessagesResolver messagesResolver;

    public DeclarationSystemMessageListener(ConversationRepository conversationRepository,
                                            BidRepository bidRepository,
                                            FirestoreService firestoreService,
                                            MessagesResolver messagesResolver) {
        this.conversationRepository = conversationRepository;
        this.bidRepository = bidRepository;
        this.firestoreService = firestoreService;
        this.messagesResolver = messagesResolver;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onDeclarationChanged(DeclarationChangedEvent event) {
        try {
            Optional<ConversationEntity> conversation = conversationRepository.findByBidId(event.bidId());
            if (conversation.isEmpty()) {
                return;
            }
            UUID senderId = bidRepository.findPartiesById(event.bidId())
                    .map(BidRepository.BidParties::getSenderId).orElse(null);
            String key = KEY_PREFIX + event.stage().name().toLowerCase(Locale.ROOT) + "."
                    + event.status().name().toLowerCase(Locale.ROOT).replace('_', '-');
            if (messagesResolver.forUser(senderId).find(key).isEmpty()) {
                return;
            }
            firestoreService.addSystemMessage(conversation.get().getFirestoreConversationId(),
                    messagesResolver.inEveryLanguage(senderId, m -> m.get(key)));
        } catch (Exception e) {
            log.error("Message système de la déclaration {} (colis {}) impossible : {}",
                    event.declarationId(), event.bidId(), e.getMessage(), e);
        }
    }
}

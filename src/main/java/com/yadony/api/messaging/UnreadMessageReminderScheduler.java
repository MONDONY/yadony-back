package com.yadony.api.messaging;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.notifications.PushThrottle;
import com.yadony.api.notifications.PushThrottle.HeldConversation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.OptionalLong;
import java.util.UUID;

/**
 * Relance des messages retenus par le délai de calme d'une conversation ({@link PushThrottle}) : un
 * seul push à la fin du délai, et seulement si le destinataire n'a toujours pas lu.
 *
 * <p>Cas d'origine (prod, 25/12/2026) : trois messages et deux appels en quatre minutes, un seul
 * push de message ; les deux derniers messages n'ont jamais été annoncés au voyageur.
 *
 * <p>La relance rouvre un délai de calme : sans nouveau message, il n'y en a pas de seconde.
 */
@Component
public class UnreadMessageReminderScheduler {

    private static final Logger log = LoggerFactory.getLogger(UnreadMessageReminderScheduler.class);

    private final PushThrottle pushThrottle;
    private final ConversationRepository conversationRepository;
    private final UserRepository userRepository;
    private final FirestoreService firestoreService;
    private final NotificationDispatcher notificationDispatcher;

    public UnreadMessageReminderScheduler(PushThrottle pushThrottle,
                                          ConversationRepository conversationRepository,
                                          UserRepository userRepository,
                                          FirestoreService firestoreService,
                                          NotificationDispatcher notificationDispatcher) {
        this.pushThrottle = pushThrottle;
        this.conversationRepository = conversationRepository;
        this.userRepository = userRepository;
        this.firestoreService = firestoreService;
        this.notificationDispatcher = notificationDispatcher;
    }

    @Scheduled(fixedDelayString = "${yadony.notifications.unread-message-reminder.interval:PT30S}",
            initialDelayString = "PT30S")
    public void remindUnreadMessages() {
        for (HeldConversation held : pushThrottle.takeDueConversations()) {
            try {
                remind(held);
            } catch (RuntimeException e) {
                log.warn("Relance de message impossible pour la conversation {} : {}",
                        held.conversationId(), e.toString());
            }
        }
    }

    private void remind(HeldConversation held) {
        UUID recipientId = held.recipientId();
        // Relue maintenant : fermée, supprimée ou mise en sourdine pendant le délai, elle se tait.
        ConversationEntity conv = conversationRepository.findById(held.conversationId()).orElse(null);
        if (conv == null || conv.isClosed() || conv.getDeletedAt() != null
                || conv.isNotificationsMutedBy(recipientId)) {
            return;
        }
        String recipientUid = userRepository.findById(recipientId).map(UserEntity::getFirebaseUid).orElse(null);
        if (recipientUid == null) {
            return;
        }
        // Compteur illisible : on relance, une sonnerie de trop vaut mieux qu'un message manqué.
        OptionalLong unread = firestoreService.unreadCount(recipientUid, conv.getFirestoreConversationId());
        if (unread.isPresent() && unread.getAsLong() <= 0) {
            return;
        }
        UUID senderId = conv.participantAId().equals(recipientId) ? conv.getTravelerId() : conv.participantAId();
        notificationDispatcher.sendUnreadMessageReminder(recipientId, senderId, conv.getId());
    }
}

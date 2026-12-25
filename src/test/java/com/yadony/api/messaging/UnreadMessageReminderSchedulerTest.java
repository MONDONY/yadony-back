package com.yadony.api.messaging;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.notifications.PushThrottle;
import com.yadony.api.notifications.PushThrottle.HeldConversation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UnreadMessageReminderSchedulerTest {

    private static final String FIRESTORE_ID = "conv_inq_1";

    @Mock PushThrottle pushThrottle;
    @Mock ConversationRepository conversationRepository;
    @Mock UserRepository userRepository;
    @Mock FirestoreService firestoreService;
    @Mock NotificationDispatcher notificationDispatcher;
    @InjectMocks UnreadMessageReminderScheduler scheduler;

    private final UUID conversationId = UUID.randomUUID();
    private final UUID askerId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private ConversationEntity conversation;

    @BeforeEach
    void setUp() {
        conversation = ConversationEntity.forInquiry(askerId, UUID.randomUUID(), travelerId, FIRESTORE_ID);
        ReflectionTestUtils.setField(conversation, "id", conversationId);
        lenient().when(conversationRepository.findById(conversationId)).thenReturn(Optional.of(conversation));
        stubUid(travelerId, "uid-traveler");
        stubUid(askerId, "uid-asker");
    }

    private void stubUid(UUID userId, String uid) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid(uid);
        lenient().when(userRepository.findById(userId)).thenReturn(Optional.of(user));
    }

    private void heldFor(UUID recipientId) {
        when(pushThrottle.takeDueConversations()).thenReturn(List.of(new HeldConversation(recipientId, conversationId)));
    }

    @Test
    void unreadConversation_remindsTheTraveler() {
        heldFor(travelerId);
        when(firestoreService.unreadCount("uid-traveler", FIRESTORE_ID)).thenReturn(OptionalLong.of(2));

        scheduler.remindUnreadMessages();

        verify(notificationDispatcher).sendUnreadMessageReminder(travelerId, askerId, conversationId);
    }

    @Test
    void unreadConversation_remindsTheSender_whenTheTravelerWrote() {
        heldFor(askerId);
        when(firestoreService.unreadCount("uid-asker", FIRESTORE_ID)).thenReturn(OptionalLong.of(1));

        scheduler.remindUnreadMessages();

        verify(notificationDispatcher).sendUnreadMessageReminder(askerId, travelerId, conversationId);
    }

    /** Deux personnes en pleine discussion ne doivent pas sonner toutes les cinq minutes. */
    @Test
    void readConversation_staysSilent() {
        heldFor(travelerId);
        when(firestoreService.unreadCount("uid-traveler", FIRESTORE_ID)).thenReturn(OptionalLong.of(0));

        scheduler.remindUnreadMessages();

        verifyNoInteractions(notificationDispatcher);
    }

    /** Compteur illisible : une sonnerie de trop vaut mieux qu'un message manqué. */
    @Test
    void unreadableCounter_remindsAnyway() {
        heldFor(travelerId);
        when(firestoreService.unreadCount("uid-traveler", FIRESTORE_ID)).thenReturn(OptionalLong.empty());

        scheduler.remindUnreadMessages();

        verify(notificationDispatcher).sendUnreadMessageReminder(travelerId, askerId, conversationId);
    }

    @Test
    void mutedConversation_staysSilent() {
        conversation.muteNotificationsForUser(travelerId);
        heldFor(travelerId);

        scheduler.remindUnreadMessages();

        verifyNoInteractions(firestoreService, notificationDispatcher);
    }

    @Test
    void closedDeletedOrUnknownConversation_staysSilent() {
        heldFor(travelerId);
        ReflectionTestUtils.setField(conversation, "closedAt", LocalDateTime.now());
        scheduler.remindUnreadMessages();

        ReflectionTestUtils.setField(conversation, "closedAt", null);
        ReflectionTestUtils.setField(conversation, "deletedAt", LocalDateTime.now());
        scheduler.remindUnreadMessages();

        when(conversationRepository.findById(conversationId)).thenReturn(Optional.empty());
        scheduler.remindUnreadMessages();

        verifyNoInteractions(firestoreService, notificationDispatcher);
    }

    @Test
    void oneFailure_doesNotBlockTheOthers() {
        UUID broken = UUID.randomUUID();
        when(pushThrottle.takeDueConversations()).thenReturn(List.of(
                new HeldConversation(travelerId, broken), new HeldConversation(travelerId, conversationId)));
        doThrow(new IllegalStateException("base injoignable")).when(conversationRepository).findById(broken);
        when(firestoreService.unreadCount(any(), anyString())).thenReturn(OptionalLong.of(1));

        scheduler.remindUnreadMessages();

        verify(notificationDispatcher).sendUnreadMessageReminder(travelerId, askerId, conversationId);
    }
}

package com.yadony.api.notifications;

import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.vitrine.VitrinePosterRejectReason;
import com.yadony.api.vitrine.events.VitrinePosterReviewedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.yadony.api.common.i18n.Messages;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VitrineNotificationListenerTest {

    @Mock NotificationDispatcher dispatcher;

    private final UUID userId = UUID.randomUUID();

    @Test
    void approvedPosterSendsTheApprovedPush() {
        when(dispatcher.messagesFor(userId)).thenReturn(TestMessages.fr());

        new VitrineNotificationListener(dispatcher).onReviewed(new VitrinePosterReviewedEvent(userId, true, null));

        verify(dispatcher).notifyUser(eq(userId), eq("Votre affiche est en ligne"),
                eq("Elle apparaît maintenant en haut de votre profil."),
                eq(Map.of("type", "VITRINE_POSTER_APPROVED")));
    }

    @Test
    void rejectedPosterSendsTheReadableReason_inFrench() {
        when(dispatcher.messagesFor(userId)).thenReturn(TestMessages.fr());

        new VitrineNotificationListener(dispatcher)
                .onReviewed(new VitrinePosterReviewedEvent(userId, false, VitrinePosterRejectReason.PHONE_NUMBER));

        verify(dispatcher).notifyUser(eq(userId), eq("Affiche refusée"),
                eq("Motif : numéro de téléphone visible. Envoyez-en une autre."),
                eq(Map.of("type", "VITRINE_POSTER_REJECTED")));
    }

    @Test
    void rejectedPosterSendsTheReadableReason_inEnglish() {
        when(dispatcher.messagesFor(userId)).thenReturn(TestMessages.en());

        new VitrineNotificationListener(dispatcher)
                .onReviewed(new VitrinePosterReviewedEvent(userId, false, VitrinePosterRejectReason.BLURRY));

        verify(dispatcher).notifyUser(eq(userId), eq("Poster declined"), eq("Reason: blurry photo. Send another one."),
                eq(Map.of("type", "VITRINE_POSTER_REJECTED")));
    }

    @Test
    void rejectedWithoutReasonFallsBackToOther() {
        when(dispatcher.messagesFor(userId)).thenReturn(TestMessages.fr());

        new VitrineNotificationListener(dispatcher).onReviewed(new VitrinePosterReviewedEvent(userId, false, null));

        verify(dispatcher).notifyUser(eq(userId), eq("Affiche refusée"),
                eq("Motif : règles non respectées. Envoyez-en une autre."), eq(Map.of("type", "VITRINE_POSTER_REJECTED")));
    }

    /** Le serveur refuse ou tronque un push au-delà des caps : chaque motif doit tenir, en français comme en anglais. */
    @ParameterizedTest
    @EnumSource(VitrinePosterRejectReason.class)
    void everyTextFitsTheNotificationCaps(VitrinePosterRejectReason reason) {
        for (Messages m : List.of(TestMessages.fr(), TestMessages.en())) {
            NotificationText rejected = NotificationTexts.vitrinePosterRejected(m,
                    m.get("vitrine.poster.reject-reason." + reason.name()));
            NotificationText approved = NotificationTexts.vitrinePosterApproved(m);
            for (NotificationText t : List.of(rejected, approved)) {
                assertThat(t.title().length()).as(t.title()).isLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
                assertThat(t.body().length()).as(t.body()).isLessThanOrEqualTo(NotificationCaps.BODY_MAX);
            }
        }
    }
}

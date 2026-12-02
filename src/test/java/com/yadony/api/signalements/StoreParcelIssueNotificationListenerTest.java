package com.yadony.api.signalements;

import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessageSourceFactory;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.notifications.NotificationCaps;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.signalements.events.StoreParcelIssueReportedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StoreParcelIssueNotificationListenerTest {

    private static final String WORST_NUMBER = "DNY999999999";

    private NotificationDispatcher dispatcher;
    private BidRepository bids;
    private StoreParcelIssueNotificationListener listener;
    private final UUID companyId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID keeperId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        dispatcher = mock(NotificationDispatcher.class);
        bids = mock(BidRepository.class);
        BidEntity bid = new BidEntity();
        bid.setTrackingNumber(WORST_NUMBER);
        bid.setRecipientPhone("+2250701020304");
        bid.setRecipientName("Kouadio Brou");
        when(bids.findById(bidId)).thenReturn(Optional.of(bid));
        when(dispatcher.messagesFor(any())).thenReturn(new Messages(MessageSourceFactory.create(), AppLanguage.FR));
        listener = new StoreParcelIssueNotificationListener(new StoreParcelIssueNotifier(dispatcher));
    }

    private StoreParcelIssueReportedEvent event(ReportReason reason, UUID reporterId) {
        return event(reason, reporterId, bids.findById(bidId).map(BidEntity::getTrackingNumber).orElse(null));
    }

    private StoreParcelIssueReportedEvent event(ReportReason reason, UUID reporterId, String trackingNumber) {
        return new StoreParcelIssueReportedEvent(UUID.randomUUID(), bidId, trackingNumber, companyId, senderId,
                reporterId, reason);
    }

    @Test
    void company_and_sender_are_notified_with_the_bid_in_the_data() {
        listener.onReported(event(ReportReason.PARCEL_DAMAGED, keeperId));

        ArgumentCaptor<Map<String, String>> data = captor();
        verify(dispatcher).notifyUser(eq(companyId), any(), any(), data.capture());
        assertThat(data.getValue()).containsEntry("type", "STORE_PARCEL_ISSUE")
                .containsEntry("bidId", bidId.toString()).hasSize(2);
        verify(dispatcher).notifyUser(eq(senderId), any(), any(), anyMap());
        verify(dispatcher, never()).notifyUser(eq(keeperId), any(), any(), anyMap());
    }

    @Test
    void the_reporter_is_never_notified_of_own_report() {
        listener.onReported(event(ReportReason.PARCEL_MISSING, companyId));
        verify(dispatcher, never()).notifyUser(eq(companyId), any(), any(), anyMap());
        verify(dispatcher).notifyUser(eq(senderId), any(), any(), anyMap());
    }

    @Test
    void a_failing_recipient_does_not_stop_the_other() {
        doThrow(new IllegalStateException("push KO")).when(dispatcher)
                .notifyUser(eq(companyId), any(), any(), anyMap());
        listener.onReported(event(ReportReason.PARCEL_OPENED, keeperId));
        verify(dispatcher).notifyUser(eq(senderId), any(), any(), anyMap());
    }

    @Test
    void unknown_bid_notifies_nobody() {
        when(bids.findById(bidId)).thenReturn(Optional.empty());
        listener.onReported(event(ReportReason.WRONG_PARCEL, keeperId));
        verify(dispatcher, never()).notifyUser(any(), any(), any(), anyMap());
    }

    @Test
    void texts_fit_the_caps_in_both_languages_for_every_reason_without_phone_name_or_dash() {
        for (AppLanguage lang : AppLanguage.values()) {
            when(dispatcher.messagesFor(any())).thenReturn(new Messages(MessageSourceFactory.create(), lang));
            for (ReportReason reason : ReportReason.values()) {
                if (!reason.isParcelIssue()) {
                    continue;
                }
                org.mockito.Mockito.clearInvocations(dispatcher);
                listener.onReported(event(reason, keeperId));
                ArgumentCaptor<String> titles = ArgumentCaptor.forClass(String.class);
                ArgumentCaptor<String> bodies = ArgumentCaptor.forClass(String.class);
                verify(dispatcher, org.mockito.Mockito.times(2)).notifyUser(any(), titles.capture(),
                        bodies.capture(), anyMap());
                for (int i = 0; i < 2; i++) {
                    String title = titles.getAllValues().get(i);
                    String body = bodies.getAllValues().get(i);
                    String label = reason + " " + lang + " " + i;
                    assertThat(title).as(label).isNotBlank().hasSizeLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
                    assertThat(body).as(label).isNotBlank().hasSizeLessThanOrEqualTo(NotificationCaps.BODY_MAX)
                            .contains(WORST_NUMBER);
                    assertThat(title + body).as(label).doesNotContain("—", "→", "+225", "Kouadio", "{0}", "{1}");
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, String>> captor() {
        return ArgumentCaptor.forClass((Class<Map<String, String>>) (Class<?>) Map.class);
    }
}

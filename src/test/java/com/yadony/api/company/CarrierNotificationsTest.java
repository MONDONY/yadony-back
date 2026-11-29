package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.cancellation.events.TripCancelledEvent;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessageSourceFactory;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.company.events.CarrierAssignedEvent;
import com.yadony.api.company.events.CarrierRemovedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.notifications.NotificationCaps;
import com.yadony.api.notifications.NotificationDispatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CarrierNotificationsTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final UserRepository users = mock(UserRepository.class);
    private final BidRepository bids = mock(BidRepository.class);
    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);

    private final UUID companyId = UUID.randomUUID();
    private final UUID carrierId = UUID.randomUUID();
    private AnnouncementEntity trip;
    private CarrierNotificationListener listener;

    @BeforeEach
    void setUp() {
        trip = new AnnouncementEntity();
        ReflectionTestUtils.setField(trip, "id", UUID.randomUUID());
        trip.setTravelerId(companyId);
        trip.setArrivalCity("Abidjan");
        when(announcements.findById(trip.getId())).thenReturn(Optional.of(trip));
        UserEntity company = new UserEntity();
        ReflectionTestUtils.setField(company, "id", companyId);
        company.setBusinessName("Acme Transit");
        UserEntity member = new UserEntity();
        ReflectionTestUtils.setField(member, "id", carrierId);
        member.setUsername("moussa");
        member.setFirstName("Prénom");
        when(users.findById(companyId)).thenReturn(Optional.of(company));
        when(users.findById(carrierId)).thenReturn(Optional.of(member));
        when(dispatcher.messagesFor(any())).thenReturn(new Messages(MessageSourceFactory.create(), AppLanguage.FR));
        listener = new CarrierNotificationListener(new CarrierNotifications(dispatcher, users, bids), announcements);
    }

    private static boolean type(Map<String, String> d, String type) {
        return type.equals(d.get("type"));
    }

    @Test
    void assigned_notifies_the_carrier_once() {
        listener.onAssigned(new CarrierAssignedEvent(trip.getId(), companyId, carrierId));

        verify(dispatcher).notifyUser(eq(carrierId), any(), contains("Abidjan"),
                argThat((Map<String, String> d) -> type(d, "CARRIER_ASSIGNED")
                        && trip.getId().toString().equals(d.get("announcementId"))));
    }

    @Test
    void later_leg_of_a_multi_leg_trip_does_not_renotify_the_carrier() {
        listener.onAssigned(new CarrierAssignedEvent(trip.getId(), companyId, carrierId, null, false));

        verify(dispatcher, never()).notifyUser(any(), any(), any(), anyMap());
    }

    @Test
    void removed_notifies_the_carrier_and_the_booked_senders_once_each() {
        UUID sender = UUID.randomUUID();
        when(bids.findDistinctSenderIdsByAnnouncementIdAndStatusIn(eq(trip.getId()), any()))
                .thenReturn(List.of(sender));

        listener.onRemoved(new CarrierRemovedEvent(trip.getId(), companyId, carrierId));

        verify(dispatcher).notifyUser(eq(carrierId), any(), any(),
                argThat((Map<String, String> d) -> type(d, "CARRIER_REMOVED")));
        verify(dispatcher, times(1)).notifyUser(eq(sender), any(), contains("Abidjan"),
                argThat((Map<String, String> d) -> type(d, "CARRIER_CHANGED")));
    }

    @Test
    void replacement_notifies_senders_once_on_the_assignment_not_on_the_removal() {
        UUID sender = UUID.randomUUID();
        UUID newCarrier = UUID.randomUUID();
        when(bids.findDistinctSenderIdsByAnnouncementIdAndStatusIn(eq(trip.getId()), any()))
                .thenReturn(List.of(sender));

        listener.onRemoved(new CarrierRemovedEvent(trip.getId(), companyId, carrierId, true));
        listener.onAssigned(new CarrierAssignedEvent(trip.getId(), companyId, newCarrier, carrierId, true));

        verify(dispatcher, times(1)).notifyUser(eq(sender), any(), any(),
                argThat((Map<String, String> d) -> type(d, "CARRIER_CHANGED")));
    }

    @Test
    void first_assignment_after_bookings_notifies_each_committed_sender_once() {
        UUID sender = UUID.randomUUID();
        when(bids.findDistinctSenderIdsByAnnouncementIdAndStatusIn(eq(trip.getId()), any()))
                .thenReturn(List.of(sender));

        listener.onAssigned(new CarrierAssignedEvent(trip.getId(), companyId, carrierId));

        verify(dispatcher, times(1)).notifyUser(eq(sender), any(), any(),
                argThat((Map<String, String> d) -> type(d, "CARRIER_CHANGED")));
    }

    @Test
    void first_assignment_without_committed_parcel_notifies_no_sender() {
        when(bids.findDistinctSenderIdsByAnnouncementIdAndStatusIn(eq(trip.getId()), any())).thenReturn(List.of());

        listener.onAssigned(new CarrierAssignedEvent(trip.getId(), companyId, carrierId));

        verify(dispatcher, never()).notifyUser(any(), any(), any(),
                argThat((Map<String, String> d) -> type(d, "CARRIER_CHANGED")));
    }

    @Test
    void later_leg_removed_does_not_renotify_the_carrier_but_senders_still_hear() {
        UUID sender = UUID.randomUUID();
        when(bids.findDistinctSenderIdsByAnnouncementIdAndStatusIn(eq(trip.getId()), any()))
                .thenReturn(List.of(sender));

        listener.onRemoved(new CarrierRemovedEvent(trip.getId(), companyId, carrierId, false, false));

        verify(dispatcher, never()).notifyUser(eq(carrierId), any(), any(), anyMap());
        verify(dispatcher).notifyUser(eq(sender), any(), any(), anyMap());
    }

    @Test
    void one_failing_sender_does_not_stop_the_next_ones() {
        UUID s1 = UUID.randomUUID();
        UUID s2 = UUID.randomUUID();
        when(bids.findDistinctSenderIdsByAnnouncementIdAndStatusIn(eq(trip.getId()), any()))
                .thenReturn(List.of(s1, s2));
        org.mockito.Mockito.doThrow(new IllegalStateException("boom")).when(dispatcher)
                .notifyUser(eq(s1), any(), any(), anyMap());

        listener.onAssigned(new CarrierAssignedEvent(trip.getId(), companyId, carrierId));

        verify(dispatcher).notifyUser(eq(s2), any(), any(), anyMap());
    }

    @Test
    void member_name_falls_back_on_the_public_display_name() {
        new CarrierNotifications(dispatcher, users, bids).companyDetached(companyId, carrierId, 2);

        verify(dispatcher).notifyUser(eq(companyId), any(), contains("Prénom"), anyMap());
    }

    @Test
    void cancelled_trip_notifies_its_carrier() {
        ReflectionTestUtils.setField(trip, "carrierId", carrierId);
        trip.setStatus(com.yadony.api.matching.AnnouncementStatus.CANCELLED);

        listener.onTripCancelled(new TripCancelledEvent(trip.getId(), companyId, List.of(), "x", List.of()));

        verify(dispatcher).notifyUser(eq(carrierId), any(), contains("Abidjan"),
                argThat((Map<String, String> d) -> type(d, "CARRIER_TRIP_CANCELLED")));
    }

    @Test
    void single_parcel_cancellation_on_a_live_trip_notifies_nobody() {
        ReflectionTestUtils.setField(trip, "carrierId", carrierId);
        trip.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);

        listener.onTripCancelled(new TripCancelledEvent(trip.getId(), companyId, List.of(), "x", List.of()));

        verify(dispatcher, never()).notifyUser(any(), any(), any(), anyMap());
    }

    @Test
    void cancelled_trip_without_carrier_notifies_nobody() {
        listener.onTripCancelled(new TripCancelledEvent(trip.getId(), companyId, List.of(), "x", List.of()));

        verify(dispatcher, never()).notifyUser(any(), any(), any(), anyMap());
    }

    @Test
    void company_is_told_how_many_trips_were_detached_and_nothing_when_zero() {
        CarrierNotifications notifications = new CarrierNotifications(dispatcher, users, bids);

        notifications.companyDetached(companyId, carrierId, 0);
        verify(dispatcher, never()).notifyUser(any(), any(), any(), anyMap());

        notifications.companyDetached(companyId, carrierId, 3);
        verify(dispatcher).notifyUser(eq(companyId), any(), contains("3"),
                argThat((Map<String, String> d) -> type(d, "COMPANY_CARRIER_DETACHED")));
    }

    @Test
    void texts_fit_the_caps_in_both_languages_without_arrow_or_em_dash() {
        for (AppLanguage lang : AppLanguage.values()) {
            Messages m = new Messages(MessageSourceFactory.create(), lang);
            for (String key : List.of("carrier-cancelled", "carrier-changed", "carrier-detached", "carrier-reminder",
                    "carrier-fallback")) {
                String title = m.get("notification." + key + ".title");
                String body = "carrier-detached".equals(key)
                        ? m.get("notification." + key + ".body",
                                NotificationCaps.truncateAtWord("Nom de société très long", 20), "12")
                        : m.get("notification." + key + ".body", "Yamoussoukro");
                assertThat(title.length()).as(key + " title " + lang).isLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
                assertThat(body.length()).as(key + " body " + lang).isLessThanOrEqualTo(NotificationCaps.BODY_MAX);
                assertThat(title + body).doesNotContain("—", "→");
            }
        }
    }

    @Test
    void company_reminder_and_fallback_notify_the_company_about_the_trip() {
        CarrierNotifications notifications = new CarrierNotifications(dispatcher, users, bids);

        notifications.companyReminder(companyId, trip);
        notifications.companyFallback(companyId, trip);

        verify(dispatcher).notifyUser(eq(companyId), any(), contains("Abidjan"),
                argThat((Map<String, String> d) -> type(d, "COMPANY_CARRIER_REMINDER")));
        verify(dispatcher).notifyUser(eq(companyId), any(), contains("Abidjan"),
                argThat((Map<String, String> d) -> type(d, "COMPANY_CARRIER_FALLBACK")));
    }
}

package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessageSourceFactory;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.company.events.CompanyStatusLostEvent;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.notifications.NotificationCaps;
import com.yadony.api.notifications.NotificationDispatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CompanyStatusLostListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final UserRepository users = mock(UserRepository.class);
    private final BidRepository bids = mock(BidRepository.class);
    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final AuditService audit = mock(AuditService.class);

    private final UUID companyId = UUID.randomUUID();
    private final UUID carrierA = UUID.randomUUID();
    private final UUID carrierB = UUID.randomUUID();
    private CompanyStatusLostListener listener;

    @BeforeEach
    void setUp() {
        UserEntity company = new UserEntity();
        ReflectionTestUtils.setField(company, "id", companyId);
        company.setUsername("acme");
        when(users.findById(companyId)).thenReturn(Optional.of(company));
        when(dispatcher.messagesFor(any())).thenReturn(new Messages(MessageSourceFactory.create(), AppLanguage.FR));
        listener = new CompanyStatusLostListener(new CarrierNotifications(dispatcher, users, bids), announcements,
                audit);
    }

    private static boolean type(Map<String, String> d, String type) {
        return type.equals(d.get("type"));
    }

    @Test
    void company_and_active_carriers_are_notified() {
        when(announcements.findDistinctCarrierIdsOfUpcomingTripsByCompany(companyId))
                .thenReturn(List.of(carrierA, carrierB));

        listener.onCompanyStatusLost(new CompanyStatusLostEvent(companyId));

        verify(dispatcher).notifyUser(eq(companyId), any(), any(),
                argThat((Map<String, String> d) -> type(d, "COMPANY_STATUS_LOST")));
        verify(dispatcher).notifyUser(eq(carrierA), any(), any(),
                argThat((Map<String, String> d) -> type(d, "CARRIER_COMPANY_STATUS_LOST")));
        verify(dispatcher).notifyUser(eq(carrierB), any(), any(),
                argThat((Map<String, String> d) -> type(d, "CARRIER_COMPANY_STATUS_LOST")));
        verify(audit).log(eq("USER"), eq(companyId), eq("COMPANY_STATUS_LOST"), eq(null),
                argThat((Map<String, Object> p) -> Integer.valueOf(2).equals(p.get("carriersNotified"))));
    }

    @Test
    void no_carrier_with_upcoming_trips_means_only_the_company_is_notified() {
        when(announcements.findDistinctCarrierIdsOfUpcomingTripsByCompany(companyId)).thenReturn(List.of());

        listener.onCompanyStatusLost(new CompanyStatusLostEvent(companyId));

        verify(dispatcher).notifyUser(eq(companyId), any(), any(),
                argThat((Map<String, String> d) -> type(d, "COMPANY_STATUS_LOST")));
        verify(dispatcher, never()).notifyUser(eq(carrierA), any(), any(), anyMap());
        verify(audit).log(eq("USER"), eq(companyId), eq("COMPANY_STATUS_LOST"), eq(null),
                argThat((Map<String, Object> p) -> Integer.valueOf(0).equals(p.get("carriersNotified"))));
    }

    @Test
    void a_failure_on_one_recipient_does_not_stop_the_others() {
        when(announcements.findDistinctCarrierIdsOfUpcomingTripsByCompany(companyId))
                .thenReturn(List.of(carrierA, carrierB));
        doThrow(new IllegalStateException("boom")).when(dispatcher).notifyUser(eq(companyId), any(), any(), anyMap());
        doThrow(new IllegalStateException("boom")).when(dispatcher).notifyUser(eq(carrierA), any(), any(), anyMap());

        listener.onCompanyStatusLost(new CompanyStatusLostEvent(companyId));

        verify(dispatcher).notifyUser(eq(carrierB), any(), any(),
                argThat((Map<String, String> d) -> type(d, "CARRIER_COMPANY_STATUS_LOST")));
        verify(audit).log(eq("USER"), eq(companyId), eq("COMPANY_STATUS_LOST"), eq(null),
                argThat((Map<String, Object> p) -> Integer.valueOf(1).equals(p.get("carriersNotified"))));
    }

    @Test
    void texts_fit_the_caps_in_both_languages_without_arrow_or_em_dash() {
        for (AppLanguage lang : AppLanguage.values()) {
            Messages m = new Messages(MessageSourceFactory.create(), lang);
            String longName = NotificationCaps.truncateAtWord("Nom de société très long", 14);
            for (String key : List.of("company-status-lost", "carrier-company-status-lost")) {
                String title = m.get("notification." + key + ".title");
                String body = "company-status-lost".equals(key) ? m.get("notification." + key + ".body")
                        : m.get("notification." + key + ".body", longName);
                assertThat(title.length()).as(key + " title " + lang).isLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
                assertThat(body.length()).as(key + " body " + lang).isLessThanOrEqualTo(NotificationCaps.BODY_MAX);
                assertThat(title + body).doesNotContain("—", "→", "''");
            }
        }
    }
}

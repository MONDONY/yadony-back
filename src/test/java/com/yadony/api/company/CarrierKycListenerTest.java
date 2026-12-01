package com.yadony.api.company;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.company.events.CarrierRemovedEvent;
import com.yadony.api.kyc.events.UserKycRevokedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CarrierKycListenerTest {

    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");

    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final BidRepository bids = mock(BidRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CompanyMemberRepository memberLinks = mock(CompanyMemberRepository.class);
    private final CarrierNotifications notifications = mock(CarrierNotifications.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

    private final UUID companyId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();
    private CarrierKycListener listener;

    @BeforeEach
    void setUp() {
        CarrierAssignmentService service = new CarrierAssignmentService(announcements, bids, users,
                new CompanyPolicy(users, org.mockito.Mockito.mock(com.yadony.api.gppro.CompanyProofRepository.class)), mock(CompanyMemberService.class), mock(AuditService.class), events,
                Clock.fixed(NOW, ZoneOffset.UTC), CompanyProperties.defaults(true), mock(BlockVisibility.class),
                mock(com.yadony.api.travelerstatus.WeeklyTripCapService.class), mock(StoreViews.class),
                new StoreRules(mock(CompanyMemberRepository.class), mock(StoreRepository.class),
                        CompanyProperties.defaults(true)));
        listener = new CarrierKycListener(service, memberLinks, notifications);
        when(memberLinks.findByMemberIdAndStatusOrderByInvitedAtDesc(userId, CompanyMemberStatus.ACCEPTED))
                .thenReturn(List.of(new CompanyMemberEntity(companyId, userId, OffsetDateTime.now(ZoneOffset.UTC))));
    }

    private AnnouncementEntity carried(LocalDate date) {
        AnnouncementEntity a = new AnnouncementEntity();
        ReflectionTestUtils.setField(a, "id", UUID.randomUUID());
        ReflectionTestUtils.setField(a, "carrierId", userId);
        a.setTravelerId(companyId);
        a.setDepartureDate(date);
        a.setDepartureTime(LocalTime.of(10, 0));
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        return a;
    }

    @Test
    void kyc_revoked_detaches_carrier_from_trips_without_remittance_and_notifies_company() {
        AnnouncementEntity a = carried(LocalDate.of(2026, 12, 10));
        AnnouncementEntity b = carried(LocalDate.of(2026, 12, 12));
        when(announcements.findByTravelerIdAndCarrierId(companyId, userId)).thenReturn(List.of(a, b));
        when(announcements.countRemittedBids(any())).thenReturn(0L);

        listener.onKycRevoked(new UserKycRevokedEvent(userId, "DOC_EXPIRED", UUID.randomUUID()));

        verify(announcements).assignCarrier(a.getId(), null);
        verify(announcements).assignCarrier(b.getId(), null);
        verify(events).publishEvent(new CarrierRemovedEvent(a.getId(), companyId, userId, false));
        verify(notifications).companyDetached(companyId, userId, 2);
    }

    @Test
    void kyc_revoked_keeps_carrier_on_trip_with_remitted_parcel() {
        AnnouncementEntity remitted = carried(LocalDate.of(2026, 12, 10));
        when(announcements.findByTravelerIdAndCarrierId(companyId, userId)).thenReturn(List.of(remitted));
        when(announcements.countRemittedBids(remitted.getId())).thenReturn(1L);

        listener.onKycRevoked(new UserKycRevokedEvent(userId, "DOC_EXPIRED"));

        verify(announcements, never()).assignCarrier(eq(remitted.getId()), any());
        verify(notifications).companyDetached(companyId, userId, 0);
    }

    @Test
    void kyc_revoked_for_user_in_no_team_does_nothing() {
        when(memberLinks.findByMemberIdAndStatusOrderByInvitedAtDesc(userId, CompanyMemberStatus.ACCEPTED))
                .thenReturn(List.of());

        listener.onKycRevoked(new UserKycRevokedEvent(userId, "DOC_EXPIRED"));

        verify(announcements, never()).assignCarrier(any(), any());
        org.mockito.Mockito.verifyNoInteractions(notifications);
    }
}

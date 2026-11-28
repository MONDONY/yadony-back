package com.yadony.api.company;

import com.yadony.api.addressbook.invitation.LookupRateLimiter;
import com.yadony.api.addressbook.invitation.UsernameLookupService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessageSourceFactory;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.company.events.CompanyMemberRemovedEvent;
import com.yadony.api.notifications.NotificationDispatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Collection;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CompanyMemberServiceTest {

    private final CompanyMemberRepository repository = mock(CompanyMemberRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CompanyPolicy policy = new CompanyPolicy(users, org.mockito.Mockito.mock(com.yadony.api.gppro.CompanyProofRepository.class));
    private final NotificationDispatcher notifications = mock(NotificationDispatcher.class);
    private final AuditService audit = mock(AuditService.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private Instant now = Instant.parse("2026-11-28T10:00:00Z");
    private final Clock clock = new Clock() {
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };
    private final BlockVisibility blocks = mock(BlockVisibility.class);
    private final LookupRateLimiter limiter = mock(LookupRateLimiter.class);
    private final List<CompanyMemberEntity> store = new ArrayList<>();

    private CompanyMemberService service;
    private UserEntity company;
    private UserEntity traveler;

    private static UserEntity user(String username, boolean company) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
        u.setUsername(username);
        if (company) {
            u.setGpPro(true);
            u.setBusinessName("Acme");
            u.setBusinessCountry("FR");
        }
        return u;
    }

    @BeforeEach
    void setUp() {
        company = user("acme", true);
        traveler = user("moussa", false);
        for (UserEntity u : List.of(company, traveler)) {
            when(users.findById(u.getId())).thenReturn(Optional.of(u));
            when(users.findByUsernameIgnoreCase(u.getUsername())).thenReturn(Optional.of(u));
        }
        when(repository.save(any())).thenAnswer(inv -> {
            CompanyMemberEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                ReflectionTestUtils.setField(e, "id", UUID.randomUUID());
                store.add(e);
            }
            return e;
        });
        when(repository.findById(any())).thenAnswer(inv ->
                store.stream().filter(e -> e.getId().equals(inv.getArgument(0))).findFirst());
        when(repository.existsByCompanyIdAndMemberIdAndStatusIn(any(), any(), any())).thenAnswer(inv -> {
            Collection<CompanyMemberStatus> statuses = inv.getArgument(2);
            return store.stream().anyMatch(e -> e.getCompanyId().equals(inv.getArgument(0))
                    && e.getMemberId().equals(inv.getArgument(1)) && statuses.contains(e.getStatus()));
        });
        Messages fr = new Messages(MessageSourceFactory.create(), AppLanguage.FR);
        when(notifications.messagesFor(any())).thenReturn(fr);
        when(limiter.tryAcquire(any())).thenReturn(true);
        when(repository.countByCompanyIdAndStatus(any(), any())).thenAnswer(inv ->
                store.stream().filter(e -> e.getCompanyId().equals(inv.getArgument(0))
                        && e.getStatus() == inv.getArgument(1)).count());
        when(repository.findFirstByCompanyIdAndMemberIdAndStatusInOrderByRespondedAtDesc(any(), any(), any()))
                .thenAnswer(inv -> store.stream().filter(e -> e.getCompanyId().equals(inv.getArgument(0))
                        && e.getMemberId().equals(inv.getArgument(1))
                        && ((Collection<CompanyMemberStatus>) inv.getArgument(2)).contains(e.getStatus()))
                        .max(java.util.Comparator.comparing(CompanyMemberEntity::getRespondedAt)));
        when(repository.findByCompanyIdAndStatusInOrderByInvitedAtDesc(any(), any())).thenAnswer(inv ->
                store.stream().filter(e -> e.getCompanyId().equals(inv.getArgument(0))
                        && ((Collection<CompanyMemberStatus>) inv.getArgument(1)).contains(e.getStatus())).toList());
        when(repository.findByMemberIdAndStatusOrderByInvitedAtDesc(any(), any())).thenAnswer(inv ->
                store.stream().filter(e -> e.getMemberId().equals(inv.getArgument(0))
                        && e.getStatus() == inv.getArgument(1)).toList());
        when(repository.saveAndFlush(any())).thenAnswer(inv -> repository.save(inv.getArgument(0)));
        service = new CompanyMemberService(repository, users, policy,
                new UsernameLookupService(users, blocks, limiter), notifications, audit, events, clock,
                new CompanyProperties(48, 7, 7, 50), blocks);
    }

    private UUID invited() {
        return service.invite(company.getId(), "moussa").id();
    }

    private void assertRefused(Runnable call, HttpStatus status, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
    }

    @Test
    void invite_by_username_creates_invited_link_and_notifies_member() {
        var response = service.invite(company.getId(), "Moussa");

        assertThat(response.status()).isEqualTo("INVITED");
        assertThat(response.username()).isEqualTo("moussa");
        verify(notifications).notifyUser(eq(traveler.getId()), any(), any(), anyMap());
        verify(audit).log(eq("COMPANY_MEMBER"), any(), eq("COMPANY_MEMBER_INVITED"), eq(company.getId()), anyMap());
    }

    @Test
    void invite_self_is_rejected_422() {
        assertRefused(() -> service.invite(company.getId(), "acme"),
                HttpStatus.UNPROCESSABLE_ENTITY, "company-member-self");
    }

    @Test
    void invite_by_non_company_is_403() {
        assertRefused(() -> service.invite(traveler.getId(), "acme"), HttpStatus.FORBIDDEN, "company-required");
    }

    @Test
    void invite_unknown_username_is_404_generic() {
        assertRefused(() -> service.invite(company.getId(), "personne"), HttpStatus.NOT_FOUND, "user-not-found");
    }

    @Test
    void invite_twice_is_409_company_member_exists() {
        invited();
        assertRefused(() -> service.invite(company.getId(), "moussa"), HttpStatus.CONFLICT, "company-member-exists");
    }

    @Test
    void invite_after_refusal_creates_new_invitation() {
        UUID first = invited();
        service.respond(traveler.getId(), first, false);
        now = now.plus(java.time.Duration.ofDays(8));

        UUID second = service.invite(company.getId(), "moussa").id();

        assertThat(second).isNotEqualTo(first);
        assertThat(store).hasSize(2);
        assertThat(store.get(0).getStatus()).isEqualTo(CompanyMemberStatus.REFUSED);
    }

    @Test
    void accept_makes_member_accepted() {
        UUID link = invited();
        service.respond(traveler.getId(), link, true);

        assertThat(store.get(0).getStatus()).isEqualTo(CompanyMemberStatus.ACCEPTED);
        assertThat(store.get(0).getRespondedAt()).isNotNull();
        verify(notifications).notifyUser(eq(company.getId()), any(), any(), anyMap());
        verify(audit).log(eq("COMPANY_MEMBER"), eq(link), eq("COMPANY_MEMBER_ACCEPTED"), eq(traveler.getId()), anyMap());
    }

    @Test
    void accept_by_other_user_is_403() {
        UUID link = invited();
        assertRefused(() -> service.respond(company.getId(), link, true),
                HttpStatus.FORBIDDEN, "company-member-forbidden");
    }

    @Test
    void remove_sets_REMOVED_and_publishes_event() {
        UUID link = invited();
        service.respond(traveler.getId(), link, true);

        service.remove(company.getId(), link);

        assertThat(store.get(0).getStatus()).isEqualTo(CompanyMemberStatus.REMOVED);
        ArgumentCaptor<CompanyMemberRemovedEvent> event = ArgumentCaptor.forClass(CompanyMemberRemovedEvent.class);
        verify(events).publishEvent(event.capture());
        assertThat(event.getValue()).isEqualTo(new CompanyMemberRemovedEvent(company.getId(), traveler.getId()));
    }

    @Test
    void leave_sets_LEFT_and_publishes_event() {
        UUID link = invited();
        service.respond(traveler.getId(), link, true);

        service.leave(traveler.getId(), link);

        assertThat(store.get(0).getStatus()).isEqualTo(CompanyMemberStatus.LEFT);
        verify(events).publishEvent(new CompanyMemberRemovedEvent(company.getId(), traveler.getId()));
    }

    @Test
    void a_traveler_can_belong_to_two_companies() {
        UserEntity other = user("globex", true);
        when(users.findById(other.getId())).thenReturn(Optional.of(other));
        UUID first = invited();
        UUID second = service.invite(other.getId(), "moussa").id();
        service.respond(traveler.getId(), first, true);
        service.respond(traveler.getId(), second, true);

        when(repository.existsByCompanyIdAndMemberIdAndStatus(any(), any(), any())).thenAnswer(inv ->
                store.stream().anyMatch(e -> e.getCompanyId().equals(inv.getArgument(0))
                        && e.getMemberId().equals(inv.getArgument(1)) && e.getStatus() == inv.getArgument(2)));
        assertThat(service.isAcceptedMember(company.getId(), traveler.getId())).isTrue();
        assertThat(service.isAcceptedMember(other.getId(), traveler.getId())).isTrue();
    }

    @Test
    void invite_over_hourly_quota_is_429() {
        when(limiter.tryAcquire(company.getId())).thenReturn(false);
        assertRefused(() -> service.invite(company.getId(), "moussa"),
                HttpStatus.TOO_MANY_REQUESTS, "recipient-lookup-quota");
    }

    @Test
    void invite_blocked_user_is_same_404_as_unknown_in_both_directions() {
        when(blocks.isHidden(company.getId(), traveler.getId())).thenReturn(true);
        assertRefused(() -> service.invite(company.getId(), "moussa"), HttpStatus.NOT_FOUND, "user-not-found");
        // Blocage symétrique : le contrat BlockVisibility masque dans les deux sens, ici l'appel est fait
        // avec la société comme observateur, comme pour toute recherche par identifiant.
        verify(blocks).isHidden(company.getId(), traveler.getId());
    }

    @Test
    void invite_malformed_username_is_404_without_db_lookup() {
        assertRefused(() -> service.invite(company.getId(), "a b!"), HttpStatus.NOT_FOUND, "user-not-found");
        Mockito.verify(users, Mockito.never()).findByUsernameIgnoreCase(any());
    }

    @Test
    void concurrent_invite_unique_violation_is_409_not_500() {
        Mockito.doThrow(new DataIntegrityViolationException("uq_company_members_live"))
                .when(repository).saveAndFlush(any());
        assertRefused(() -> service.invite(company.getId(), "moussa"), HttpStatus.CONFLICT, "company-member-exists");
    }

    @Test
    void reinvite_during_cooldown_is_409_after_refusal_departure_and_removal() {
        UUID refused = invited();
        service.respond(traveler.getId(), refused, false);
        assertRefused(() -> service.invite(company.getId(), "moussa"), HttpStatus.CONFLICT, "company-invitation-cooldown");

        now = now.plus(java.time.Duration.ofDays(8));
        UUID second = invited();
        service.respond(traveler.getId(), second, true);
        service.leave(traveler.getId(), second);
        assertRefused(() -> service.invite(company.getId(), "moussa"), HttpStatus.CONFLICT, "company-invitation-cooldown");

        now = now.plus(java.time.Duration.ofDays(8));
        UUID third = invited();
        service.respond(traveler.getId(), third, true);
        service.remove(company.getId(), third);
        assertRefused(() -> service.invite(company.getId(), "moussa"), HttpStatus.CONFLICT, "company-invitation-cooldown");

        now = now.plus(java.time.Duration.ofDays(7)).plusSeconds(1);
        assertThat(service.invite(company.getId(), "moussa").status()).isEqualTo("INVITED");
    }

    @Test
    void more_than_50_pending_invitations_is_422() {
        for (int i = 0; i < 50; i++) {
            store.add(new CompanyMemberEntity(company.getId(), UUID.randomUUID(), OffsetDateTime.now(clock)));
        }
        assertRefused(() -> service.invite(company.getId(), "moussa"),
                HttpStatus.UNPROCESSABLE_ENTITY, "company-invitation-limit");
    }

    @Test
    void invitation_response_hides_first_name_until_accepted() {
        traveler.setFirstName("Moussa");
        var invitation = service.invite(company.getId(), "moussa");
        assertThat(invitation.firstName()).isNull();
        assertThat(service.listForCompany(company.getId()).get(0).firstName()).isNull();

        service.respond(traveler.getId(), invitation.id(), true);
        assertThat(service.listForCompany(company.getId()).get(0).firstName()).isEqualTo("Moussa");
    }

    @Test
    void blocked_pair_cannot_accept_and_is_filtered_from_both_lists_in_both_directions() {
        UUID link = invited();
        // Le voyageur a bloqué la société.
        when(blocks.isHidden(traveler.getId(), company.getId())).thenReturn(true);
        assertRefused(() -> service.respond(traveler.getId(), link, true), HttpStatus.NOT_FOUND, "company-member-not-found");
        assertThat(service.invitationsFor(traveler.getId())).isEmpty();
        assertThat(service.listForCompany(company.getId())).isEmpty();

        // La société a bloqué le voyageur.
        Mockito.reset(blocks);
        when(blocks.isHidden(company.getId(), traveler.getId())).thenReturn(true);
        assertRefused(() -> service.respond(traveler.getId(), link, true), HttpStatus.NOT_FOUND, "company-member-not-found");
        assertThat(service.invitationsFor(traveler.getId())).isEmpty();
        assertThat(service.listForCompany(company.getId())).isEmpty();

        Mockito.reset(blocks);
        assertThat(service.invitationsFor(traveler.getId())).hasSize(1);
    }
}

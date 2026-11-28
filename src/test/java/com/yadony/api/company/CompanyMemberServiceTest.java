package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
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
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
    private final CompanyPolicy policy = new CompanyPolicy(users);
    private final NotificationDispatcher notifications = mock(NotificationDispatcher.class);
    private final AuditService audit = mock(AuditService.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-28T10:00:00Z"), ZoneOffset.UTC);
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
        service = new CompanyMemberService(repository, users, policy, notifications, audit, events, clock);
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
}

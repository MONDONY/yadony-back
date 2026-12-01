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

import java.math.BigDecimal;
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
import static org.mockito.Mockito.never;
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
    private final StoreService stores = mock(StoreService.class);
    private final StoreRepository storeRepository = mock(StoreRepository.class);
    private final List<StoreEntity> allStores = new ArrayList<>();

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
        when(repository.existsByCompanyIdAndMemberIdAndRoleAndStatusIn(any(), any(), any(), any())).thenAnswer(inv -> {
            Collection<CompanyMemberStatus> statuses = inv.getArgument(3);
            return store.stream().anyMatch(e -> e.getCompanyId().equals(inv.getArgument(0))
                    && e.getMemberId().equals(inv.getArgument(1)) && e.getRole() == inv.getArgument(2)
                    && statuses.contains(e.getStatus()));
        });
        when(repository.existsByCompanyIdAndMemberIdAndRoleAndStatus(any(), any(), any(), any())).thenAnswer(inv ->
                store.stream().anyMatch(e -> e.getCompanyId().equals(inv.getArgument(0))
                        && e.getMemberId().equals(inv.getArgument(1)) && e.getRole() == inv.getArgument(2)
                        && e.getStatus() == inv.getArgument(3)));
        Messages fr = new Messages(MessageSourceFactory.create(), AppLanguage.FR);
        when(notifications.messagesFor(any())).thenReturn(fr);
        when(limiter.tryAcquire(any())).thenReturn(true);
        when(repository.countByCompanyIdAndStatus(any(), any())).thenAnswer(inv ->
                store.stream().filter(e -> e.getCompanyId().equals(inv.getArgument(0))
                        && e.getStatus() == inv.getArgument(1)).count());
        when(repository.findFirstByCompanyIdAndMemberIdAndRoleAndStatusInOrderByRespondedAtDesc(any(), any(), any(),
                any())).thenAnswer(inv -> store.stream().filter(e -> e.getCompanyId().equals(inv.getArgument(0))
                        && e.getMemberId().equals(inv.getArgument(1)) && e.getRole() == inv.getArgument(2)
                        && ((Collection<CompanyMemberStatus>) inv.getArgument(3)).contains(e.getStatus()))
                        .max(java.util.Comparator.comparing(CompanyMemberEntity::getRespondedAt)));
        when(repository.findByCompanyIdAndStatusInOrderByInvitedAtDesc(any(), any())).thenAnswer(inv ->
                store.stream().filter(e -> e.getCompanyId().equals(inv.getArgument(0))
                        && ((Collection<CompanyMemberStatus>) inv.getArgument(1)).contains(e.getStatus())).toList());
        when(repository.findByMemberIdAndStatusOrderByInvitedAtDesc(any(), any())).thenAnswer(inv ->
                store.stream().filter(e -> e.getMemberId().equals(inv.getArgument(0))
                        && e.getStatus() == inv.getArgument(1)).toList());
        when(repository.saveAndFlush(any())).thenAnswer(inv -> repository.save(inv.getArgument(0)));
        when(repository.findByMemberIdAndRoleAndStatus(any(), any(), any())).thenAnswer(inv ->
                store.stream().filter(e -> e.getMemberId().equals(inv.getArgument(0))
                        && e.getRole() == inv.getArgument(1) && e.getStatus() == inv.getArgument(2)).toList());
        when(repository.findByStoreIdAndRoleAndStatusIn(any(), any(), any())).thenAnswer(inv ->
                store.stream().filter(e -> inv.getArgument(0).equals(e.getStoreId())
                        && e.getRole() == inv.getArgument(1)
                        && ((Collection<CompanyMemberStatus>) inv.getArgument(2)).contains(e.getStatus())).toList());
        when(stores.findActiveOwned(any(), any())).thenAnswer(inv -> allStores.stream()
                .filter(st -> st.getCompanyId().equals(inv.getArgument(0)) && st.getId().equals(inv.getArgument(1))
                        && st.getStatus() == StoreStatus.ACTIVE)
                .findFirst().orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND,
                        "store-not-found", "problem.store-not-found")));
        when(storeRepository.findAllById(any())).thenAnswer(inv -> {
            java.util.Set<UUID> ids = new java.util.HashSet<>();
            ((Iterable<UUID>) inv.getArgument(0)).forEach(ids::add);
            return allStores.stream().filter(st -> ids.contains(st.getId())).toList();
        });
        when(storeRepository.findById(any())).thenAnswer(inv ->
                allStores.stream().filter(st -> st.getId().equals(inv.getArgument(0))).findFirst());
        service = new CompanyMemberService(repository, users, policy,
                new UsernameLookupService(users, blocks, limiter), notifications, audit, events, clock,
                CompanyProperties.defaults(true, true), blocks, stores, storeRepository);
    }

    private UUID invited() {
        return service.invite(company.getId(), "moussa", null, null).id();
    }

    private void assertRefused(Runnable call, HttpStatus status, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
    }

    @Test
    void invite_by_username_creates_invited_link_and_notifies_member() {
        var response = service.invite(company.getId(), "Moussa", null, null);

        assertThat(response.status()).isEqualTo("INVITED");
        assertThat(response.username()).isEqualTo("moussa");
        verify(notifications).notifyUser(eq(traveler.getId()), any(), any(), anyMap());
        verify(audit).log(eq("COMPANY_MEMBER"), any(), eq("COMPANY_MEMBER_INVITED"), eq(company.getId()), anyMap());
    }

    @Test
    void invite_self_is_rejected_422() {
        assertRefused(() -> service.invite(company.getId(), "acme", null, null),
                HttpStatus.UNPROCESSABLE_ENTITY, "company-member-self");
    }

    @Test
    void invite_by_non_company_is_403() {
        assertRefused(() -> service.invite(traveler.getId(), "acme", null, null), HttpStatus.FORBIDDEN, "company-required");
    }

    @Test
    void invite_unknown_username_is_404_generic() {
        assertRefused(() -> service.invite(company.getId(), "personne", null, null), HttpStatus.NOT_FOUND, "user-not-found");
    }

    @Test
    void invite_twice_is_409_company_member_exists() {
        invited();
        assertRefused(() -> service.invite(company.getId(), "moussa", null, null), HttpStatus.CONFLICT, "company-member-exists");
    }

    @Test
    void invite_after_refusal_creates_new_invitation() {
        UUID first = invited();
        service.respond(traveler.getId(), first, false);
        now = now.plus(java.time.Duration.ofDays(8));

        UUID second = service.invite(company.getId(), "moussa", null, null).id();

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
        UUID second = service.invite(other.getId(), "moussa", null, null).id();
        service.respond(traveler.getId(), first, true);
        service.respond(traveler.getId(), second, true);

        assertThat(service.isAcceptedMember(company.getId(), traveler.getId())).isTrue();
        assertThat(service.isAcceptedMember(other.getId(), traveler.getId())).isTrue();
    }

    @Test
    void invite_over_hourly_quota_is_429() {
        when(limiter.tryAcquire(company.getId())).thenReturn(false);
        assertRefused(() -> service.invite(company.getId(), "moussa", null, null),
                HttpStatus.TOO_MANY_REQUESTS, "recipient-lookup-quota");
    }

    @Test
    void invite_blocked_user_is_same_404_as_unknown_in_both_directions() {
        when(blocks.isHidden(company.getId(), traveler.getId())).thenReturn(true);
        assertRefused(() -> service.invite(company.getId(), "moussa", null, null), HttpStatus.NOT_FOUND, "user-not-found");
        // Blocage symétrique : le contrat BlockVisibility masque dans les deux sens, ici l'appel est fait
        // avec la société comme observateur, comme pour toute recherche par identifiant.
        verify(blocks).isHidden(company.getId(), traveler.getId());
    }

    @Test
    void invite_malformed_username_is_404_without_db_lookup() {
        assertRefused(() -> service.invite(company.getId(), "a b!", null, null), HttpStatus.NOT_FOUND, "user-not-found");
        Mockito.verify(users, Mockito.never()).findByUsernameIgnoreCase(any());
    }

    @Test
    void concurrent_invite_unique_violation_is_409_not_500() {
        Mockito.doThrow(new DataIntegrityViolationException("uq_company_members_live"))
                .when(repository).saveAndFlush(any());
        assertRefused(() -> service.invite(company.getId(), "moussa", null, null), HttpStatus.CONFLICT, "company-member-exists");
    }

    @Test
    void reinvite_during_cooldown_is_409_after_refusal_departure_and_removal() {
        UUID refused = invited();
        service.respond(traveler.getId(), refused, false);
        assertRefused(() -> service.invite(company.getId(), "moussa", null, null), HttpStatus.CONFLICT, "company-invitation-cooldown");

        now = now.plus(java.time.Duration.ofDays(8));
        UUID second = invited();
        service.respond(traveler.getId(), second, true);
        service.leave(traveler.getId(), second);
        assertRefused(() -> service.invite(company.getId(), "moussa", null, null), HttpStatus.CONFLICT, "company-invitation-cooldown");

        now = now.plus(java.time.Duration.ofDays(8));
        UUID third = invited();
        service.respond(traveler.getId(), third, true);
        service.remove(company.getId(), third);
        assertRefused(() -> service.invite(company.getId(), "moussa", null, null), HttpStatus.CONFLICT, "company-invitation-cooldown");

        now = now.plus(java.time.Duration.ofDays(7)).plusSeconds(1);
        assertThat(service.invite(company.getId(), "moussa", null, null).status()).isEqualTo("INVITED");
    }

    @Test
    void more_than_50_pending_invitations_is_422() {
        for (int i = 0; i < 50; i++) {
            store.add(new CompanyMemberEntity(company.getId(), UUID.randomUUID(), OffsetDateTime.now(clock)));
        }
        assertRefused(() -> service.invite(company.getId(), "moussa", null, null),
                HttpStatus.UNPROCESSABLE_ENTITY, "company-invitation-limit");
    }

    @Test
    void invitation_response_hides_first_name_until_accepted() {
        traveler.setFirstName("Moussa");
        var invitation = service.invite(company.getId(), "moussa", null, null);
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

    // ---------- Rôle et magasin ----------

    private StoreEntity storeOf(UserEntity owner, String name) {
        StoreEntity st = new StoreEntity(owner.getId(), name, "12 rue Marcadet", "Paris", "FR",
                new BigDecimal("48.891200"), new BigDecimal("2.345600"), null, "Europe/Paris", "{}");
        ReflectionTestUtils.setField(st, "id", UUID.randomUUID());
        allStores.add(st);
        return st;
    }

    private CompanyMemberEntity inviteStorekeeper(StoreEntity st) {
        UUID id = service.invite(company.getId(), "moussa", CompanyMemberRole.STOREKEEPER, st.getId()).id();
        return store.stream().filter(e -> e.getId().equals(id)).findFirst().orElseThrow();
    }

    private CompanyMemberEntity pendingLink() {
        CompanyMemberEntity link = new CompanyMemberEntity(company.getId(), traveler.getId(),
                OffsetDateTime.now(clock), CompanyMemberRole.TRAVELER, null);
        link.moveTo(CompanyMemberStatus.PENDING_CONFIRMATION, OffsetDateTime.now(clock));
        ReflectionTestUtils.setField(link, "id", UUID.randomUUID());
        store.add(link);
        return link;
    }

    @Test
    void invite_storekeeper_requires_store_422() {
        assertRefused(() -> service.invite(company.getId(), "moussa", CompanyMemberRole.STOREKEEPER, null),
                HttpStatus.UNPROCESSABLE_ENTITY, "store-required-for-storekeeper");
        assertThat(store).isEmpty();
    }

    @Test
    void invite_traveler_with_store_is_422() {
        StoreEntity st = storeOf(company, "Paris 18e");
        assertRefused(() -> service.invite(company.getId(), "moussa", CompanyMemberRole.TRAVELER, st.getId()),
                HttpStatus.UNPROCESSABLE_ENTITY, "store-not-allowed-for-traveler");
        // Le rôle absent vaut voyageur : même refus.
        assertRefused(() -> service.invite(company.getId(), "moussa", null, st.getId()),
                HttpStatus.UNPROCESSABLE_ENTITY, "store-not-allowed-for-traveler");
        assertThat(store).isEmpty();
    }

    @Test
    void invite_storekeeper_of_other_company_store_is_404() {
        UserEntity other = user("globex", true);
        StoreEntity foreign = storeOf(other, "Chez Globex");
        assertRefused(() -> service.invite(company.getId(), "moussa", CompanyMemberRole.STOREKEEPER, foreign.getId()),
                HttpStatus.NOT_FOUND, "store-not-found");
        assertRefused(() -> service.invite(company.getId(), "moussa", CompanyMemberRole.STOREKEEPER, UUID.randomUUID()),
                HttpStatus.NOT_FOUND, "store-not-found");
        assertThat(store).isEmpty();
    }

    @Test
    void invite_storekeeper_creates_link_with_role_store_audit_and_store_named_notification() {
        StoreEntity st = storeOf(company, "Paris 18e");

        var response = service.invite(company.getId(), "moussa", CompanyMemberRole.STOREKEEPER, st.getId());

        assertThat(response.role()).isEqualTo("STOREKEEPER");
        assertThat(response.storeId()).isEqualTo(st.getId());
        assertThat(response.storeName()).isEqualTo("Paris 18e");
        assertThat(response.status()).isEqualTo("INVITED");
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notifications).notifyUser(eq(traveler.getId()), any(), body.capture(), anyMap());
        assertThat(body.getValue()).contains("Paris 18e").contains("magasinier");
        ArgumentCaptor<java.util.Map<String, Object>> payload = ArgumentCaptor.forClass(java.util.Map.class);
        verify(audit).log(eq("COMPANY_MEMBER"), any(), eq("COMPANY_MEMBER_INVITED"), eq(company.getId()),
                payload.capture());
        assertThat(payload.getValue()).containsEntry("role", "STOREKEEPER").containsEntry("storeId",
                st.getId().toString());
    }

    @Test
    void same_person_can_be_traveler_and_storekeeper() {
        StoreEntity st = storeOf(company, "Paris 18e");
        UUID travelerLink = invited();
        CompanyMemberEntity keeperLink = inviteStorekeeper(st);
        service.respond(traveler.getId(), travelerLink, true);
        service.respond(traveler.getId(), keeperLink.getId(), true);

        assertThat(store).hasSize(2);
        assertThat(service.isAcceptedMember(company.getId(), traveler.getId())).isTrue();
        assertThat(service.isAcceptedMember(company.getId(), traveler.getId(), CompanyMemberRole.STOREKEEPER)).isTrue();
        assertThat(service.listForCompany(company.getId())).extracting(r -> r.role())
                .containsExactlyInAnyOrder("TRAVELER", "STOREKEEPER");
    }

    @Test
    void same_person_same_role_twice_is_409() {
        StoreEntity st = storeOf(company, "Paris 18e");
        StoreEntity other = storeOf(company, "Paris 11e");
        inviteStorekeeper(st);
        assertRefused(() -> service.invite(company.getId(), "moussa", CompanyMemberRole.STOREKEEPER, other.getId()),
                HttpStatus.CONFLICT, "company-member-exists");
        invited();
        assertRefused(() -> service.invite(company.getId(), "moussa", CompanyMemberRole.TRAVELER, null),
                HttpStatus.CONFLICT, "company-member-exists");
    }

    @Test
    void a_refusal_as_traveler_does_not_start_a_cooldown_for_the_storekeeper_role() {
        StoreEntity st = storeOf(company, "Paris 18e");
        service.respond(traveler.getId(), invited(), false);
        assertRefused(() -> service.invite(company.getId(), "moussa", null, null), HttpStatus.CONFLICT,
                "company-invitation-cooldown");

        assertThat(service.invite(company.getId(), "moussa", CompanyMemberRole.STOREKEEPER, st.getId()).status())
                .isEqualTo("INVITED");
    }

    @Test
    void change_store_audited_and_other_company_404() {
        StoreEntity first = storeOf(company, "Paris 18e");
        StoreEntity second = storeOf(company, "Paris 11e");
        StoreEntity foreign = storeOf(user("globex", true), "Chez Globex");
        CompanyMemberEntity link = inviteStorekeeper(first);

        var response = service.changeStore(company.getId(), link.getId(), second.getId());

        assertThat(link.getStoreId()).isEqualTo(second.getId());
        assertThat(response.storeId()).isEqualTo(second.getId());
        assertThat(response.storeName()).isEqualTo("Paris 11e");
        ArgumentCaptor<java.util.Map<String, Object>> payload = ArgumentCaptor.forClass(java.util.Map.class);
        verify(audit).log(eq("COMPANY_MEMBER"), eq(link.getId()), eq("COMPANY_MEMBER_STORE_CHANGED"),
                eq(company.getId()), payload.capture());
        assertThat(payload.getValue()).containsEntry("fromStoreId", first.getId().toString())
                .containsEntry("toStoreId", second.getId().toString());

        // Magasin d'une autre société, ou inconnu : 404 store-not-found, le lien ne bouge pas.
        assertRefused(() -> service.changeStore(company.getId(), link.getId(), foreign.getId()),
                HttpStatus.NOT_FOUND, "store-not-found");
        assertThat(link.getStoreId()).isEqualTo(second.getId());
        // Lien d'une autre société : 404 company-member-not-found.
        UserEntity other = user("globex2", true);
        assertRefused(() -> service.changeStore(other.getId(), link.getId(), second.getId()),
                HttpStatus.NOT_FOUND, "company-member-not-found");
    }

    @Test
    void change_store_to_the_same_store_writes_no_audit() {
        StoreEntity st = storeOf(company, "Paris 18e");
        CompanyMemberEntity link = inviteStorekeeper(st);

        service.changeStore(company.getId(), link.getId(), st.getId());

        verify(audit, Mockito.never()).log(any(), any(), eq("COMPANY_MEMBER_STORE_CHANGED"), any(), anyMap());
    }

    @Test
    void change_store_of_a_traveler_link_or_without_store_is_422_and_of_an_ended_link_404() {
        StoreEntity st = storeOf(company, "Paris 18e");
        UUID travelerLink = invited();
        assertRefused(() -> service.changeStore(company.getId(), travelerLink, st.getId()),
                HttpStatus.UNPROCESSABLE_ENTITY, "store-not-allowed-for-traveler");

        CompanyMemberEntity keeper = inviteStorekeeper(st);
        assertRefused(() -> service.changeStore(company.getId(), keeper.getId(), null),
                HttpStatus.UNPROCESSABLE_ENTITY, "store-required-for-storekeeper");

        service.remove(company.getId(), keeper.getId());
        assertRefused(() -> service.changeStore(company.getId(), keeper.getId(), st.getId()),
                HttpStatus.NOT_FOUND, "company-member-not-found");
    }

    @Test
    void confirm_moves_pending_to_accepted_and_notifies_member() {
        CompanyMemberEntity link = pendingLink();

        service.confirm(company.getId(), link.getId());

        assertThat(link.getStatus()).isEqualTo(CompanyMemberStatus.ACCEPTED);
        assertThat(link.getRespondedAt()).isNotNull();
        verify(notifications).notifyUser(eq(traveler.getId()), any(), any(), anyMap());
        verify(audit).log(eq("COMPANY_MEMBER"), eq(link.getId()), eq("COMPANY_MEMBER_CONFIRMED"),
                eq(company.getId()), anyMap());
        assertThat(service.isAcceptedMember(company.getId(), traveler.getId())).isTrue();
    }

    @Test
    void reject_moves_pending_to_refused() {
        CompanyMemberEntity link = pendingLink();

        service.reject(company.getId(), link.getId());

        assertThat(link.getStatus()).isEqualTo(CompanyMemberStatus.REFUSED);
        verify(audit).log(eq("COMPANY_MEMBER"), eq(link.getId()), eq("COMPANY_MEMBER_REJECTED"),
                eq(company.getId()), anyMap());
        verify(notifications).notifyUser(eq(traveler.getId()), any(), any(), anyMap());
        assertThat(service.isAcceptedMember(company.getId(), traveler.getId())).isFalse();
    }

    @Test
    void confirm_storekeeper_link_on_archived_store_is_409_and_link_stays_pending() {
        // Revue finale, point 7 : un lien de magasinier accepté par lien d'invitation pendant l'archivage du magasin.
        StoreEntity st = storeOf(company, "Paris 18e");
        CompanyMemberEntity link = new CompanyMemberEntity(company.getId(), traveler.getId(),
                OffsetDateTime.now(clock), CompanyMemberRole.STOREKEEPER, st.getId());
        link.moveTo(CompanyMemberStatus.PENDING_CONFIRMATION, OffsetDateTime.now(clock));
        ReflectionTestUtils.setField(link, "id", UUID.randomUUID());
        store.add(link);
        ReflectionTestUtils.setField(st, "status", StoreStatus.ARCHIVED);

        assertRefused(() -> service.confirm(company.getId(), link.getId()), HttpStatus.CONFLICT, "store-not-active");
        // Le lien reste en attente : la société peut changer son magasin puis confirmer, ou le refuser.
        assertThat(link.getStatus()).isEqualTo(CompanyMemberStatus.PENDING_CONFIRMATION);
        verify(audit, never()).log(any(), eq(link.getId()), eq("COMPANY_MEMBER_CONFIRMED"), any(), anyMap());
        service.reject(company.getId(), link.getId());
        assertThat(link.getStatus()).isEqualTo(CompanyMemberStatus.REFUSED);
    }

    @Test
    void confirm_storekeeper_link_on_active_store_is_accepted() {
        StoreEntity st = storeOf(company, "Paris 18e");
        CompanyMemberEntity link = new CompanyMemberEntity(company.getId(), traveler.getId(),
                OffsetDateTime.now(clock), CompanyMemberRole.STOREKEEPER, st.getId());
        link.moveTo(CompanyMemberStatus.PENDING_CONFIRMATION, OffsetDateTime.now(clock));
        ReflectionTestUtils.setField(link, "id", UUID.randomUUID());
        store.add(link);

        service.confirm(company.getId(), link.getId());

        assertThat(link.getStatus()).isEqualTo(CompanyMemberStatus.ACCEPTED);
    }

    @Test
    void confirm_non_pending_is_409() {
        UUID invited = invited();
        assertRefused(() -> service.confirm(company.getId(), invited), HttpStatus.CONFLICT, "company-member-state");
        assertRefused(() -> service.reject(company.getId(), invited), HttpStatus.CONFLICT, "company-member-state");
        service.respond(traveler.getId(), invited, true);
        assertRefused(() -> service.confirm(company.getId(), invited), HttpStatus.CONFLICT, "company-member-state");
    }

    @Test
    void confirm_of_other_company_link_or_blocked_pair_is_404() {
        CompanyMemberEntity link = pendingLink();
        UserEntity other = user("globex", true);
        assertRefused(() -> service.confirm(other.getId(), link.getId()), HttpStatus.NOT_FOUND,
                "company-member-not-found");
        assertRefused(() -> service.reject(other.getId(), link.getId()), HttpStatus.NOT_FOUND,
                "company-member-not-found");

        when(blocks.isHidden(traveler.getId(), company.getId())).thenReturn(true);
        assertRefused(() -> service.confirm(company.getId(), link.getId()), HttpStatus.NOT_FOUND,
                "company-member-not-found");
        assertThat(link.getStatus()).isEqualTo(CompanyMemberStatus.PENDING_CONFIRMATION);
    }

    @Test
    void pending_link_gives_no_right_and_company_can_remove_it() {
        CompanyMemberEntity link = pendingLink();
        assertThat(service.isAcceptedMember(company.getId(), traveler.getId())).isFalse();
        assertThat(service.listForCompany(company.getId())).extracting(r -> r.status())
                .containsExactly("PENDING_CONFIRMATION");

        service.remove(company.getId(), link.getId());

        assertThat(link.getStatus()).isEqualTo(CompanyMemberStatus.REMOVED);
    }

    @Test
    void store_archived_removes_its_storekeepers_only() {
        UserEntity other = user("awa", false);
        when(users.findById(other.getId())).thenReturn(Optional.of(other));
        when(users.findByUsernameIgnoreCase("awa")).thenReturn(Optional.of(other));
        StoreEntity archived = storeOf(company, "Paris 18e");
        StoreEntity kept = storeOf(company, "Paris 11e");
        CompanyMemberEntity inArchived = inviteStorekeeper(archived);
        service.respond(traveler.getId(), inArchived.getId(), true);
        UUID otherLink = service.invite(company.getId(), "awa", CompanyMemberRole.STOREKEEPER, kept.getId()).id();
        UUID travelerLink = service.invite(company.getId(), "awa", null, null).id();
        service.respond(other.getId(), otherLink, true);
        service.respond(other.getId(), travelerLink, true);
        Mockito.clearInvocations(events, notifications, audit);

        service.removeStorekeepersOfArchivedStore(company.getId(), archived.getId());

        assertThat(inArchived.getStatus()).isEqualTo(CompanyMemberStatus.REMOVED);
        assertThat(store).filteredOn(e -> e.getMemberId().equals(other.getId()))
                .extracting(CompanyMemberEntity::getStatus).containsOnly(CompanyMemberStatus.ACCEPTED);
        verify(audit).log(eq("COMPANY_MEMBER"), eq(inArchived.getId()), eq("COMPANY_MEMBER_REMOVED"),
                eq(company.getId()), anyMap());
        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notifications).notifyUser(eq(traveler.getId()), title.capture(), body.capture(), anyMap());
        // Le texte nomme le magasin et le rôle perdu, sans dire qu'on quitte la société (il reste voyageur ici).
        assertThat(title.getValue()).isEqualTo("Magasin archivé");
        assertThat(body.getValue()).contains("Paris 18e").contains("magasinier").doesNotContain("Acme");
        // Pas d'événement « membre retiré » : il détache les porteurs, et un magasinier n'en est pas un.
        Mockito.verifyNoInteractions(events);
        assertThat(service.isAcceptedMember(company.getId(), traveler.getId(), CompanyMemberRole.STOREKEEPER)).isFalse();
    }

    @Test
    void store_archived_also_removes_invited_and_pending_storekeepers() {
        StoreEntity st = storeOf(company, "Paris 18e");
        CompanyMemberEntity invited = inviteStorekeeper(st);
        CompanyMemberEntity pending = new CompanyMemberEntity(company.getId(), UUID.randomUUID(),
                OffsetDateTime.now(clock), CompanyMemberRole.STOREKEEPER, st.getId());
        pending.moveTo(CompanyMemberStatus.PENDING_CONFIRMATION, OffsetDateTime.now(clock));
        ReflectionTestUtils.setField(pending, "id", UUID.randomUUID());
        store.add(pending);
        Mockito.clearInvocations(notifications);

        service.removeStorekeepersOfArchivedStore(company.getId(), st.getId());

        assertThat(invited.getStatus()).isEqualTo(CompanyMemberStatus.REMOVED);
        assertThat(pending.getStatus()).isEqualTo(CompanyMemberStatus.REMOVED);
        // Ils n'avaient encore aucun rôle : pas de « vous n'êtes plus magasinier ».
        Mockito.verify(notifications, Mockito.never()).notifyUser(any(), any(), any(), anyMap());
    }

    @Test
    void store_archived_leaves_a_link_of_another_company_alone() {
        StoreEntity st = storeOf(company, "Paris 18e");
        CompanyMemberEntity link = inviteStorekeeper(st);

        service.removeStorekeepersOfArchivedStore(UUID.randomUUID(), st.getId());

        assertThat(link.getStatus()).isEqualTo(CompanyMemberStatus.INVITED);
    }

    @Test
    void removing_or_leaving_a_storekeeper_does_not_detach_carriers() {
        StoreEntity st = storeOf(company, "Paris 18e");
        CompanyMemberEntity first = inviteStorekeeper(st);
        service.respond(traveler.getId(), first.getId(), true);
        service.remove(company.getId(), first.getId());
        now = now.plus(java.time.Duration.ofDays(8));
        CompanyMemberEntity second = inviteStorekeeper(st);
        service.respond(traveler.getId(), second.getId(), true);
        service.leave(traveler.getId(), second.getId());

        assertThat(first.getStatus()).isEqualTo(CompanyMemberStatus.REMOVED);
        assertThat(second.getStatus()).isEqualTo(CompanyMemberStatus.LEFT);
        Mockito.verifyNoInteractions(events);
    }

    @Test
    void carrier_must_be_traveler_link_storekeeper_alone_is_not_an_accepted_member() {
        StoreEntity st = storeOf(company, "Paris 18e");
        CompanyMemberEntity keeper = inviteStorekeeper(st);
        service.respond(traveler.getId(), keeper.getId(), true);

        assertThat(service.isAcceptedMember(company.getId(), traveler.getId())).isFalse();
        assertThat(service.isAcceptedMember(company.getId(), traveler.getId(), CompanyMemberRole.TRAVELER)).isFalse();
        assertThat(service.isAcceptedMember(company.getId(), traveler.getId(), CompanyMemberRole.STOREKEEPER)).isTrue();
    }

    @Test
    void memberships_of_lists_role_and_store() {
        StoreEntity st = storeOf(company, "Paris 18e");
        UUID travelerLink = invited();
        CompanyMemberEntity keeper = inviteStorekeeper(st);
        service.respond(traveler.getId(), travelerLink, true);
        service.respond(traveler.getId(), keeper.getId(), true);

        var memberships = service.membershipsOf(traveler.getId());

        assertThat(memberships).hasSize(2);
        var asKeeper = memberships.stream().filter(m -> m.role().equals("STOREKEEPER")).findFirst().orElseThrow();
        assertThat(asKeeper.companyId()).isEqualTo(company.getId());
        assertThat(asKeeper.companyName()).isEqualTo("Acme");
        assertThat(asKeeper.storeId()).isEqualTo(st.getId());
        assertThat(asKeeper.storeName()).isEqualTo("Paris 18e");
        var asTraveler = memberships.stream().filter(m -> m.role().equals("TRAVELER")).findFirst().orElseThrow();
        assertThat(asTraveler.storeId()).isNull();
        assertThat(asTraveler.storeName()).isNull();
    }

    @Test
    void memberships_of_ignores_invited_pending_archived_store_and_blocked_company() {
        StoreEntity st = storeOf(company, "Paris 18e");
        pendingLink();
        CompanyMemberEntity keeper = inviteStorekeeper(st);
        assertThat(service.membershipsOf(traveler.getId())).isEmpty();

        service.respond(traveler.getId(), keeper.getId(), true);
        assertThat(service.membershipsOf(traveler.getId())).hasSize(1);

        ReflectionTestUtils.setField(st, "status", StoreStatus.ARCHIVED);
        assertThat(service.membershipsOf(traveler.getId())).isEmpty();

        ReflectionTestUtils.setField(st, "status", StoreStatus.ACTIVE);
        when(blocks.isHidden(company.getId(), traveler.getId())).thenReturn(true);
        assertThat(service.membershipsOf(traveler.getId())).isEmpty();
    }

    @Test
    void invitations_for_shows_role_and_store_name() {
        StoreEntity st = storeOf(company, "Paris 18e");
        inviteStorekeeper(st);

        var invitations = service.invitationsFor(traveler.getId());

        assertThat(invitations).hasSize(1);
        assertThat(invitations.get(0).role()).isEqualTo("STOREKEEPER");
        assertThat(invitations.get(0).storeName()).isEqualTo("Paris 18e");
    }

    @Test
    void a_sender_only_member_accepts_a_storekeeper_invitation_without_kyc() {
        // Spec §2 : accepter par identifiant n'exige pas le KYC (il est vérifié à chaque geste du magasinier).
        StoreEntity st = storeOf(company, "Paris 18e");
        CompanyMemberEntity keeper = inviteStorekeeper(st);

        service.respond(traveler.getId(), keeper.getId(), true);

        assertThat(keeper.getStatus()).isEqualTo(CompanyMemberStatus.ACCEPTED);
        verify(notifications).notifyUser(eq(company.getId()), any(), any(), anyMap());
    }

    @Test
    void new_notification_texts_fit_the_caps_with_the_longest_variables_in_both_languages() {
        String twenty = "x".repeat(20);
        for (AppLanguage lang : AppLanguage.values()) {
            Messages m = new Messages(MessageSourceFactory.create(), lang);
            for (String key : List.of("notification.company-invitation-accepted-storekeeper",
                    "notification.company-invitation-refused-storekeeper", "notification.company-member-confirmed",
                    "notification.company-member-rejected", "notification.store-archived")) {
                assertThat(m.get(key + ".title").length()).as(lang + " " + key + ".title")
                        .isLessThanOrEqualTo(com.yadony.api.notifications.NotificationCaps.TITLE_MAX);
                assertThat(m.get(key + ".body", twenty).length()).as(lang + " " + key + ".body")
                        .isLessThanOrEqualTo(com.yadony.api.notifications.NotificationCaps.BODY_MAX);
            }
            assertThat(m.get("notification.company-invitation-storekeeper.body", twenty, twenty).length())
                    .as(lang + " invitation storekeeper body")
                    .isLessThanOrEqualTo(com.yadony.api.notifications.NotificationCaps.BODY_MAX);
        }
    }

    @Test
    void stores_flag_off_reads_exclude_storekeeper_links_and_carry_no_store_field() {
        StoreEntity st = storeOf(company, "Paris 18e");
        UUID travelerLink = invited();
        CompanyMemberEntity keeper = inviteStorekeeper(st);
        service.respond(traveler.getId(), travelerLink, true);
        service.respond(traveler.getId(), keeper.getId(), true);
        CompanyMemberEntity invitedKeeper = new CompanyMemberEntity(company.getId(), UUID.randomUUID(),
                OffsetDateTime.now(clock), CompanyMemberRole.STOREKEEPER, st.getId());
        ReflectionTestUtils.setField(invitedKeeper, "id", UUID.randomUUID());
        store.add(invitedKeeper);
        CompanyMemberService off = new CompanyMemberService(repository, users, policy,
                new UsernameLookupService(users, blocks, limiter), notifications, audit, events, clock,
                CompanyProperties.defaults(true, false), blocks, stores, storeRepository);

        assertThat(off.listForCompany(company.getId())).extracting(r -> r.role()).containsExactly("TRAVELER");
        assertThat(off.listForCompany(company.getId())).allSatisfy(r -> {
            assertThat(r.storeId()).isNull();
            assertThat(r.storeName()).isNull();
        });
        assertThat(off.membershipsOf(traveler.getId())).extracting(m -> m.role()).containsExactly("TRAVELER");
        assertThat(off.membershipsOf(traveler.getId())).allSatisfy(m -> {
            assertThat(m.storeId()).isNull();
            assertThat(m.storeName()).isNull();
        });
        UUID invitedMember = invitedKeeper.getMemberId();
        assertThat(off.invitationsFor(invitedMember)).isEmpty();
        // Allumé, les mêmes lectures montrent le magasinier.
        assertThat(service.listForCompany(company.getId())).hasSize(3);
    }

    // ── Lien d'invitation accepté (tâche 8) ────────────────────────────────────

    @Test
    void pending_from_invite_link_creates_pending_link_and_notifies_company() {
        traveler.setFirstName("Awa");
        traveler.setLastName("Sow");
        StoreEntity st = storeOf(company, "Paris 18e");
        UUID inviteLinkId = UUID.randomUUID();

        CompanyMemberEntity link = service.createPendingFromInviteLink(company.getId(), traveler.getId(),
                CompanyMemberRole.STOREKEEPER, st.getId(), inviteLinkId);

        assertThat(link.getStatus()).isEqualTo(CompanyMemberStatus.PENDING_CONFIRMATION);
        assertThat(link.getRole()).isEqualTo(CompanyMemberRole.STOREKEEPER);
        assertThat(link.getStoreId()).isEqualTo(st.getId());
        assertThat(service.isAcceptedMember(company.getId(), traveler.getId(), CompanyMemberRole.STOREKEEPER))
                .isFalse();
        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Map<String, String>> data = ArgumentCaptor.forClass(java.util.Map.class);
        verify(notifications).notifyUser(eq(company.getId()), title.capture(), body.capture(), data.capture());
        assertThat(title.getValue()).isEqualTo("Demande à confirmer");
        // Prénom et initiale (écran 4 : « Awa S. — A accepté votre lien »), jamais le nom complet.
        assertThat(body.getValue()).contains("Awa S.").doesNotContain("Sow");
        assertThat(data.getValue()).containsEntry("type", "COMPANY_INVITE_LINK_ACCEPTED")
                .containsEntry("linkId", link.getId().toString());
        verify(audit).log(eq("COMPANY_MEMBER"), eq(link.getId()), eq("COMPANY_MEMBER_JOIN_REQUESTED"),
                eq(traveler.getId()), anyMap());
    }

    @Test
    void pending_from_invite_link_with_a_live_link_of_same_role_is_409() {
        UUID invitedLink = invited();
        assertRefused(() -> service.createPendingFromInviteLink(company.getId(), traveler.getId(),
                CompanyMemberRole.TRAVELER, null, UUID.randomUUID()), HttpStatus.CONFLICT, "company-member-exists");
        // Une course perdue contre l'index unique donne la même réponse.
        service.remove(company.getId(), invitedLink);
        Mockito.doThrow(new DataIntegrityViolationException("uq_company_members_live")).when(repository)
                .saveAndFlush(any());
        assertRefused(() -> service.createPendingFromInviteLink(company.getId(), traveler.getId(),
                CompanyMemberRole.TRAVELER, null, UUID.randomUUID()), HttpStatus.CONFLICT, "company-member-exists");
    }

    @Test
    void pending_confirmation_shows_first_name_to_company() {
        // Gap de la tâche 2 : la société doit voir qui a accepté son lien pour confirmer ou refuser.
        traveler.setFirstName("Awa");
        pendingLink();
        assertThat(service.listForCompany(company.getId()).get(0).firstName()).isEqualTo("Awa");
    }

    @Test
    void invite_link_accepted_notification_fits_the_caps_in_both_languages() {
        String twenty = "x".repeat(20);
        for (AppLanguage lang : AppLanguage.values()) {
            Messages m = new Messages(MessageSourceFactory.create(), lang);
            assertThat(m.get("notification.company-invite-link-accepted.title").length()).as(lang + " title")
                    .isLessThanOrEqualTo(com.yadony.api.notifications.NotificationCaps.TITLE_MAX);
            assertThat(m.get("notification.company-invite-link-accepted.body", twenty).length()).as(lang + " body")
                    .isLessThanOrEqualTo(com.yadony.api.notifications.NotificationCaps.BODY_MAX);
            assertThat(m.get("notification.company-invite-link-accepted.body", twenty)).doesNotContain("—");
        }
    }
}

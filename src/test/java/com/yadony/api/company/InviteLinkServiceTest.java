package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.dto.ActiveInviteLinkResponse;
import com.yadony.api.company.dto.InviteLinkPreview;
import com.yadony.api.company.dto.InviteLinkResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Liens d'invitation : jeton jamais stocké ni journalisé, limite, validité, acceptation (spec §3, règle 11). */
class InviteLinkServiceTest {

    private static final String BASE = "https://yadony.test/api/v1";

    private final InviteLinkRepository repository = mock(InviteLinkRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CompanyPolicy policy = new CompanyPolicy(users, mock(com.yadony.api.gppro.CompanyProofRepository.class));
    private final CompanyMemberService members = mock(CompanyMemberService.class);
    private final StoreService stores = mock(StoreService.class);
    private final StoreRepository storeRepository = mock(StoreRepository.class);
    private final AuditService audit = mock(AuditService.class);
    private final BlockVisibility blocks = mock(BlockVisibility.class);
    private final List<InviteLinkEntity> saved = new ArrayList<>();
    private Instant now = Instant.parse("2026-11-30T10:00:00Z");
    private final Clock clock = new Clock() {
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };

    private InviteLinkService service;
    private UserEntity company;
    private UserEntity awa;
    private StoreEntity paris;

    private static UserEntity user(String username, boolean isCompany, KycStatus kyc) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
        u.setUsername(username);
        u.setFirstName("Awa");
        u.setLastName("Sow");
        u.setKycStatus(kyc);
        if (isCompany) {
            u.setGpPro(true);
            u.setBusinessName("ETS KONE");
            u.setBusinessCountry("FR");
        }
        return u;
    }

    @BeforeEach
    void setUp() {
        company = user("etskone", true, KycStatus.VERIFIED);
        awa = user("awa", false, KycStatus.VERIFIED);
        for (UserEntity u : List.of(company, awa)) {
            when(users.findById(u.getId())).thenReturn(Optional.of(u));
        }
        paris = new StoreEntity(company.getId(), "Paris 18e", "12 rue Marcadet", "Paris", "FR",
                new BigDecimal("48.891200"), new BigDecimal("2.345600"), null, "Europe/Paris", "{}");
        ReflectionTestUtils.setField(paris, "id", UUID.randomUUID());
        when(stores.findActiveOwned(company.getId(), paris.getId())).thenReturn(paris);
        when(storeRepository.findById(paris.getId())).thenReturn(Optional.of(paris));
        when(storeRepository.findAllById(any())).thenReturn(List.of(paris));

        when(repository.save(any())).thenAnswer(inv -> {
            InviteLinkEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                ReflectionTestUtils.setField(e, "id", UUID.randomUUID());
                saved.add(e);
            }
            return e;
        });
        when(repository.findByTokenHash(anyString())).thenAnswer(inv ->
                saved.stream().filter(e -> e.getTokenHash().equals(inv.getArgument(0))).findFirst());
        when(repository.findByTokenHashForUpdate(anyString())).thenAnswer(inv ->
                saved.stream().filter(e -> e.getTokenHash().equals(inv.getArgument(0))).findFirst());
        when(repository.findByIdAndCompanyId(any(), any())).thenAnswer(inv -> saved.stream()
                .filter(e -> e.getId().equals(inv.getArgument(0)) && e.getCompanyId().equals(inv.getArgument(1)))
                .findFirst());
        when(repository.countByCompanyIdAndUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfter(any(), any()))
                .thenAnswer(inv -> (long) active(inv.getArgument(0), inv.getArgument(1)).size());
        when(repository.findByCompanyIdAndUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(any(),
                any())).thenAnswer(inv -> active(inv.getArgument(0), inv.getArgument(1)));
        when(repository.findByStoreIdAndUsedAtIsNullAndRevokedAtIsNull(any())).thenAnswer(inv -> saved.stream()
                .filter(e -> inv.getArgument(0).equals(e.getStoreId()) && e.getUsedAt() == null
                        && e.getRevokedAt() == null).toList());

        when(repository.revokeIfOpen(any(), any(), any(), any())).thenAnswer(inv -> {
            Optional<InviteLinkEntity> open = saved.stream().filter(e -> e.getId().equals(inv.getArgument(0))
                    && e.getCompanyId().equals(inv.getArgument(1)) && e.getUsedAt() == null
                    && e.getRevokedAt() == null).findFirst();
            open.ifPresent(e -> e.revoke(inv.getArgument(2)));
            return open.isPresent() ? 1 : 0;
        });

        service = new InviteLinkService(repository, users, policy, members, stores, storeRepository, audit,
                CompanyProperties.defaults(true, true), blocks, clock, BASE, "");
    }

    private List<InviteLinkEntity> active(UUID companyId, OffsetDateTime at) {
        return saved.stream().filter(e -> e.getCompanyId().equals(companyId) && e.getUsedAt() == null
                && e.getRevokedAt() == null && e.getExpiresAt().isAfter(at)).toList();
    }

    private static String tokenOf(InviteLinkResponse r) {
        return r.url().substring(r.url().lastIndexOf('/') + 1);
    }

    private static String sha256(String token) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8)));
    }

    private static YadonyBusinessException refused(Runnable call, HttpStatus status, String code) {
        Throwable t = catchThrowable(call::run);
        assertThat(t).isInstanceOf(YadonyBusinessException.class);
        YadonyBusinessException e = (YadonyBusinessException) t;
        assertThat(e.getStatus()).isEqualTo(status);
        assertThat(e.getErrorCode()).isEqualTo(code);
        return e;
    }

    private InviteLinkEntity entityOf(InviteLinkResponse r) {
        return saved.stream().filter(e -> e.getId().equals(r.linkId())).findFirst().orElseThrow();
    }

    // ── Création ───────────────────────────────────────────────────────────────

    @Test
    void create_returns_url_and_stores_only_hash() throws Exception {
        InviteLinkResponse r = service.create(company.getId(), CompanyMemberRole.STOREKEEPER, paris.getId());

        assertThat(r.url()).startsWith(BASE + "/i/");
        String token = tokenOf(r);
        // 32 octets en base64url sans remplissage : 43 caractères.
        assertThat(token).matches("[A-Za-z0-9_-]{43}");
        assertThat(r.expiresAt()).isEqualTo(OffsetDateTime.ofInstant(now, ZoneOffset.UTC).plusDays(7));
        InviteLinkEntity e = entityOf(r);
        assertThat(e.getTokenHash()).isEqualTo(sha256(token)).hasSize(64);
        assertThat(e.getRole()).isEqualTo(CompanyMemberRole.STOREKEEPER);
        assertThat(e.getStoreId()).isEqualTo(paris.getId());
        // Aucun champ de l'entité ne porte le jeton en clair.
        for (Field f : InviteLinkEntity.class.getDeclaredFields()) {
            f.setAccessible(true);
            Object v = f.get(e);
            assertThat(String.valueOf(v)).as(f.getName()).doesNotContain(token);
        }
        // Deux liens, deux jetons.
        assertThat(tokenOf(service.create(company.getId(), null, null))).isNotEqualTo(token);
    }

    @Test
    void create_by_non_company_is_403_and_store_rules_follow_the_role() {
        refused(() -> service.create(awa.getId(), CompanyMemberRole.TRAVELER, null), HttpStatus.FORBIDDEN,
                "company-required");
        refused(() -> service.create(company.getId(), CompanyMemberRole.STOREKEEPER, null),
                HttpStatus.UNPROCESSABLE_ENTITY, "store-required-for-storekeeper");
        refused(() -> service.create(company.getId(), CompanyMemberRole.TRAVELER, paris.getId()),
                HttpStatus.UNPROCESSABLE_ENTITY, "store-not-allowed-for-traveler");
        assertThat(saved).isEmpty();
    }

    @Test
    void token_never_in_audit_payload() throws Exception {
        InviteLinkResponse r = service.create(company.getId(), CompanyMemberRole.STOREKEEPER, paris.getId());
        String token = tokenOf(r);
        service.accept(awa.getId(), token);
        InviteLinkResponse other = service.create(company.getId(), null, null);
        service.revoke(company.getId(), other.linkId());

        ArgumentCaptor<UUID> entityId = ArgumentCaptor.forClass(UUID.class);
        ArgumentCaptor<String> action = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(audit, Mockito.atLeast(3)).log(eq("COMPANY_INVITE_LINK"), entityId.capture(), action.capture(),
                any(), payload.capture());
        assertThat(action.getAllValues()).contains("INVITE_LINK_CREATED", "INVITE_LINK_ACCEPTED",
                "INVITE_LINK_REVOKED");
        assertThat(entityId.getAllValues()).contains(r.linkId(), other.linkId());
        for (Map<String, Object> p : payload.getAllValues()) {
            assertThat(p.toString()).doesNotContain(token).doesNotContain(sha256(token))
                    .doesNotContain(tokenOf(other)).doesNotContain(sha256(tokenOf(other)));
        }
    }

    @Test
    void twenty_first_active_link_is_409() {
        List<InviteLinkResponse> made = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            made.add(service.create(company.getId(), null, null));
        }
        refused(() -> service.create(company.getId(), null, null), HttpStatus.CONFLICT, "invite-link-limit-reached");

        // Un lien révoqué ou expiré ne compte plus.
        service.revoke(company.getId(), made.get(0).linkId());
        service.create(company.getId(), null, null);
        refused(() -> service.create(company.getId(), null, null), HttpStatus.CONFLICT, "invite-link-limit-reached");
        now = now.plus(Duration.ofDays(7)).plusSeconds(1);
        assertThat(service.listActive(company.getId())).isEmpty();
        service.create(company.getId(), null, null);
    }

    // ── Aperçu ─────────────────────────────────────────────────────────────────

    @Test
    void preview_unknown_expired_used_revoked_all_same_410() {
        InviteLinkResponse ok = service.create(company.getId(), CompanyMemberRole.STOREKEEPER, paris.getId());
        InviteLinkPreview preview = service.preview(tokenOf(ok));
        assertThat(preview).isEqualTo(new InviteLinkPreview("ETS KONE", CompanyMemberRole.STOREKEEPER, "Paris 18e"));

        InviteLinkResponse expired = service.create(company.getId(), null, null);
        ReflectionTestUtils.setField(entityOf(expired), "expiresAt",
                OffsetDateTime.ofInstant(now, ZoneOffset.UTC).minusSeconds(1));
        InviteLinkResponse used = service.create(company.getId(), null, null);
        service.accept(awa.getId(), tokenOf(used));
        InviteLinkResponse revoked = service.create(company.getId(), null, null);
        service.revoke(company.getId(), revoked.linkId());

        List<String> tokens = List.of("A".repeat(43), "pas-un-jeton", "", tokenOf(expired), tokenOf(used),
                tokenOf(revoked));
        List<String> messages = new ArrayList<>();
        for (String token : tokens) {
            YadonyBusinessException e = refused(() -> service.preview(token), HttpStatus.GONE, "invite-link-invalid");
            assertThat(e.getProperties()).isEmpty();
            messages.add(e.getMessage());
            assertThat(e.getMessage()).doesNotContain(token.isEmpty() ? "§" : token);
            assertThat(service.findPreview(token)).isEmpty();
        }
        assertThat(messages).containsOnly(messages.get(0));
        assertThat(service.findPreview(null)).isEmpty();
    }

    @Test
    void link_of_archived_store_or_former_company_is_invalid() {
        InviteLinkResponse r = service.create(company.getId(), CompanyMemberRole.STOREKEEPER, paris.getId());
        ReflectionTestUtils.setField(paris, "status", StoreStatus.ARCHIVED);
        refused(() -> service.preview(tokenOf(r)), HttpStatus.GONE, "invite-link-invalid");
        refused(() -> service.accept(awa.getId(), tokenOf(r)), HttpStatus.GONE, "invite-link-invalid");
        ReflectionTestUtils.setField(paris, "status", StoreStatus.ACTIVE);

        company.setGpPro(false);
        refused(() -> service.preview(tokenOf(r)), HttpStatus.GONE, "invite-link-invalid");
        refused(() -> service.accept(awa.getId(), tokenOf(r)), HttpStatus.GONE, "invite-link-invalid");
        verify(members, never()).createPendingFromInviteLink(any(), any(), any(), any(), any());
    }

    // ── Acceptation ────────────────────────────────────────────────────────────

    @Test
    void accept_without_kyc_is_422_and_link_still_usable() {
        InviteLinkResponse r = service.create(company.getId(), CompanyMemberRole.STOREKEEPER, paris.getId());
        for (KycStatus kyc : new KycStatus[]{KycStatus.NOT_STARTED, KycStatus.PENDING, KycStatus.REJECTED, null}) {
            awa.setKycStatus(kyc);
            refused(() -> service.accept(awa.getId(), tokenOf(r)), HttpStatus.UNPROCESSABLE_ENTITY, "kyc-required");
            assertThat(entityOf(r).getUsedAt()).isNull();
        }
        verify(members, never()).createPendingFromInviteLink(any(), any(), any(), any(), any());

        awa.setKycStatus(KycStatus.VERIFIED);
        service.accept(awa.getId(), tokenOf(r));
        assertThat(entityOf(r).getUsedAt()).isNotNull();
    }

    @Test
    void accept_creates_pending_confirmation_and_notifies_company() {
        InviteLinkResponse r = service.create(company.getId(), CompanyMemberRole.STOREKEEPER, paris.getId());

        service.accept(awa.getId(), tokenOf(r));

        // La création du lien PENDING_CONFIRMATION et la notification de la société sont dans CompanyMemberService
        // (testées par CompanyMemberServiceTest et InviteLinkControllerIntegrationTest).
        verify(members).createPendingFromInviteLink(company.getId(), awa.getId(), CompanyMemberRole.STOREKEEPER,
                paris.getId(), r.linkId());
        InviteLinkEntity e = entityOf(r);
        assertThat(e.getUsedAt()).isEqualTo(OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        assertThat(e.getUsedBy()).isEqualTo(awa.getId());
        verify(audit).log(eq("COMPANY_INVITE_LINK"), eq(r.linkId()), eq("INVITE_LINK_ACCEPTED"), eq(awa.getId()),
                anyMap());
    }

    @Test
    void accept_own_link_is_422() {
        InviteLinkResponse r = service.create(company.getId(), null, null);
        refused(() -> service.accept(company.getId(), tokenOf(r)), HttpStatus.UNPROCESSABLE_ENTITY, "invite-self");
        assertThat(entityOf(r).getUsedAt()).isNull();
    }

    @Test
    void accept_twice_second_is_410() {
        UserEntity moussa = user("moussa", false, KycStatus.VERIFIED);
        when(users.findById(moussa.getId())).thenReturn(Optional.of(moussa));
        InviteLinkResponse r = service.create(company.getId(), null, null);
        service.accept(awa.getId(), tokenOf(r));

        refused(() -> service.accept(moussa.getId(), tokenOf(r)), HttpStatus.GONE, "invite-link-invalid");
        refused(() -> service.accept(awa.getId(), tokenOf(r)), HttpStatus.GONE, "invite-link-invalid");
        assertThat(entityOf(r).getUsedBy()).isEqualTo(awa.getId());
        verify(members, Mockito.times(1)).createPendingFromInviteLink(any(), any(), any(), any(), any());
    }

    @Test
    void revoked_link_cannot_be_accepted() {
        InviteLinkResponse r = service.create(company.getId(), null, null);
        service.revoke(company.getId(), r.linkId());
        refused(() -> service.accept(awa.getId(), tokenOf(r)), HttpStatus.GONE, "invite-link-invalid");
        verify(members, never()).createPendingFromInviteLink(any(), any(), any(), any(), any());
    }

    @Test
    void accept_when_already_in_team_is_409_and_link_still_usable() {
        InviteLinkResponse r = service.create(company.getId(), null, null);
        when(members.createPendingFromInviteLink(any(), any(), any(), any(), any())).thenThrow(
                YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-member-exists",
                        "problem.company-member-exists"));
        refused(() -> service.accept(awa.getId(), tokenOf(r)), HttpStatus.CONFLICT, "company-member-exists");
        assertThat(entityOf(r).getUsedAt()).isNull();
    }

    @Test
    void blocked_pair_sees_an_invalid_link() {
        InviteLinkResponse r = service.create(company.getId(), null, null);
        when(blocks.isHidden(company.getId(), awa.getId())).thenReturn(true);
        refused(() -> service.accept(awa.getId(), tokenOf(r)), HttpStatus.GONE, "invite-link-invalid");
        assertThat(entityOf(r).getUsedAt()).isNull();
    }

    // ── Révocation, liste ──────────────────────────────────────────────────────

    @Test
    void revoke_link_of_another_company_is_404_and_twice_is_harmless() {
        InviteLinkResponse r = service.create(company.getId(), null, null);
        refused(() -> service.revoke(awa.getId(), r.linkId()), HttpStatus.NOT_FOUND, "invite-link-not-found");
        refused(() -> service.revoke(company.getId(), UUID.randomUUID()), HttpStatus.NOT_FOUND,
                "invite-link-not-found");
        service.revoke(company.getId(), r.linkId());
        OffsetDateTime first = entityOf(r).getRevokedAt();
        now = now.plusSeconds(60);
        service.revoke(company.getId(), r.linkId());
        assertThat(entityOf(r).getRevokedAt()).isEqualTo(first);
        verify(audit, Mockito.times(1)).log(eq("COMPANY_INVITE_LINK"), eq(r.linkId()), eq("INVITE_LINK_REVOKED"),
                any(), anyMap());
    }

    @Test
    void revoke_used_link_is_harmless_and_keeps_the_acceptance() {
        InviteLinkResponse r = service.create(company.getId(), null, null);
        service.accept(awa.getId(), tokenOf(r));
        OffsetDateTime usedAt = entityOf(r).getUsedAt();

        service.revoke(company.getId(), r.linkId());

        assertThat(entityOf(r).getRevokedAt()).isNull();
        assertThat(entityOf(r).getUsedAt()).isEqualTo(usedAt);
        assertThat(entityOf(r).getUsedBy()).isEqualTo(awa.getId());
        verify(audit, never()).log(eq("COMPANY_INVITE_LINK"), eq(r.linkId()), eq("INVITE_LINK_REVOKED"), any(),
                anyMap());
    }

    @Test
    void list_active_shows_role_store_and_dates_never_the_token() {
        InviteLinkResponse keeper = service.create(company.getId(), CompanyMemberRole.STOREKEEPER, paris.getId());
        InviteLinkResponse used = service.create(company.getId(), null, null);
        service.accept(awa.getId(), tokenOf(used));

        List<ActiveInviteLinkResponse> list = service.listActive(company.getId());

        assertThat(list).hasSize(1);
        ActiveInviteLinkResponse one = list.get(0);
        assertThat(one.id()).isEqualTo(keeper.linkId());
        assertThat(one.role()).isEqualTo("STOREKEEPER");
        assertThat(one.storeId()).isEqualTo(paris.getId());
        assertThat(one.storeName()).isEqualTo("Paris 18e");
        assertThat(one.expiresAt()).isEqualTo(keeper.expiresAt());
        assertThat(one.toString()).doesNotContain(tokenOf(keeper));
        refused(() -> service.listActive(awa.getId()), HttpStatus.FORBIDDEN, "company-required");
    }

    @Test
    void archived_store_revokes_its_open_links() {
        InviteLinkResponse keeper = service.create(company.getId(), CompanyMemberRole.STOREKEEPER, paris.getId());
        InviteLinkResponse traveler = service.create(company.getId(), null, null);

        service.revokeLinksOfArchivedStore(company.getId(), paris.getId());

        assertThat(entityOf(keeper).getRevokedAt()).isNotNull();
        assertThat(entityOf(traveler).getRevokedAt()).isNull();
        verify(audit).log(eq("COMPANY_INVITE_LINK"), eq(keeper.linkId()), eq("INVITE_LINK_REVOKED"),
                eq(company.getId()), anyMap());
    }
}

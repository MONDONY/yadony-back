package com.yadony.api.gppro;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.CompanyPolicy;
import com.yadony.api.company.CompanyProperties;
import com.yadony.api.gppro.dto.CompanyProofRequest;
import com.yadony.api.gppro.dto.GpProStatusResponse;
import com.yadony.api.gppro.events.CompanyProofAcceptedEvent;
import com.yadony.api.gppro.events.CompanyProofRefusedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
@MockitoSettings(strictness = Strictness.LENIENT)
class CompanyProofServiceTest {

    private static final String UID = "uid-company";
    private static final String NUMBER = "RCCM CI-ABJ-2024-B-12345";
    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");

    @Mock CompanyProofRepository proofs;
    @Mock CompanyProofReminderRepository reminders;
    @Mock GpProDocumentRepository documents;
    @Mock UserRepository users;
    @Mock StorageService storage;
    @Mock AuditService audit;
    @Mock ApplicationEventPublisher events;
    @Mock CompanyProofNotifications notifications;

    CompanyProofService service;
    UserEntity company;
    final UUID userId = UUID.randomUUID();
    final UUID adminId = UUID.randomUUID();
    final UUID proofId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        CompanyPolicy policy = new CompanyPolicy(users, proofs);
        GpProDocumentService documentService = new GpProDocumentService(documents, users, storage);
        service = new CompanyProofService(proofs, reminders, documents, documentService, users, policy, audit,
                events, notifications, storage, new CompanyProperties(48, 7, 7, 50),
                Clock.fixed(NOW, ZoneOffset.UTC));
        company = new UserEntity();
        ReflectionTestUtils.setField(company, "id", userId);
        company.setFirebaseUid(UID);
        company.setStatus(UserStatus.ACTIVE);
        company.setKycStatus(KycStatus.VERIFIED);
        company.setGpPro(true);
        company.becomeProfessional("Acme Transit", null, "CI", "2026-11-10");
        when(users.findByFirebaseUid(UID)).thenReturn(Optional.of(company));
        when(users.findById(userId)).thenReturn(Optional.of(company));
        when(proofs.saveAndFlush(any(CompanyProofEntity.class))).thenAnswer(inv -> {
            CompanyProofEntity p = inv.getArgument(0);
            ReflectionTestUtils.setField(p, "id", proofId);
            return p;
        });
        when(proofs.decide(eq(proofId), any(), any(), any(), any())).thenReturn(1);
    }

    private GpProDocumentEntity uploaded(UUID id) {
        GpProDocumentEntity d = new GpProDocumentEntity();
        ReflectionTestUtils.setField(d, "id", id);
        d.setOwnerId(userId);
        d.setDocType(GpProDocumentType.COMPANY_PROOF);
        d.setStorageKey("gp_pro/" + userId + "/" + id + ".jpg");
        return d;
    }

    @SuppressWarnings("unchecked")
    private void documentsFound(List<GpProDocumentEntity> docs) {
        when(documents.findByIdInAndOwnerIdAndApplicationIdIsNullAndCompanyProofIdIsNullAndPurgedAtIsNull(
                any(Collection.class), eq(userId))).thenReturn(docs);
    }

    private CompanyProofEntity storedProof(String number) {
        CompanyProofEntity p = new CompanyProofEntity(userId, number);
        ReflectionTestUtils.setField(p, "id", proofId);
        when(proofs.findById(proofId)).thenReturn(Optional.of(p));
        return p;
    }

    private static void assertProblem(Runnable call, HttpStatus status, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
    }

    // ── Dépôt ──

    @Test
    void submit_with_number_only_creates_pending() {
        GpProStatusResponse r = service.submit(UID, new CompanyProofRequest(" " + NUMBER + " ", null));

        ArgumentCaptor<CompanyProofEntity> saved = ArgumentCaptor.forClass(CompanyProofEntity.class);
        verify(proofs).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo(CompanyProofStatus.PENDING);
        assertThat(saved.getValue().getUserId()).isEqualTo(userId);
        assertThat(saved.getValue().getBusinessRegistrationNumber()).isEqualTo(NUMBER);
        assertThat(r.companyProofState()).isEqualTo(CompanyProofState.PENDING);
        assertThat(r.documentCount()).isZero();
        verify(audit).log(eq(CompanyProofService.ENTITY), eq(proofId), eq("COMPANY_PROOF_SUBMITTED"), eq(userId),
                eq(Map.of("hasNumber", true, "documentCount", 0)));
    }

    @Test
    void submit_with_documents_only_creates_pending() {
        UUID docId = UUID.randomUUID();
        GpProDocumentEntity doc = uploaded(docId);
        documentsFound(List.of(doc));

        GpProStatusResponse r = service.submit(UID, new CompanyProofRequest(null, List.of(docId)));

        ArgumentCaptor<CompanyProofEntity> saved = ArgumentCaptor.forClass(CompanyProofEntity.class);
        verify(proofs).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getBusinessRegistrationNumber()).isNull();
        assertThat(doc.getCompanyProofId()).isEqualTo(proofId);
        assertThat(doc.getApplicationId()).isNull();
        assertThat(r.companyProofState()).isEqualTo(CompanyProofState.PENDING);
        assertThat(r.documents()).extracting(GpProStatusResponse.Document::id).containsExactly(docId);
    }

    @Test
    void submit_with_both_creates_pending() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        documentsFound(List.of(uploaded(a), uploaded(b)));

        GpProStatusResponse r = service.submit(UID, new CompanyProofRequest(NUMBER, List.of(a, b, a)));

        ArgumentCaptor<CompanyProofEntity> saved = ArgumentCaptor.forClass(CompanyProofEntity.class);
        verify(proofs).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getBusinessRegistrationNumber()).isEqualTo(NUMBER);
        assertThat(r.documentCount()).isEqualTo(2);
        verify(audit).log(eq(CompanyProofService.ENTITY), eq(proofId), eq("COMPANY_PROOF_SUBMITTED"), eq(userId),
                eq(Map.of("hasNumber", true, "documentCount", 2)));
    }

    @Test
    @DisplayName("submit_with_neither_is_422_company-proof-empty")
    void submit_with_neither_is_422_company_proof_empty() {
        assertProblem(() -> service.submit(UID, new CompanyProofRequest(null, null)),
                HttpStatus.UNPROCESSABLE_ENTITY, "company-proof-empty");
        assertProblem(() -> service.submit(UID, new CompanyProofRequest("   ", List.of())),
                HttpStatus.UNPROCESSABLE_ENTITY, "company-proof-empty");
        verify(proofs, never()).saveAndFlush(any());
    }

    @Test
    void submit_with_a_document_of_someone_else_is_422() {
        documentsFound(List.of());
        assertProblem(() -> service.submit(UID, new CompanyProofRequest(null, List.of(UUID.randomUUID()))),
                HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-document-invalid");
        verify(proofs, never()).saveAndFlush(any());
    }

    @Test
    void submit_with_a_document_that_is_not_a_company_proof_is_422() {
        GpProDocumentEntity travel = uploaded(UUID.randomUUID());
        travel.setDocType(GpProDocumentType.TRAVEL_PROOF);
        documentsFound(List.of(travel));

        assertProblem(() -> service.submit(UID, new CompanyProofRequest(null, List.of(travel.getId()))),
                HttpStatus.UNPROCESSABLE_ENTITY, "company-proof-document-type");
        verify(proofs, never()).saveAndFlush(any());
        assertThat(travel.getCompanyProofId()).isNull();
    }

    @Test
    void submit_with_invalid_number_is_422_without_citing_it() {
        assertThatThrownBy(() -> service.submit(UID, new CompanyProofRequest("<script>", null)))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("company-proof-number-invalid");
                    assertThat(e.getMessage()).doesNotContain("<script>");
                });
    }

    @Test
    void submit_by_a_non_company_is_409_not_required() {
        UserEntity individual = new UserEntity();
        ReflectionTestUtils.setField(individual, "id", userId);
        individual.setFirebaseUid(UID);
        when(users.findByFirebaseUid(UID)).thenReturn(Optional.of(individual));

        assertProblem(() -> service.submit(UID, new CompanyProofRequest(NUMBER, null)),
                HttpStatus.CONFLICT, "company-proof-not-required");
    }

    @Test
    void submit_when_proof_already_accepted_is_409_not_required() {
        when(proofs.existsByUserIdAndStatus(userId, CompanyProofStatus.ACCEPTED)).thenReturn(true);
        assertProblem(() -> service.submit(UID, new CompanyProofRequest(NUMBER, null)),
                HttpStatus.CONFLICT, "company-proof-not-required");
    }

    @Test
    void submit_while_pending_is_409() {
        when(proofs.existsByUserIdAndStatus(userId, CompanyProofStatus.PENDING)).thenReturn(true);
        assertProblem(() -> service.submit(UID, new CompanyProofRequest(NUMBER, null)),
                HttpStatus.CONFLICT, "company-proof-pending");
    }

    @Test
    void refusal_allows_immediate_new_submission() {
        storedProof(NUMBER);

        service.refuse(proofId, adminId, "  Numéro illisible sur le document  ");

        verify(proofs).decide(eq(proofId), eq(CompanyProofStatus.REFUSED), eq(adminId),
                eq("Numéro illisible sur le document"), any());
        verify(events).publishEvent(new CompanyProofRefusedEvent(userId));
        // Plus rien en attente après le refus : un nouveau dépôt passe tout de suite.
        when(proofs.existsByUserIdAndStatus(userId, CompanyProofStatus.PENDING)).thenReturn(false);
        when(proofs.findFirstByUserIdOrderByCreatedAtDesc(userId)).thenReturn(Optional.of(refused()));
        assertThat(service.stateOf(company)).isEqualTo(CompanyProofState.REFUSED);

        GpProStatusResponse again = service.submit(UID, new CompanyProofRequest(NUMBER, null));

        assertThat(again.companyProofState()).isEqualTo(CompanyProofState.PENDING);
    }

    private CompanyProofEntity refused() {
        CompanyProofEntity p = new CompanyProofEntity(userId, NUMBER);
        ReflectionTestUtils.setField(p, "status", CompanyProofStatus.REFUSED);
        return p;
    }

    @Test
    void refusal_without_reason_is_422() {
        storedProof(NUMBER);
        assertProblem(() -> service.refuse(proofId, adminId, "  "),
                HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-reason-required");
        verify(proofs, never()).decide(any(), any(), any(), any(), any());
    }

    // ── Décision ──

    @Test
    void accept_copies_the_number_purges_documents_and_publishes() {
        storedProof(NUMBER);
        GpProDocumentEntity doc = uploaded(UUID.randomUUID());
        doc.setCompanyProofId(proofId);
        String key = doc.getStorageKey();
        when(documents.findByCompanyProofIdAndPurgedAtIsNull(proofId)).thenReturn(List.of(doc));

        service.accept(proofId, adminId);

        verify(proofs).decide(eq(proofId), eq(CompanyProofStatus.ACCEPTED), eq(adminId), eq(null), any());
        assertThat(company.getBusinessRegistrationNumber()).isEqualTo(NUMBER);
        verify(users).save(company);
        verify(storage).deleteFile(key);
        assertThat(doc.getPurgedAt()).isNotNull();
        verify(events).publishEvent(new CompanyProofAcceptedEvent(userId, adminId));
    }

    @Test
    void accept_documents_only_keeps_the_user_without_number() {
        storedProof(null);

        service.accept(proofId, adminId);

        assertThat(company.getBusinessRegistrationNumber()).isNull();
        verify(users, never()).save(any());
        verify(events).publishEvent(new CompanyProofAcceptedEvent(userId, adminId));
    }

    @Test
    void accept_for_a_user_who_is_no_longer_a_company_is_409_without_copy_nor_event() {
        storedProof(NUMBER);
        company.revertProfessionalToIndividual();
        company.setGpPro(false);

        assertProblem(() -> service.accept(proofId, adminId), HttpStatus.CONFLICT, "company-proof-not-required");

        verify(proofs, never()).decide(any(), any(), any(), any(), any());
        assertThat(company.getBusinessRegistrationNumber()).isNull();
        verify(users, never()).save(any());
        verify(events, never()).publishEvent(any());
    }

    @Test
    void decision_on_a_decided_proof_is_409() {
        storedProof(NUMBER);
        when(proofs.decide(eq(proofId), any(), any(), any(), any())).thenReturn(0);

        assertProblem(() -> service.accept(proofId, adminId), HttpStatus.CONFLICT, "company-proof-not-pending");
        verify(events, never()).publishEvent(any());
    }

    @Test
    void decision_on_an_unknown_proof_is_404() {
        assertProblem(() -> service.accept(UUID.randomUUID(), adminId), HttpStatus.NOT_FOUND,
                "company-proof-not-found");
    }

    @Test
    @SuppressWarnings("unchecked")
    void number_never_appears_in_audit_payload_or_logs(CapturedOutput output) {
        storedProof(NUMBER);
        service.submit(UID, new CompanyProofRequest(NUMBER, null));
        service.accept(proofId, adminId);
        assertThatThrownBy(() -> service.submit(UID, new CompanyProofRequest(NUMBER, null)))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getMessage()).doesNotContain(NUMBER));

        ArgumentCaptor<Map<String, Object>> payloads = ArgumentCaptor.forClass(Map.class);
        verify(audit, atLeastOnce()).log(anyString(), any(), anyString(), any(), payloads.capture());
        assertThat(payloads.getAllValues()).allSatisfy(p -> assertThat(p.toString()).doesNotContain(NUMBER));
        ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
        verify(events, atLeastOnce()).publishEvent(published.capture());
        assertThat(published.getAllValues()).allSatisfy(e -> assertThat(e.toString()).doesNotContain(NUMBER));
        assertThat(output.getAll()).doesNotContain(NUMBER);
    }

    // ── État pour l'app ──

    @Test
    void state_follows_proofs_and_the_legacy_number() {
        assertThat(service.stateOf(company)).isEqualTo(CompanyProofState.NONE);

        when(proofs.existsByUserIdAndStatus(userId, CompanyProofStatus.PENDING)).thenReturn(true);
        assertThat(service.stateOf(company)).isEqualTo(CompanyProofState.PENDING);

        when(proofs.existsByUserIdAndStatus(userId, CompanyProofStatus.ACCEPTED)).thenReturn(true);
        assertThat(service.stateOf(company)).isEqualTo(CompanyProofState.ACCEPTED);

        UserEntity legacy = new UserEntity();
        ReflectionTestUtils.setField(legacy, "id", UUID.randomUUID());
        legacy.setGpPro(true);
        legacy.becomeProfessional("Old Co", "SIREN 552100554", "FR", "2026-11-10");
        assertThat(service.stateOf(legacy)).isEqualTo(CompanyProofState.NOT_REQUIRED);

        assertThat(service.stateOf(new UserEntity())).isEqualTo(CompanyProofState.NOT_REQUIRED);
        assertThat(service.stateOf(null)).isEqualTo(CompanyProofState.NOT_REQUIRED);
    }

    // ── Rappels ──

    @Test
    void admin_remind_now_notifies_user() {
        service.remindNow(userId, adminId);

        verify(notifications).reminder(userId);
        ArgumentCaptor<CompanyProofReminderEntity> marker = ArgumentCaptor.forClass(CompanyProofReminderEntity.class);
        verify(reminders).save(marker.capture());
        assertThat(marker.getValue().getUserId()).isEqualTo(userId);
        assertThat(marker.getValue().getLastReminderAt()).isEqualTo(LocalDateTime.ofInstant(NOW, ZoneOffset.UTC));
        assertThat(marker.getValue().getCashReminderSentAt()).isNull();
        verify(audit).log(eq("USER"), eq(userId), eq("COMPANY_PROOF_REMINDED"), eq(adminId),
                eq(Map.of("source", "ADMIN")));
    }

    @Test
    void admin_remind_now_refuses_a_company_that_needs_nothing_or_is_under_review() {
        when(proofs.existsByUserIdAndStatus(userId, CompanyProofStatus.PENDING)).thenReturn(true);
        assertProblem(() -> service.remindNow(userId, adminId), HttpStatus.CONFLICT, "company-proof-pending");

        when(proofs.existsByUserIdAndStatus(userId, CompanyProofStatus.ACCEPTED)).thenReturn(true);
        assertProblem(() -> service.remindNow(userId, adminId), HttpStatus.CONFLICT, "company-proof-not-required");

        assertProblem(() -> service.remindNow(UUID.randomUUID(), adminId), HttpStatus.NOT_FOUND, "user-not-found");
        verify(notifications, never()).reminder(any());
    }

    @Test
    void weekly_reminder_is_skipped_inside_the_window_and_sent_after_it() {
        CompanyProofReminderEntity marker = new CompanyProofReminderEntity(userId);
        when(reminders.findByUserId(userId)).thenReturn(Optional.of(marker));

        marker.setLastReminderAt(LocalDateTime.of(2026, 11, 22, 23, 59));
        assertThat(service.remindIfDue(userId)).isFalse();

        marker.setLastReminderAt(LocalDateTime.of(2026, 11, 21, 23, 59));
        assertThat(service.remindIfDue(userId)).isTrue();
        verify(notifications).reminder(userId);
    }

    @Test
    void cash_reminder_is_sent_once_and_never_to_a_company_under_review() {
        assertThat(service.remindAfterCashDelivery(userId)).isTrue();
        ArgumentCaptor<CompanyProofReminderEntity> marker = ArgumentCaptor.forClass(CompanyProofReminderEntity.class);
        verify(reminders).save(marker.capture());
        assertThat(marker.getValue().getCashReminderSentAt()).isNotNull();

        when(reminders.findByUserId(userId)).thenReturn(Optional.of(marker.getValue()));
        assertThat(service.remindAfterCashDelivery(userId)).isFalse();

        when(reminders.findByUserId(userId)).thenReturn(Optional.empty());
        when(proofs.existsByUserIdAndStatus(userId, CompanyProofStatus.PENDING)).thenReturn(true);
        assertThat(service.remindAfterCashDelivery(userId)).isFalse();
        verify(notifications).reminder(userId);
    }
}

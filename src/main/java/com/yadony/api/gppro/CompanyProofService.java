package com.yadony.api.gppro;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.CompanyPolicy;
import com.yadony.api.company.CompanyProperties;
import com.yadony.api.gppro.dto.AdminCompanyProofRow;
import com.yadony.api.gppro.dto.AdminGpProApplicationDetail;
import com.yadony.api.gppro.dto.CompanyProofRequest;
import com.yadony.api.gppro.dto.GpProStatusResponse;
import com.yadony.api.gppro.events.CompanyProofAcceptedEvent;
import com.yadony.api.gppro.events.CompanyProofRefusedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Justificatif de société exigé avant le premier versement : dépôt par la société, décision de l'admin, rappels.
 *
 * <p>Au moins un des deux, partout (France comme étranger) : un numéro d'entreprise, un document, ou les deux. Le
 * numéro est chiffré au repos et n'apparaît dans aucun audit, journal, message d'erreur ni notification ; à
 * l'acceptation, il rejoint {@code users.business_registration_number}, la colonne que lit la déclaration DAC7.
 * Après la décision, les fichiers sont purgés ; le numéro chiffré et la décision restent.
 *
 * <p>Le gel des versements ({@code PayoutHoldReason.COMPANY_PROOF_MISSING}) vit dans {@code payments/} : ce service
 * publie seulement {@link CompanyProofAcceptedEvent}.
 */
@Service
public class CompanyProofService {

    static final String ENTITY = "COMPANY_PROOF";
    private static final Duration DOCUMENT_URL_TTL = Duration.ofMinutes(15);
    /** Même règle que {@code GpProApplyRequest#businessRegistrationNumber}, une fois le numéro nettoyé. */
    private static final Pattern REGISTRATION_NUMBER = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9 ./-]{3,39}$");

    private final CompanyProofRepository proofs;
    private final CompanyProofReminderRepository reminders;
    private final GpProDocumentRepository documents;
    private final GpProDocumentService documentService;
    private final UserRepository users;
    private final CompanyPolicy policy;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final CompanyProofNotifications notifications;
    private final StorageService storage;
    private final CompanyProperties properties;
    private final Clock clock;

    CompanyProofService(CompanyProofRepository proofs, CompanyProofReminderRepository reminders,
                        GpProDocumentRepository documents, GpProDocumentService documentService,
                        UserRepository users, CompanyPolicy policy, AuditService audit,
                        ApplicationEventPublisher events, CompanyProofNotifications notifications,
                        StorageService storage, CompanyProperties properties, Clock clock) {
        this.proofs = proofs;
        this.reminders = reminders;
        this.documents = documents;
        this.documentService = documentService;
        this.users = users;
        this.policy = policy;
        this.audit = audit;
        this.events = events;
        this.notifications = notifications;
        this.storage = storage;
        this.properties = properties;
        this.clock = clock;
    }

    // ── Société ──

    /**
     * Dépôt d'un justificatif par la société. Les contrôles de la requête passent avant tout verrou. 422
     * {@code company-proof-empty} sans numéro ni document ; 409 {@code company-proof-not-required} hors société ou
     * justificatif déjà acquis ; 409 {@code company-proof-pending} si un dépôt attend déjà l'admin. Après un refus,
     * un nouveau dépôt passe tout de suite.
     */
    @Transactional
    public GpProStatusResponse submit(String firebaseUid, CompanyProofRequest r) {
        String number = blankToNull(r.businessRegistrationNumber());
        List<UUID> ids = r.documentIds() == null ? List.of() : List.copyOf(new LinkedHashSet<>(r.documentIds()));
        if (number == null && ids.isEmpty()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "company-proof-empty",
                    "problem.company-proof-empty");
        }
        if (number != null && !REGISTRATION_NUMBER.matcher(number).matches()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "company-proof-number-invalid",
                    "problem.company-proof-number-invalid");
        }
        if (ids.size() > GpProDocumentService.MAX_UNATTACHED_DOCUMENTS) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-too-many-documents",
                    "problem.gp-pro-too-many-documents", GpProDocumentService.MAX_UNATTACHED_DOCUMENTS);
        }
        UserEntity found = users.findByFirebaseUid(firebaseUid).orElseThrow(CompanyProofService::userNotFound);
        // Verrou par société : sérialise les dépôts concurrents avec l'index unique des dépôts en attente.
        UserEntity user = users.findByIdForUpdate(found.getId()).orElse(found);
        if (!policy.isCompany(user) || policy.hasProof(user)) {
            throw notRequired();
        }
        if (proofs.existsByUserIdAndStatus(user.getId(), CompanyProofStatus.PENDING)) {
            throw pending();
        }
        List<GpProDocumentEntity> docs = ids.isEmpty() ? List.of()
                : documents.findByIdInAndOwnerIdAndApplicationIdIsNullAndCompanyProofIdIsNullAndPurgedAtIsNull(
                        ids, user.getId());
        if (docs.size() != ids.size()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-document-invalid",
                    "problem.gp-pro-document-invalid");
        }
        // Seul un document téléversé comme justificatif de société compte (pas une preuve de voyage, par exemple).
        if (docs.stream().anyMatch(d -> d.getDocType() != GpProDocumentType.COMPANY_PROOF)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "company-proof-document-type",
                    "problem.company-proof-document-type");
        }
        CompanyProofEntity proof;
        try {
            proof = proofs.saveAndFlush(new CompanyProofEntity(user.getId(), number));
        } catch (DataIntegrityViolationException e) {
            throw pending();
        }
        for (GpProDocumentEntity d : docs) {
            d.setCompanyProofId(proof.getId());
        }
        documents.saveAll(docs);
        // Jamais le numéro dans l'audit (immuable) : seulement s'il y en a un.
        audit.log(ENTITY, proof.getId(), "COMPANY_PROOF_SUBMITTED", user.getId(),
                Map.of("hasNumber", number != null, "documentCount", docs.size()));
        return new GpProStatusResponse("ACTIVE", null, null, docs.size(), null, user.getGpProGrantedAt(),
                docs.stream().map(d -> new GpProStatusResponse.Document(d.getId(), d.getDocType())).toList(),
                CompanyProofState.PENDING);
    }

    /** Complète le statut GP Pro de l'app par l'état du justificatif de société. */
    @Transactional(readOnly = true)
    public GpProStatusResponse withCompanyProofState(String firebaseUid, GpProStatusResponse status) {
        return status.withCompanyProofState(stateOf(users.findByFirebaseUid(firebaseUid).orElse(null)));
    }

    /** État du justificatif de société de {@code user} ({@link CompanyProofState}). */
    @Transactional(readOnly = true)
    public CompanyProofState stateOf(UserEntity user) {
        if (!policy.isCompany(user)) {
            return CompanyProofState.NOT_REQUIRED;
        }
        UUID id = user.getId();
        if (proofs.existsByUserIdAndStatus(id, CompanyProofStatus.ACCEPTED)) {
            return CompanyProofState.ACCEPTED;
        }
        if (proofs.existsByUserIdAndStatus(id, CompanyProofStatus.PENDING)) {
            return CompanyProofState.PENDING;
        }
        if (policy.hasProof(user)) {
            // Ancien GP Pro validé avec un numéro : rien n'est demandé.
            return CompanyProofState.NOT_REQUIRED;
        }
        return proofs.findFirstByUserIdOrderByCreatedAtDesc(id)
                .filter(p -> p.getStatus() == CompanyProofStatus.REFUSED)
                .map(p -> CompanyProofState.REFUSED)
                .orElse(CompanyProofState.NONE);
    }

    // ── Administration ──

    @Transactional(readOnly = true)
    public Page<AdminCompanyProofRow> list(CompanyProofStatus status, int page, int size) {
        Page<CompanyProofEntity> result = proofs.findByStatusOrderByCreatedAtAsc(status,
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100)));
        Map<UUID, UserEntity> byId = users.findAllById(
                        result.stream().map(CompanyProofEntity::getUserId).distinct().toList())
                .stream().collect(Collectors.toMap(UserEntity::getId, Function.identity()));
        return result.map(p -> {
            UserEntity u = byId.get(p.getUserId());
            List<AdminGpProApplicationDetail.Doc> docs = documents.findByCompanyProofIdAndPurgedAtIsNull(p.getId())
                    .stream()
                    .filter(d -> d.getStorageKey() != null)
                    .map(d -> new AdminGpProApplicationDetail.Doc(d.getId(), d.getDocType(),
                            storage.generatePresignedUrl(d.getStorageKey(), DOCUMENT_URL_TTL)))
                    .toList();
            return new AdminCompanyProofRow(p.getId(), p.getUserId(),
                    u == null ? UserEntity.UNKNOWN_DISPLAY_NAME : u.adminDisplayName(),
                    u == null ? null : u.getBusinessName(), u == null ? null : u.getBusinessCountry(),
                    p.getBusinessRegistrationNumber(), p.getStatus(), p.getCreatedAt(), p.getDecidedAt(),
                    p.getDecisionReason(), docs);
        });
    }

    /**
     * Accepte le justificatif : le numéro déposé rejoint le compte, les fichiers sont purgés, le gel est levé
     * ({@link CompanyProofAcceptedEvent}) et la société prévenue après validation. 409
     * {@code company-proof-not-required} si le compte n'est plus une société : rien n'est décidé, copié ni publié.
     */
    @Transactional
    public void accept(UUID proofId, UUID adminId) {
        CompanyProofEntity proof = proofOf(proofId);
        UUID userId = proof.getUserId();
        // Lu avant la décision : l'UPDATE de décision vide le contexte de persistance.
        String number = proof.getBusinessRegistrationNumber();
        users.findByIdForUpdate(userId);
        if (!policy.isCompany(users.findById(userId).orElse(null))) {
            throw notRequired();
        }
        decideOrConflict(proofId, CompanyProofStatus.ACCEPTED, adminId, null);
        boolean numberCopied = false;
        UserEntity user = users.findById(userId).orElse(null);
        // Encore une société sous le verrou : professionnel, le numéro est permis (chk_users_traveler_status_pro_fields).
        if (number != null && user != null) {
            user.setBusinessRegistrationNumber(number);
            users.save(user);
            numberCopied = true;
        }
        int purged = documentService.purgeAllOfCompanyProof(proofId);
        audit.log(ENTITY, proofId, "COMPANY_PROOF_ACCEPTED", adminId, Map.of(
                "userId", userId.toString(), "numberCopied", numberCopied, "purgedDocuments", purged));
        events.publishEvent(new CompanyProofAcceptedEvent(userId, adminId));
    }

    /** Refuse le justificatif avec un motif : les versements restent retenus, un nouveau dépôt est possible tout de suite. */
    @Transactional
    public void refuse(UUID proofId, UUID adminId, String rawReason) {
        String reason = blankToNull(rawReason);
        if (reason == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-reason-required",
                    "problem.gp-pro-reason-required");
        }
        CompanyProofEntity proof = proofOf(proofId);
        UUID userId = proof.getUserId();
        users.findByIdForUpdate(userId);
        decideOrConflict(proofId, CompanyProofStatus.REFUSED, adminId, reason);
        int purged = documentService.purgeAllOfCompanyProof(proofId);
        audit.log(ENTITY, proofId, "COMPANY_PROOF_REFUSED", adminId, Map.of(
                "userId", userId.toString(), "reason", reason, "purgedDocuments", purged));
        events.publishEvent(new CompanyProofRefusedEvent(userId));
    }

    /** Rappel envoyé par l'admin depuis la fiche de la société : tout de suite, et il compte pour la semaine. */
    @Transactional
    public void remindNow(UUID userId, UUID adminId) {
        UserEntity user = users.findById(userId).orElseThrow(CompanyProofService::userNotFound);
        if (!policy.isCompany(user) || policy.hasProof(user)) {
            throw notRequired();
        }
        if (proofs.existsByUserIdAndStatus(userId, CompanyProofStatus.PENDING)) {
            throw pending();
        }
        remind(userId, "ADMIN", adminId, false);
    }

    // ── Rappels automatiques ──

    /**
     * Sociétés à relancer cette semaine : première passe en base, puis la règle exacte (numéro d'entreprise
     * compris, jamais lu en SQL). {@link #remindIfDue} la rejoue au moment d'envoyer.
     */
    @Transactional(readOnly = true)
    public List<UUID> companiesDueForReminder() {
        List<UUID> candidates = reminders.findCompanyIdsDueForReminder(reminderCutoff());
        if (candidates.isEmpty()) {
            return List.of();
        }
        return users.findAllById(candidates).stream()
                .filter(this::needsProof)
                .map(UserEntity::getId)
                .sorted()
                .toList();
    }

    /** Relance hebdomadaire : au plus une par {@code proofReminderDays} jours, tous rappels confondus. */
    @Transactional
    public boolean remindIfDue(UUID userId) {
        if (!needsProof(users.findById(userId).orElse(null))) {
            return false;
        }
        LocalDateTime cutoff = reminderCutoff();
        boolean recent = reminders.findByUserId(userId)
                .map(CompanyProofReminderEntity::getLastReminderAt)
                .filter(at -> !at.isBefore(cutoff))
                .isPresent();
        if (recent) {
            return false;
        }
        remind(userId, "WEEKLY", null, false);
        return true;
    }

    /** Après une livraison payée en espèces : un seul rappel, jamais à une société dont le dépôt est en examen. */
    @Transactional
    public boolean remindAfterCashDelivery(UUID creatorId) {
        if (!needsProof(users.findById(creatorId).orElse(null))) {
            return false;
        }
        boolean alreadySent = reminders.findByUserId(creatorId)
                .map(CompanyProofReminderEntity::getCashReminderSentAt)
                .isPresent();
        if (alreadySent) {
            return false;
        }
        remind(creatorId, "CASH_DELIVERY", null, true);
        return true;
    }

    /** Société active, sans justificatif acquis ni dépôt en attente. */
    private boolean needsProof(UserEntity user) {
        return user != null && user.getStatus() == UserStatus.ACTIVE && user.getDeletionRequestedAt() == null
                && policy.isCompany(user) && !policy.hasProof(user)
                && !proofs.existsByUserIdAndStatus(user.getId(), CompanyProofStatus.PENDING);
    }

    /** Marqueur posé puis notification, dans la même transaction (comme les rappels du porteur). */
    private void remind(UUID userId, String source, UUID actorId, boolean cash) {
        LocalDateTime now = now();
        CompanyProofReminderEntity marker = reminders.findByUserId(userId)
                .orElseGet(() -> new CompanyProofReminderEntity(userId));
        marker.setLastReminderAt(now);
        if (cash) {
            marker.setCashReminderSentAt(now);
        }
        reminders.save(marker);
        audit.log("USER", userId, "COMPANY_PROOF_REMINDED", actorId, Map.of("source", source));
        notifications.reminder(userId);
    }

    /**
     * Début de la fenêtre de relance : minuit (UTC) il y a {@code proofReminderDays - 1} jours. Un rappel de lundi
     * dernier, à n'importe quelle heure, n'empêche donc pas celui de ce lundi : la tâche hebdomadaire ne glisse pas
     * d'une semaine à cause de quelques millisecondes.
     */
    private LocalDateTime reminderCutoff() {
        int days = Math.max(properties.proofReminderDays(), 1);
        return now().toLocalDate().minusDays(days - 1L).atStartOfDay();
    }

    private CompanyProofEntity proofOf(UUID proofId) {
        return proofs.findById(proofId).orElseThrow(() -> YadonyBusinessException.localized(
                HttpStatus.NOT_FOUND, "company-proof-not-found", "problem.company-proof-not-found"));
    }

    private void decideOrConflict(UUID proofId, CompanyProofStatus status, UUID adminId, String reason) {
        if (proofs.decide(proofId, status, adminId, reason, now()) == 0) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-proof-not-pending",
                    "problem.company-proof-not-pending");
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock.withZone(java.time.ZoneOffset.UTC));
    }

    private static YadonyBusinessException notRequired() {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-proof-not-required",
                "problem.company-proof-not-required");
    }

    private static YadonyBusinessException pending() {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-proof-pending",
                "problem.company-proof-pending");
    }

    private static YadonyBusinessException userNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found");
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}

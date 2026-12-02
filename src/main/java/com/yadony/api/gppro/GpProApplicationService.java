package com.yadony.api.gppro;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.events.CompanyStatusLostEvent;
import com.yadony.api.gppro.dto.GpProApplyRequest;
import com.yadony.api.gppro.dto.GpProAttachDocumentsRequest;
import com.yadony.api.gppro.dto.GpProStatusResponse;
import com.yadony.api.gppro.events.GpProStatusChangedEvent;
import com.yadony.api.travelerstatus.TravelerStatus;
import com.yadony.api.travelerstatus.events.TravelerStatusChangedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Demande, statut et annulation du badge GP Pro côté utilisateur. */
@Service
public class GpProApplicationService {

    private static final Set<GpProApplicationStatus> OPEN =
            EnumSet.of(GpProApplicationStatus.AWAITING_KYC, GpProApplicationStatus.PENDING);

    private final GpProApplicationRepository applicationRepository;
    private final GpProDocumentRepository documentRepository;
    private final GpProDocumentService documentService;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final GpProReviewFlagRepository reviewFlags;
    private final ApplicationEventPublisher events;
    private final CompanyProofRepository companyProofs;

    /** Motif enregistré quand le voyageur quitte lui-même le statut GP Pro. */
    public static final String RESIGN_REASON = "SELF";

    private static final Pattern REGISTRATION_NUMBER = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9 ./-]*$");
    private static final Pattern COUNTRY = Pattern.compile("^[A-Z]{2}$");

    public GpProApplicationService(GpProApplicationRepository applicationRepository,
                                   GpProDocumentRepository documentRepository,
                                   GpProDocumentService documentService,
                                   UserRepository userRepository,
                                   AuditService auditService,
                                   GpProReviewFlagRepository reviewFlags,
                                   ApplicationEventPublisher events,
                                   CompanyProofRepository companyProofs) {
        this.applicationRepository = applicationRepository;
        this.documentRepository = documentRepository;
        this.documentService = documentService;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.reviewFlags = reviewFlags;
        this.events = events;
        this.companyProofs = companyProofs;
    }

    @Transactional
    public GpProStatusResponse apply(String firebaseUid, GpProApplyRequest r) {
        if (r.source() != GpProApplicationSource.SIGNUP && r.source() != GpProApplicationSource.PROFILE) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-invalid-source", "problem.gp-pro-invalid-source");
        }
        Business business = validateBusiness(r);
        UserEntity user = findUser(firebaseUid);
        // Verrou par utilisateur : sérialise les demandes concurrentes avec l'index unique des demandes ouvertes.
        userRepository.findByIdForUpdate(user.getId());
        // L'entité chargée avant le verrou peut être périmée : on relit le drapeau en base, une fois le verrou pris.
        if (userRepository.findGpProById(user.getId()).orElse(user.isGpPro())) {
            throw conflict("gp-pro-already-active", "problem.gp-pro-already-active");
        }
        if (applicationRepository.findFirstByUserIdAndStatusIn(user.getId(), OPEN).isPresent()) {
            throw openConflict();
        }
        boolean kycVerified = user.getKycStatus() == KycStatus.VERIFIED;
        if (!kycVerified && r.source() == GpProApplicationSource.PROFILE) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-kyc-required", "problem.gp-pro-kyc-required");
        }
        List<UUID> ids = r.documentIds() == null ? List.of() : List.copyOf(new LinkedHashSet<>(r.documentIds()));
        // Un document déjà rattaché à un justificatif de société ne peut pas servir à une demande.
        List<GpProDocumentEntity> docs = ids.isEmpty() ? List.of()
                : documentRepository.findByIdInAndOwnerIdAndApplicationIdIsNull(ids, user.getId()).stream()
                        .filter(d -> d.getCompanyProofId() == null)
                        .toList();
        if (docs.size() != ids.size()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-document-invalid", "problem.gp-pro-document-invalid");
        }
        GpProApplicationEntity app = new GpProApplicationEntity();
        app.setUserId(user.getId());
        app.setStatus(kycVerified ? GpProApplicationStatus.PENDING : GpProApplicationStatus.AWAITING_KYC);
        app.setSource(r.source());
        app.setTravelFrequency(r.travelFrequency());
        app.setCommercialName(blankToNull(r.commercialName()));
        if (business != null) {
            app.setBusinessRegistrationNumber(business.registrationNumber());
            app.setBusinessCountry(business.country());
        }
        try {
            app = applicationRepository.saveAndFlush(app);
        } catch (DataIntegrityViolationException e) {
            throw openConflict();
        }
        for (GpProDocumentEntity d : docs) {
            d.setApplicationId(app.getId());
        }
        documentRepository.saveAll(docs);
        // Jamais la raison sociale, le numéro d'entreprise ni le pays dans l'audit.
        auditService.log("GP_PRO_APPLICATION", app.getId(), "GP_PRO_APPLIED", user.getId(),
                Map.of("source", r.source().name(), "frequency", r.travelFrequency().name(),
                        "documentCount", docs.size()));
        return new GpProStatusResponse(app.getStatus().name(), app.getTravelFrequency(),
                app.getCommercialName(), docs.size(), null, null, documentsOf(docs));
    }

    /** Ajoute des justificatifs à la demande encore ouverte (4 au plus au total, purgés exclus). */
    @Transactional
    public GpProStatusResponse attachDocuments(String firebaseUid, GpProAttachDocumentsRequest r) {
        UserEntity user = findUser(firebaseUid);
        userRepository.findByIdForUpdate(user.getId());
        GpProApplicationEntity app = applicationRepository.findFirstByUserIdAndStatusIn(user.getId(), OPEN)
                .orElseThrow(GpProApplicationService::applicationNotFound);
        List<UUID> ids = List.copyOf(new LinkedHashSet<>(r.documentIds()));
        List<GpProDocumentEntity> docs = documentRepository
                .findByIdInAndOwnerIdAndApplicationIdIsNull(ids, user.getId()).stream()
                .filter(d -> d.getPurgedAt() == null && d.getCompanyProofId() == null)
                .toList();
        if (docs.size() != ids.size()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-document-invalid", "problem.gp-pro-document-invalid");
        }
        List<GpProDocumentEntity> existingDocs = documentRepository.findByApplicationIdAndPurgedAtIsNull(app.getId());
        int existing = existingDocs.size();
        if (existing + docs.size() > GpProDocumentService.MAX_UNATTACHED_DOCUMENTS) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-too-many-documents", "problem.gp-pro-too-many-documents", GpProDocumentService.MAX_UNATTACHED_DOCUMENTS);
        }
        for (GpProDocumentEntity d : docs) {
            d.setApplicationId(app.getId());
        }
        documentRepository.saveAll(docs);
        for (GpProDocumentEntity d : docs) {
            auditService.log("GP_PRO_APPLICATION", app.getId(), "GP_PRO_DOCUMENT_ADDED", user.getId(),
                    Map.of("docType", d.getDocType().name()));
        }
        List<GpProDocumentEntity> all = new java.util.ArrayList<>(existingDocs);
        all.addAll(docs);
        return new GpProStatusResponse(app.getStatus().name(), app.getTravelFrequency(),
                app.getCommercialName(), all.size(), null, null, documentsOf(all));
    }

    /**
     * Supprime un justificatif non rattaché ou rattaché à la demande encore ouverte. Tout autre cas
     * (inconnu, d'un autre utilisateur, déjà purgé, demande décidée, document d'un justificatif de société)
     * rend le même 404.
     */
    @Transactional
    public void removeDocument(String firebaseUid, UUID documentId) {
        UserEntity user = findUser(firebaseUid);
        userRepository.findByIdForUpdate(user.getId());
        GpProDocumentEntity doc = documentRepository.findById(documentId)
                .filter(d -> user.getId().equals(d.getOwnerId()) && d.getPurgedAt() == null
                        && d.getCompanyProofId() == null)
                .orElseThrow(GpProApplicationService::documentNotFound);
        UUID applicationId = doc.getApplicationId();
        if (applicationId != null) {
            boolean open = applicationRepository.findById(applicationId)
                    .map(a -> OPEN.contains(a.getStatus()))
                    .orElse(false);
            if (!open) {
                throw documentNotFound();
            }
        }
        if (!documentService.purge(doc)) {
            throw YadonyBusinessException.localized(HttpStatus.SERVICE_UNAVAILABLE, "gp-pro-document-storage-unavailable", "problem.gp-pro-document-storage-unavailable");
        }
        boolean attached = applicationId != null;
        auditService.log(attached ? "GP_PRO_APPLICATION" : "GP_PRO_DOCUMENT",
                attached ? applicationId : doc.getId(), "GP_PRO_DOCUMENT_REMOVED", user.getId(),
                Map.of("docType", doc.getDocType().name()));
    }

    private static List<GpProStatusResponse.Document> documentsOf(List<GpProDocumentEntity> docs) {
        return docs.stream()
                .filter(d -> d.getPurgedAt() == null)
                .map(d -> new GpProStatusResponse.Document(d.getId(), d.getDocType()))
                .toList();
    }

    @Transactional(readOnly = true)
    public GpProStatusResponse status(String firebaseUid) {
        UserEntity user = findUser(firebaseUid);
        if (user.isGpPro()) {
            return new GpProStatusResponse("ACTIVE", null, null, 0, null, user.getGpProGrantedAt());
        }
        Optional<GpProApplicationEntity> open = applicationRepository.findFirstByUserIdAndStatusIn(user.getId(), OPEN);
        if (open.isPresent()) {
            GpProApplicationEntity a = open.get();
            List<GpProDocumentEntity> docs = documentRepository.findByApplicationIdAndPurgedAtIsNull(a.getId());
            return new GpProStatusResponse(a.getStatus().name(), a.getTravelFrequency(),
                    a.getCommercialName(), docs.size(), null, null, documentsOf(docs));
        }
        Optional<GpProApplicationEntity> rejected = applicationRepository
                .findFirstByUserIdAndStatusOrderByDecidedAtDesc(user.getId(), GpProApplicationStatus.REJECTED);
        boolean hasRejection = rejected.isPresent() && rejected.get().getDecidedAt() != null;
        boolean hasRevocation = user.getGpProRevokedAt() != null;
        if (hasRevocation && (!hasRejection || !rejected.get().getDecidedAt().isAfter(user.getGpProRevokedAt()))) {
            return new GpProStatusResponse("REVOKED", null, null, 0,
                    user.getGpProRevokedReason(), user.getGpProRevokedAt());
        }
        if (hasRejection) {
            GpProApplicationEntity a = rejected.get();
            return new GpProStatusResponse("REJECTED", a.getTravelFrequency(), a.getCommercialName(), 0,
                    a.getDecisionReason(), a.getDecidedAt());
        }
        return new GpProStatusResponse("NONE", null, null, 0, null, null);
    }

    @Transactional
    public void cancel(String firebaseUid) {
        UserEntity user = findUser(firebaseUid);
        userRepository.findByIdForUpdate(user.getId());
        GpProApplicationEntity app = applicationRepository.findFirstByUserIdAndStatusIn(user.getId(), OPEN)
                .orElseThrow(GpProApplicationService::applicationNotFound);
        app.setStatus(GpProApplicationStatus.CANCELLED);
        app.clearBusinessDetails();
        applicationRepository.saveAndFlush(app);
        int purged = documentService.purgeAll(app.getId());
        auditService.log("GP_PRO_APPLICATION", app.getId(), "GP_PRO_APPLICATION_CANCELLED", user.getId(),
                Map.of("purgedDocuments", purged));
    }

    /**
     * Sortie en un clic : le voyageur quitte lui-même le statut GP Pro. Retire le badge (motif {@code SELF}),
     * ramène un statut professionnel à particulier en effaçant les champs d'entreprise dans la même
     * transaction, annule la demande ouverte, clôt les signalements de revue. Une société perd en plus ses
     * justificatifs de société ({@link CompanyStatusLostEvent}) ; son gel « justificatif manquant » est conservé
     * (seul un admin peut le lever). 409 {@code gp-pro-not-active}
     * quand il n'y a ni badge ni demande ouverte (un second clic ne produit donc aucune erreur 500).
     */
    @Transactional
    public GpProStatusResponse resign(String firebaseUid) {
        UserEntity found = findUser(firebaseUid);
        // Verrou par utilisateur, puis le drapeau est relu en base : l'entité chargée avant le verrou peut être périmée.
        UserEntity user = userRepository.findByIdForUpdate(found.getId()).orElse(found);
        boolean hadBadge = userRepository.findGpProById(user.getId()).orElse(user.isGpPro());
        Optional<GpProApplicationEntity> open = applicationRepository.findFirstByUserIdAndStatusIn(user.getId(), OPEN);
        if (!hadBadge && open.isEmpty()) {
            throw conflict("gp-pro-not-active", "problem.gp-pro-not-active.status");
        }

        boolean statusChanged = false;
        if (hadBadge) {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            user.setGpPro(false);
            user.setGpProRevokedAt(now);
            user.setGpProRevokedReason(RESIGN_REASON);
            statusChanged = user.revertProfessionalToIndividual();
            userRepository.save(user);
            if (statusChanged) {
                // Identité de société effacée : ses justificatifs ne valent plus pour une identité future.
                documentService.purgeAllOfCompanyProofsOf(user.getId());
                companyProofs.softDeleteByUserId(user.getId(), now);
            }
            List<GpProReviewFlagEntity> flags = reviewFlags.findByUserIdAndResolvedAtIsNull(user.getId());
            flags.forEach(f -> f.setResolvedAt(now));
            reviewFlags.saveAll(flags);
        }
        if (open.isPresent()) {
            GpProApplicationEntity app = open.get();
            app.setStatus(GpProApplicationStatus.CANCELLED);
            app.clearBusinessDetails();
            applicationRepository.saveAndFlush(app);
            documentService.purgeAll(app.getId());
        }
        // Jamais la raison sociale, le numéro d'entreprise ni le pays dans l'audit (immuable).
        auditService.log("USER", user.getId(), "GP_PRO_RESIGNED", user.getId(),
                Map.of("hadBadge", hadBadge, "cancelledApplication", open.isPresent()));
        if (hadBadge) {
            events.publishEvent(new GpProStatusChangedEvent(user.getId(), false));
        }
        if (statusChanged) {
            events.publishEvent(new TravelerStatusChangedEvent(user.getId(), TravelerStatus.INDIVIDUAL));
            events.publishEvent(new CompanyStatusLostEvent(user.getId(), false));
        }
        return status(firebaseUid);
    }

    /** Données d'entreprise validées de la demande (numéro nettoyé ou nul, pays). */
    private record Business(String registrationNumber, String country) {
    }

    /**
     * Raison sociale et pays vont ensemble (les deux ou aucun) ; le numéro d'entreprise est facultatif mais, s'il
     * est donné, il doit être valide. Sans numéro ni pays (ancienne app) rien n'est exigé. Un numéro seul est
     * incomplet. Les messages ne citent jamais le numéro.
     */
    private static Business validateBusiness(GpProApplyRequest r) {
        String number = blankToNull(r.businessRegistrationNumber());
        String country = blankToNull(r.businessCountry());
        if (number == null && country == null) {
            return null;
        }
        String name = blankToNull(r.commercialName());
        if (country == null || name == null || name.length() < 2
                || name.codePoints().anyMatch(Character::isISOControl)
                || (number != null && (number.length() < 4 || number.length() > 40
                        || !REGISTRATION_NUMBER.matcher(number).matches()))
                || !COUNTRY.matcher(country).matches()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "gp-pro-business-incomplete", "problem.gp-pro-business-incomplete");
        }
        return new Business(number, country);
    }

    private UserEntity findUser(String firebaseUid) {
        return userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
    }

    private static YadonyBusinessException applicationNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "gp-pro-application-not-found", "problem.gp-pro-application-not-found.none-in-progress");
    }

    private static YadonyBusinessException documentNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "gp-pro-document-not-found", "problem.gp-pro-document-not-found");
    }

    private static YadonyBusinessException conflict(String code, String messageKey) {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, code, messageKey);
    }

    private static YadonyBusinessException openConflict() {
        return conflict("gp-pro-application-open", "problem.gp-pro-application-open");
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}

package com.yadony.api.messaging;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.PageResponse;
import com.yadony.api.common.YadonyBusinessException;
import java.util.List;
import com.yadony.api.messaging.dto.BatchConversationRequest;
import com.yadony.api.messaging.dto.BatchConversationResponse;
import com.yadony.api.messaging.dto.ConversationPresenceResponse;
import com.yadony.api.messaging.dto.ConversationResponse;
import com.yadony.api.messaging.dto.InquiryRequest;
import com.yadony.api.messaging.dto.LastMessageRequest;
import jakarta.validation.Valid;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@RestController
@RequestMapping("/conversations")
@PreAuthorize("hasAnyRole('SENDER', 'TRAVELER')")
public class ConversationController {

    private final ConversationRepository conversationRepository;
    private final ConversationService conversationService;
    private final UserRepository userRepository;
    private final BlockVisibility blockVisibility;
    private final ConversationBatchService batchService;
    private final InquiryCapability inquiryCapability;
    private final ConversationPresenceService presenceService;

    public ConversationController(ConversationRepository conversationRepository,
                                   ConversationService conversationService,
                                   UserRepository userRepository,
                                   BlockVisibility blockVisibility,
                                   ConversationBatchService batchService,
                                   InquiryCapability inquiryCapability,
                                   ConversationPresenceService presenceService) {
        this.conversationRepository = conversationRepository;
        this.conversationService = conversationService;
        this.userRepository = userRepository;
        this.blockVisibility = blockVisibility;
        this.batchService = batchService;
        this.inquiryCapability = inquiryCapability;
        this.presenceService = presenceService;
    }

    // GET /conversations — paginated list for the authenticated user
    //
    // La liste est triée par dernier message, le plus récent en tête, AVANT d'être
    // découpée en pages. La requête SQL n'avait pas d'ORDER BY : Postgres rendait les
    // lignes dans l'ordre physique de la table, et un utilisateur au-delà de 20 fils
    // voyait ses conversations actives sortir de la première page, la seule que l'app
    // charge. L'app remettait alors à zéro les non-lus des fils absents de cette page
    // (cf. FirestoreChatRepository.cleanupOrphanUnreadCounters) : nouveaux messages,
    // compteurs et badge disparaissaient ensemble.
    //
    // L'instant du dernier message vit dans Firestore et non dans Postgres, d'où le tri
    // en mémoire. Les réponses ne sont construites que pour la page demandée, en une
    // transaction qui charge ses entités par lot (cf. ConversationService#toResponses).
    @GetMapping
    public ResponseEntity<PageResponse<ConversationResponse>> listConversations(
            @PageableDefault(size = 20) Pageable pageable) {

        UserEntity currentUser = resolveCurrentUser();
        // Les fils dont la contrepartie est masquée disparaissent de la liste. Le filtrage
        // se fait en base ; l'appel sans exclusion est conservé pour le cas courant (aucun
        // blocage), un NOT IN vide n'étant pas valide.
        java.util.Set<UUID> hidden = blockVisibility.hiddenUserIdsFor(currentUser.getId());
        List<ConversationEntity> all = (hidden.isEmpty()
                ? conversationRepository.findByParticipant(currentUser.getId(), Pageable.unpaged())
                : conversationRepository.findByParticipantExcludingHidden(
                        currentUser.getId(), hidden, Pageable.unpaged()))
                .getContent().stream()
                // Une app qui n'a pas annoncé `inquiry` ne sait pas lire un fil sans bid.
                .filter(c -> !c.isInquiry() || inquiryCapability.enabled())
                .toList();

        java.util.Map<String, java.util.Map<String, Object>> meta = conversationService.fetchConversationMeta(
                all.stream().map(ConversationEntity::getFirestoreConversationId).toList());

        List<ConversationEntity> sorted = ConversationService.sortByLastActivity(all, meta);
        int from = (int) Math.min(pageable.getOffset(), sorted.size());
        int to = Math.min(from + pageable.getPageSize(), sorted.size());
        List<ConversationResponse> content =
                conversationService.toResponses(sorted.subList(from, to), currentUser.getId(), meta);

        Page<ConversationResponse> responsePage = new PageImpl<>(content, pageable, sorted.size());
        return ResponseEntity.ok(PageResponse.from(responsePage));
    }

    // GET /conversations/presence : « en ligne » et dernière connexion des interlocuteurs, pour les
    // fils actifs ou pour un seul (?conversationId=). Lecture légère, relue chaque minute par l'app.
    @GetMapping("/presence")
    public ResponseEntity<ConversationPresenceResponse> getPresence(
            @RequestParam(required = false) UUID conversationId) {
        return ResponseEntity.ok(presenceService.forUser(resolveCurrentUser().getId(), conversationId));
    }

    // GET /conversations/{id} — single conversation
    @GetMapping("/{id}")
    public ResponseEntity<ConversationResponse> getConversation(
            @PathVariable UUID id) {

        hideInquiryUnlessEnabled(id);
        UserEntity currentUser = resolveCurrentUser();
        ConversationEntity conv = conversationRepository
                .findByIdAndParticipant(id, currentUser.getId())
                .orElseThrow(() -> {
                    // Ancien destinataire d'une conversation fermée (lot 3C) : elle n'existe
                    // plus pour lui, comme elle a disparu de sa liste.
                    if (conversationRepository.existsRevokedForRecipient(id, currentUser.getId())) {
                        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "conversation-not-found", "problem.conversation-not-found");
                    }
                    return new ResponseStatusException(HttpStatus.FORBIDDEN,
                            "Conversation not found or access denied");
                });

        // Ouvrir directement un fil masqué doit échouer comme il a disparu de la liste.
        conversationService.assertMessagingAllowed(conv, currentUser.getId());

        return ResponseEntity.ok(conversationService.toResponse(conv, currentUser.getId()));
    }

    // GET /conversations/bid/{bidId} — conversation liée à un bid (get or create)
    @GetMapping("/bid/{bidId}")
    public ResponseEntity<ConversationResponse> getConversationByBidId(
            @PathVariable UUID bidId) {

        UserEntity currentUser = resolveCurrentUser();
        ConversationEntity conv = conversationService.getOrCreateByBidId(bidId, currentUser.getId());
        return ResponseEntity.ok(conversationService.toResponse(conv, currentUser.getId()));
    }

    // POST /conversations/inquiry — conversation de questions avant réservation (get or create).
    // Deux premiers appels simultanés du même couple (demandeur, annonce) : le second viole
    // conversations_inquiry_active_idx. getOrCreateInquiry est transactionnelle, la violation ne
    // s'y rattrape pas ; on la reprend ici, hors transaction, d'un seul nouvel appel qui trouve
    // alors la conversation du gagnant.
    // Avec {travelerId} (question à un GP Pro sans trajet), même reprise sur
    // conversations_inquiry_traveler_active_idx. L'un ou l'autre, sinon 400 inquiry-target-invalid.
    @PostMapping("/inquiry")
    public ResponseEntity<ConversationResponse> openInquiry(@Valid @RequestBody InquiryRequest body) {
        if (!body.hasSingleTarget()) {
            throw YadonyBusinessException.localized(HttpStatus.BAD_REQUEST, "inquiry-target-invalid", "problem.inquiry-target-invalid");
        }
        UserEntity currentUser = resolveCurrentUser();
        ConversationEntity conv;
        try {
            conv = openInquiryOnce(currentUser.getId(), body);
        } catch (DataIntegrityViolationException race) {
            conv = openInquiryOnce(currentUser.getId(), body);
        }
        return ResponseEntity.ok(conversationService.toResponse(conv, currentUser.getId()));
    }

    private ConversationEntity openInquiryOnce(UUID askerId, InquiryRequest body) {
        return body.travelerId() != null
                ? conversationService.getOrCreateTravelerInquiry(askerId, body.travelerId())
                : conversationService.getOrCreateInquiry(askerId, body.announcementId());
    }

    // POST /conversations/{id}/last-message — update Firestore last message preview
    @PostMapping("/{id}/last-message")
    public ResponseEntity<Void> updateLastMessage(
            @PathVariable UUID id,
            @Valid @RequestBody LastMessageRequest body) {

        hideInquiryUnlessEnabled(id);
        UserEntity currentUser = resolveCurrentUser();
        ConversationEntity conv = conversationRepository
                .findByIdAndParticipant(id, currentUser.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Conversation not found or access denied"));

        // Poster dans un fil dont la contrepartie est masquée est refusé (404 silencieux).
        conversationService.assertMessagingAllowed(conv, currentUser.getId());

        conversationService.updateLastMessage(conv.getFirestoreConversationId(), body.preview());

        return ResponseEntity.noContent().build();
    }

    // DELETE /conversations/{id} — unilateral soft-delete (other party goes read-only)
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteConversation(@PathVariable UUID id) {
        hideInquiryUnlessEnabled(id);
        UserEntity currentUser = resolveCurrentUser();
        conversationService.deleteConversation(id, currentUser.getId());
        return ResponseEntity.noContent().build();
    }

    // GET /conversations/archived — conversations archivées par l'utilisateur courant.
    // Même enveloppe que GET /conversations : le client mobile lit `content` depuis
    // dony_app #238 et une liste nue faisait échouer son écran des archivées. La liste
    // est courte et filtrée en mémoire (cf. ConversationService), une page unique la
    // porte entièrement.
    @GetMapping("/archived")
    public ResponseEntity<PageResponse<ConversationResponse>> listArchivedConversations() {
        UserEntity currentUser = resolveCurrentUser();
        boolean inquiryEnabled = inquiryCapability.enabled();
        List<ConversationResponse> archived =
                conversationService.getArchivedConversations(currentUser.getId()).stream()
                        .filter(r -> inquiryEnabled || !"INQUIRY".equals(r.kind()))
                        .toList();
        return ResponseEntity.ok(PageResponse.from(new PageImpl<>(archived)));
    }

    // POST /conversations/{id}/archive — archiver une conversation
    @PostMapping("/{id}/archive")
    public ResponseEntity<Void> archiveConversation(@PathVariable UUID id) {
        hideInquiryUnlessEnabled(id);
        UserEntity currentUser = resolveCurrentUser();
        conversationService.archiveConversation(id, currentUser.getId());
        return ResponseEntity.noContent().build();
    }

    // POST /conversations/{id}/unarchive — désarchiver une conversation
    @PostMapping("/{id}/unarchive")
    public ResponseEntity<Void> unarchiveConversation(@PathVariable UUID id) {
        hideInquiryUnlessEnabled(id);
        UserEntity currentUser = resolveCurrentUser();
        conversationService.unarchiveConversation(id, currentUser.getId());
        return ResponseEntity.noContent().build();
    }

    // POST /conversations/{id}/mute — sourdine (FLUTTER-CM) : plus de push pour les nouveaux
    // messages de ce fil, pour l'appelant seul. Non-lus et appels inchangés. Idempotent.
    @PostMapping("/{id}/mute")
    public ResponseEntity<Void> muteConversation(@PathVariable UUID id) {
        hideInquiryUnlessEnabled(id);
        UserEntity currentUser = resolveCurrentUser();
        conversationService.muteNotifications(id, currentUser.getId());
        return ResponseEntity.noContent().build();
    }

    // POST /conversations/{id}/unmute — réactive les push de ce fil. Idempotent.
    @PostMapping("/{id}/unmute")
    public ResponseEntity<Void> unmuteConversation(@PathVariable UUID id) {
        hideInquiryUnlessEnabled(id);
        UserEntity currentUser = resolveCurrentUser();
        conversationService.unmuteNotifications(id, currentUser.getId());
        return ResponseEntity.noContent().build();
    }

    // POST /conversations/batch/archive|unarchive|delete — sélection multiple de la liste
    // (FLUTTER-M4). Corps { "ids": [...] }, 1 à 100 identifiants (422 sinon). Chaque id
    // suit la règle de l'appel unitaire (propriété vérifiée, soft delete, audit) ; la
    // réponse est toujours 200 avec un résultat par id, un refus n'annulant pas les autres.
    // Les chemins littéraux priment sur /{id}/archive dans le routage Spring.
    @PostMapping("/batch/archive")
    public ResponseEntity<BatchConversationResponse> archiveConversations(
            @Valid @RequestBody BatchConversationRequest body) {
        return ResponseEntity.ok(batchService.archive(body.ids(), resolveCurrentUser().getId()));
    }

    @PostMapping("/batch/unarchive")
    public ResponseEntity<BatchConversationResponse> unarchiveConversations(
            @Valid @RequestBody BatchConversationRequest body) {
        return ResponseEntity.ok(batchService.unarchive(body.ids(), resolveCurrentUser().getId()));
    }

    @PostMapping("/batch/delete")
    public ResponseEntity<BatchConversationResponse> deleteConversations(
            @Valid @RequestBody BatchConversationRequest body) {
        return ResponseEntity.ok(batchService.delete(body.ids(), resolveCurrentUser().getId()));
    }

    // POST /conversations/{id}/restore — restore the requesting user's deleted copy
    @PostMapping("/{id}/restore")
    public ResponseEntity<ConversationResponse> restoreConversation(@PathVariable UUID id) {
        hideInquiryUnlessEnabled(id);
        UserEntity currentUser = resolveCurrentUser();
        ConversationEntity conv = conversationService.restoreConversation(id, currentUser.getId());
        return ResponseEntity.ok(conversationService.toResponse(conv, currentUser.getId()));
    }

    // L'ancien POST /conversations/{id}/upload (URL présignée 7 j que le client écrivait
    // lui-même dans Firestore) est retiré : aucun appelant, et il contournait la politique de
    // médias. Les photos passent par ConversationMediaController (FLUTTER-B4).

    /**
     * Une conversation INQUIRY n'existe, pour une app qui n'a pas annoncé la capacité `inquiry`,
     * que comme un identifiant inconnu : même erreur que « conversation introuvable ».
     */
    private void hideInquiryUnlessEnabled(UUID id) {
        if (inquiryCapability.enabled()) {
            return;
        }
        conversationRepository.findById(id).filter(ConversationEntity::isInquiry).ifPresent(c -> {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Conversation not found or access denied");
        });
    }

    private UserEntity resolveCurrentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
        }
        String uid = (String) auth.getPrincipal();
        return userRepository.findByFirebaseUid(uid)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                        "User not found for uid: " + uid));
    }
}

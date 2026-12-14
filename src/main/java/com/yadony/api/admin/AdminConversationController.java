package com.yadony.api.admin;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.dto.AdminConversationResponse;
import com.yadony.api.admin.dto.RestoreRequest;
import com.yadony.api.common.YadonyBusinessException;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import com.yadony.api.admin.dto.AdminMessageResponse;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.MatchingTextUtil;
import com.yadony.api.messaging.SystemMessages;
import com.yadony.api.messaging.ConversationEntity;
import com.yadony.api.messaging.ConversationRepository;
import com.yadony.api.messaging.FirestoreService;
import com.yadony.api.messaging.MessagingImageEntity;
import com.yadony.api.messaging.MessagingImageRepository;
import com.yadony.api.messaging.MessagingVoiceEntity;
import com.yadony.api.messaging.MessagingVoiceRepository;
import com.yadony.api.signalements.ReportRepository;
import com.yadony.api.common.StorageService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/admin/conversations")
@PreAuthorize("hasRole('ADMIN')")
public class AdminConversationController {

    private final ConversationRepository conversationRepository;
    private final FirestoreService firestoreService;
    private final AuditService auditService;
    private final UserRepository userRepository;
    private final AdminMessageModerationService messageModeration;
    private final MessagingImageRepository imageRepository;
    private final MessagingVoiceRepository voiceRepository;
    private final StorageService storageService;
    private final ReportRepository reportRepository;

    /** Taille maximale d'une page et nombre de comptes retenus par une recherche de nom. */
    static final int MAX_PAGE_SIZE = 100;
    static final int MAX_NAME_MATCHES = 200;
    static final int MIN_SEARCH_LENGTH = 2;
    static final int REASON_MAX = 500;

    /** Durée de vie des URL signées des photos vues par l'admin (FLUTTER-B4). */
    static final java.time.Duration IMAGE_URL_TTL = java.time.Duration.ofMinutes(15);

    public AdminConversationController(ConversationRepository conversationRepository,
                                       FirestoreService firestoreService,
                                       AuditService auditService,
                                       UserRepository userRepository,
                                       AdminMessageModerationService messageModeration,
                                       MessagingImageRepository imageRepository,
                                       MessagingVoiceRepository voiceRepository,
                                       StorageService storageService,
                                       ReportRepository reportRepository) {
        this.conversationRepository = conversationRepository;
        this.firestoreService = firestoreService;
        this.auditService = auditService;
        this.userRepository = userRepository;
        this.messageModeration = messageModeration;
        this.imageRepository = imageRepository;
        this.voiceRepository = voiceRepository;
        this.storageService = storageService;
        this.reportRepository = reportRepository;
    }

    /**
     * @param flagged vrai : seulement les conversations qui ont un signalement ouvert sur un message
     * @param q       nom d'un participant (au moins 2 caractères, sans tenir compte de la casse)
     */
    @PreAuthorize("hasAuthority('MODERATION_VIEW')")
    @GetMapping
    public ResponseEntity<Page<AdminConversationResponse>> listAllConversations(
            @RequestParam(required = false) Boolean flagged,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        var pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE),
                Sort.by(Sort.Direction.DESC, "createdAt"));

        String search = q == null ? "" : q.strip();
        boolean filterUsers = search.length() >= MIN_SEARCH_LENGTH;
        List<UUID> matchingUsers = filterUsers
                ? userRepository.findIdsByNameLike("%" + escapeLike(search.toLowerCase()) + "%",
                        PageRequest.of(0, MAX_NAME_MATCHES))
                : List.of();
        if (filterUsers && matchingUsers.isEmpty()) {
            return ResponseEntity.ok(Page.empty(pageable));
        }
        Page<ConversationEntity> conversations = conversationRepository.findForModeration(
                Boolean.TRUE.equals(flagged), filterUsers,
                filterUsers ? matchingUsers : List.of(new UUID(0, 0)), pageable);

        // Batch : noms des participants + lastMessageAt Firestore (un seul getAll) + signalements ouverts.
        Set<UUID> userIds = new HashSet<>();
        for (ConversationEntity c : conversations.getContent()) {
            // participantAId : expéditeur ou destinataire selon le type (cf. ConversationEntity).
            if (c.participantAId() != null) userIds.add(c.participantAId());
            if (c.getTravelerId() != null) userIds.add(c.getTravelerId());
        }
        Map<UUID, UserEntity> usersById = userRepository.findAllById(userIds).stream()
                .filter(u -> u.getId() != null)
                .collect(Collectors.toMap(UserEntity::getId, Function.identity(), (a, b) -> a));
        Map<String, Map<String, Object>> meta = firestoreService.getConversationMeta(
                conversations.getContent().stream()
                        .map(ConversationEntity::getFirestoreConversationId)
                        .filter(Objects::nonNull)
                        .toList());
        Map<UUID, Integer> openReports = openReportCounts(conversations.getContent());

        Page<AdminConversationResponse> result = conversations.map(c -> {
            Map<String, Object> m = meta.get(c.getFirestoreConversationId());
            return AdminConversationResponse.from(
                    c,
                    userName(c.participantAId(), usersById),
                    userName(c.getTravelerId(), usersById),
                    lastMessageAt(m),
                    lastMessagePreview(m),
                    openReports.getOrDefault(c.getId(), 0));
        });
        return ResponseEntity.ok(result);
    }

    private Map<UUID, Integer> openReportCounts(List<ConversationEntity> conversations) {
        List<UUID> ids = conversations.stream().map(ConversationEntity::getId).filter(Objects::nonNull).toList();
        if (ids.isEmpty()) return Map.of();
        Map<UUID, Integer> counts = new java.util.HashMap<>();
        for (Object[] row : reportRepository.countOpenMessageReports(ids)) {
            counts.put((UUID) row[0], ((Number) row[1]).intValue());
        }
        return counts;
    }

    /** Les jokers LIKE saisis par l'administrateur sont des caractères ordinaires. */
    public static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    @PreAuthorize("hasAuthority('MODERATION_VIEW')")
    @GetMapping("/{conversationId}/messages")
    public ResponseEntity<List<AdminMessageResponse>> getMessages(@PathVariable String conversationId) {
        ConversationEntity conv = conversationRepository.findByFirestoreConversationId(conversationId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found"));

        // Clés des photos lues en base, jamais dans le document Firestore (modifiable par un client).
        Map<String, MessagingImageEntity> imagesByMessageId = imageRepository.findByConversationId(conv.getId())
                .stream()
                .collect(Collectors.toMap(MessagingImageEntity::getFirestoreMessageId, Function.identity(),
                        (a, b) -> a));

        // Idem pour les vocaux (YADO-2249).
        Map<String, MessagingVoiceEntity> voicesByMessageId = voiceRepository.findByConversationId(conv.getId())
                .stream()
                .collect(Collectors.toMap(MessagingVoiceEntity::getFirestoreMessageId, Function.identity(),
                        (a, b) -> a));

        List<Map<String, Object>> raw = firestoreService.listMessages(conversationId);

        // Noms d'expéditeur en lot : senderId = UID Firebase (UUID accepté, "SYSTEM" = plateforme).
        Set<String> senderIds = raw.stream()
                .map(m -> (String) m.get("senderId"))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<String, UserEntity> senders = MessageSenders.resolve(userRepository, senderIds);

        List<AdminMessageResponse> messages = raw.stream()
                .map(m -> {
                    String deletedAt = m.get("deletedAt") != null ? m.get("deletedAt").toString() : null;
                    String type = m.get("type") != null ? m.get("type").toString() : "TEXT";
                    MessagingImageEntity image = imagesByMessageId.get((String) m.get("id"));
                    boolean liveImage = image != null && !image.isPurged();
                    MessagingVoiceEntity voice = voicesByMessageId.get((String) m.get("id"));
                    boolean liveVoice = voice != null && !voice.isPurged();
                    return new AdminMessageResponse(
                            (String) m.get("id"),
                            conversationId,
                            senderName((String) m.get("senderId"), senders),
                            (String) m.getOrDefault("body", ""),
                            false,
                            deletedAt != null,
                            (String) m.get("sentAt"),
                            deletedAt,
                            // Seul le serveur écrit deletedAt sur un message (règles Firestore).
                            deletedAt != null,
                            type,
                            liveImage ? signedUrl(image.getImageKey()) : null,
                            liveImage ? signedUrl(image.getThumbKey()) : null,
                            liveVoice ? signedUrl(voice.getVoiceKey()) : null,
                            voice != null ? voice.getDurationMs() : null);
                })
                .toList();
        return ResponseEntity.ok(messages);
    }

    @PreAuthorize("hasRole('ADMIN') and hasAuthority('MESSAGE_DELETE')")
    @DeleteMapping("/{conversationId}/messages/{messageId}")
    public ResponseEntity<Void> deleteMessage(
            @PathVariable String conversationId,
            @PathVariable String messageId,
            @RequestParam(required = false) String reason,
            Authentication authentication) {
        String note = reason == null ? null : reason.strip();
        if (note != null && note.length() > REASON_MAX) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "message-reason-invalid", "problem.admin.message-reason-invalid", String.valueOf(REASON_MAX));
        }
        // L'admin authentifié est un AdminPrincipal : l'ancien @AuthenticationPrincipal
        // UserEntity valait toujours null et gravait une trace sans acteur dans audit_log.
        UUID adminId = AdminPrincipal.requireAdminId(authentication);

        ConversationEntity conv = conversationRepository
                .findByFirestoreConversationId(conversationId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found"));

        messageModeration.deleteMessage(conv, messageId, adminId, note);

        return ResponseEntity.noContent().build();
    }

    /**
     * Annule une suppression de message. Possible parce que {@code softDeleteMessage} ne pose
     * que {@code deletedAt} : le corps, l'image et la position restent dans le document.
     */
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('MESSAGE_DELETE')")
    @PostMapping("/{conversationId}/messages/{messageId}/restore")
    public ResponseEntity<Void> restoreMessage(
            @PathVariable String conversationId,
            @PathVariable String messageId,
            @Valid @RequestBody RestoreRequest request,
            Authentication authentication) {
        UUID adminId = AdminPrincipal.requireAdminId(authentication);

        ConversationEntity conv = conversationRepository
                .findByFirestoreConversationId(conversationId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "conversation-not-found", "problem.conversation-not-found"));

        switch (firestoreService.restoreMessage(conversationId, messageId)) {
            case NOT_FOUND -> throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "message-not-found", "problem.admin.message-not-found");
            case NOT_DELETED -> throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "message-not-deleted", "problem.admin.message-not-deleted");
            case RESTORED -> { }
        }

        auditService.log("message", conv.getId(), "MESSAGE_ADMIN_RESTORED", adminId,
                Map.of("conversationId", conversationId, "messageId", messageId,
                        "reason", request.normalizedReason()));
        return ResponseEntity.noContent().build();
    }

    // ---- Helpers -------------------------------------------------------------

    /** URL signée courte ; un échec de signature ne casse pas la lecture de la conversation. */
    private String signedUrl(String key) {
        try {
            return storageService.generatePresignedUrl(key, IMAGE_URL_TTL);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String userName(UUID userId, Map<UUID, UserEntity> users) {
        if (userId == null) return null;
        UserEntity u = users.get(userId);
        return u != null ? MatchingTextUtil.buildName(u) : null;
    }

    /** Nom de l'expéditeur ; {@code null} si son compte est introuvable ou supprimé. */
    private static String senderName(String senderId, Map<String, UserEntity> senders) {
        if (senderId == null) return null;
        if (SystemMessages.isSystemSender(senderId)) return "Systeme";
        UserEntity u = senders.get(senderId);
        return u != null ? MatchingTextUtil.buildName(u) : null;
    }

    private static String lastMessagePreview(Map<String, Object> meta) {
        if (meta == null) return null;
        Object v = meta.get("lastMessagePreview");
        return v != null && !v.toString().isBlank() ? v.toString() : null;
    }

    private static String lastMessageAt(Map<String, Object> meta) {
        if (meta == null) return null;
        Object v = meta.get("lastMessageAt");
        return v != null ? v.toString() : null;
    }
}

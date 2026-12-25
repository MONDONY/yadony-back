package com.yadony.api.messaging;

import com.github.benmanes.caffeine.cache.Cache;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Envoi et lecture des messages vocaux (YADO-2249), sur le modèle des photos
 * ({@link ConversationMediaService}).
 *
 * <p>Le client n'écrit jamais un message vocal : il envoie le fichier M4A ici, le back le valide,
 * le range dans R2 tel quel, trace la clé en base puis écrit le message dans Firestore. La lecture
 * passe aussi par le back, participants seulement, sans URL signée : un vocal purgé ou un message
 * supprimé répondent 410.
 *
 * <p>Mêmes garde-fous que les photos : participant, messagerie non coupée, fenêtre de contact
 * ({@link ConversationMediaPolicy}, qui refuse aussi les questions avant réservation), quotas.
 */
@Service
public class ConversationVoiceService {

    private static final Logger log = LoggerFactory.getLogger(ConversationVoiceService.class);

    static final int USER_LIMIT = 10;
    static final int CONVERSATION_DAILY_LIMIT = 50;

    /** Un vocal dure de 1 à 60 secondes. */
    static final int MIN_DURATION_MS = 1_000;
    static final int MAX_DURATION_MS = 60_000;

    private final ConversationRepository conversationRepository;
    private final ConversationService conversationService;
    private final ConversationMediaPolicy mediaPolicy;
    private final MessagingVoiceRepository voiceRepository;
    private final StorageService storageService;
    private final FirestoreService firestoreService;
    private final AuditService auditService;
    private final Cache<String, AtomicInteger> userRateCache;
    private final Cache<String, AtomicInteger> conversationRateCache;
    private final String apiBaseUrl;

    public ConversationVoiceService(ConversationRepository conversationRepository,
                                    ConversationService conversationService,
                                    ConversationMediaPolicy mediaPolicy,
                                    MessagingVoiceRepository voiceRepository,
                                    StorageService storageService,
                                    FirestoreService firestoreService,
                                    AuditService auditService,
                                    @Qualifier("messagingVoiceUserRateCache")
                                    Cache<String, AtomicInteger> userRateCache,
                                    @Qualifier("messagingVoiceConversationRateCache")
                                    Cache<String, AtomicInteger> conversationRateCache,
                                    @Value("${app.base-url:http://localhost:8080}") String appBaseUrl) {
        this.conversationRepository = conversationRepository;
        this.conversationService = conversationService;
        this.mediaPolicy = mediaPolicy;
        this.voiceRepository = voiceRepository;
        this.storageService = storageService;
        this.firestoreService = firestoreService;
        this.auditService = auditService;
        this.userRateCache = userRateCache;
        this.conversationRateCache = conversationRateCache;
        // Même construction que ConversationMediaService : app.base-url s'arrête à l'hôte.
        this.apiBaseUrl = (appBaseUrl != null && appBaseUrl.endsWith("/")
                ? appBaseUrl.substring(0, appBaseUrl.length() - 1) : appBaseUrl) + "/api/v1";
    }

    /**
     * Envoie un vocal dans la conversation et rend l'identifiant du message Firestore.
     *
     * @param durationMs durée déclarée par le client (affichage seulement), de 1000 à 60000 ms
     * @throws ResponseStatusException 403 si l'appelant n'est pas participant
     * @throws YadonyBusinessException 403 {@code media-not-allowed}, 422 ({@code invalid-voice},
     *         {@code invalid-voice-duration}, {@code invalid-reply-to}), 429
     *         {@code media-rate-limited}, 503 {@code media-send-failed}
     */
    // Pas de transaction englobante : l'envoi vers R2 prend du temps, une connexion de base ne
    // doit pas rester tenue pendant ce temps-là.
    public String sendVoice(UUID conversationId, UserEntity sender, MultipartFile file, int durationMs,
                            String replyToId) {
        ConversationEntity conv = conversationRepository.findByIdAndParticipant(conversationId, sender.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Conversation not found or access denied"));
        conversationService.assertMessagingAllowed(conv, sender.getId());
        mediaPolicy.assertVoiceAllowed(conv, sender);

        String replyTo = MediaSendSupport.normalizeReplyTo(replyToId);
        if (durationMs < MIN_DURATION_MS || durationMs > MAX_DURATION_MS) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-voice-duration",
                    "problem.invalid-voice-duration");
        }
        storageService.validateVoiceUpload(file);

        List<AtomicInteger> counters = MediaSendSupport.consumeQuota(userRateCache, conversationRateCache,
                sender.getId(), conv.getId(), USER_LIMIT, CONVERSATION_DAILY_LIMIT,
                "problem.voice-rate-limited.user", "problem.voice-rate-limited.conversation");
        String prefix = "messaging/" + conv.getFirestoreConversationId() + "/";
        String messageId = MediaSendSupport.newMessageId();
        String storedKey = null;
        MessagingVoiceEntity row = null;
        try {
            byte[] bytes = file.getBytes();
            storedKey = storageService.storeMessagingVoice(prefix, messageId, bytes, sender.getId());
            row = voiceRepository.save(new MessagingVoiceEntity(conv.getId(), conv.getBidId(), messageId,
                    sender.getId(), storedKey, durationMs, bytes.length));
            firestoreService.addVoiceMessage(conv.getFirestoreConversationId(), messageId,
                    sender.getFirebaseUid(), storedKey, durationMs, voiceUrl(conv.getId(), messageId), replyTo);
        } catch (IOException | RuntimeException e) {
            counters.forEach(AtomicInteger::decrementAndGet);
            if (row != null) {
                // Message jamais écrit : la ligne ne désigne rien (soft delete, jamais de DELETE).
                row.softDelete();
                voiceRepository.save(row);
            }
            if (storedKey != null) {
                storageService.deleteQuietly(storedKey);
            }
            if (e instanceof YadonyBusinessException business) {
                throw business;
            }
            log.warn("Envoi de vocal en échec pour {} : {}", conv.getId(), e.toString());
            throw YadonyBusinessException.localized(HttpStatus.SERVICE_UNAVAILABLE, "media-send-failed",
                    "problem.voice-send-failed");
        }

        conversationService.updateLastMessage(conv.getFirestoreConversationId(), FirestoreService.VOICE_PREVIEW);
        auditService.log("conversation", conv.getId(), "MESSAGE_VOICE_SENT", sender.getId(),
                Map.of("messageId", messageId, "durationMs", durationMs));
        return messageId;
    }

    /**
     * Octets d'un vocal, participant uniquement.
     *
     * @throws YadonyBusinessException 404 {@code voice-not-found}, 410 {@code voice-unavailable}
     */
    // Pas de transaction englobante : chaque lecture de la base a sa transaction courte, et la
    // connexion JDBC est rendue avant l'appel Firestore puis le téléchargement R2.
    public byte[] loadVoice(UUID conversationId, UUID userId, String messageId) {
        ConversationEntity conv = conversationRepository.findByIdAndParticipantIgnoreDeleted(conversationId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Conversation not found or access denied"));
        conversationService.assertMessagingAllowed(conv, userId);

        if (messageId == null || !MediaSendSupport.MESSAGE_ID.matcher(messageId).matches()) {
            throw voiceNotFound();
        }
        MessagingVoiceEntity voice = voiceRepository
                .findByConversationIdAndFirestoreMessageId(conv.getId(), messageId)
                .orElseThrow(ConversationVoiceService::voiceNotFound);
        if (voice.isPurged()) {
            throw voiceGone();
        }
        // Message supprimé par la modération : le vocal ne se lit plus (il reste en R2, une
        // restauration admin le rend de nouveau lisible).
        boolean deleted = firestoreService.findMessage(conv.getFirestoreConversationId(), messageId)
                .map(FirestoreService.MessageSnapshot::deleted)
                .orElse(false);
        if (deleted) {
            throw voiceGone();
        }
        return storageService.downloadBytes(voice.getVoiceKey()).orElseThrow(ConversationVoiceService::voiceGone);
    }

    /** URL stable (participant + jeton requis) du fichier, écrite dans le message. */
    String voiceUrl(UUID conversationId, String messageId) {
        return apiBaseUrl + "/conversations/" + conversationId + "/messages/" + messageId + "/voice";
    }

    private static YadonyBusinessException voiceNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "voice-not-found", "problem.voice-not-found");
    }

    private static YadonyBusinessException voiceGone() {
        return YadonyBusinessException.localized(HttpStatus.GONE, "voice-unavailable", "problem.voice-unavailable");
    }
}

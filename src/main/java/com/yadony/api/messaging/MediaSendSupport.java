package com.yadony.api.messaging;

import com.github.benmanes.caffeine.cache.Cache;
import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Aides communes à l'envoi d'un média de messagerie (photo : {@link ConversationMediaService},
 * vocal : {@link ConversationVoiceService}) : identifiant de message, citation d'un message et
 * quotas anti-spam. Sorties de {@code ConversationMediaService} sans changement de comportement.
 */
final class MediaSendSupport {

    /** Même alphabet et même longueur que les identifiants auto de Firestore. */
    private static final String ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final int ID_LENGTH = 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    static final Pattern MESSAGE_ID = Pattern.compile("[A-Za-z0-9]{1,40}");

    private MediaSendSupport() {}

    /** Identifiant de document Firestore, fixé avant l'envoi pour nommer l'objet R2. */
    static String newMessageId() {
        StringBuilder sb = new StringBuilder(ID_LENGTH);
        for (int i = 0; i < ID_LENGTH; i++) {
            sb.append(ID_ALPHABET.charAt(RANDOM.nextInt(ID_ALPHABET.length())));
        }
        return sb.toString();
    }

    /** {@code null} pour une absence de citation (vide ou blanc), sinon l'id nettoyé ; 422 si invalide. */
    static String normalizeReplyTo(String replyToId) {
        if (replyToId == null || replyToId.isBlank()) {
            return null;
        }
        String trimmed = replyToId.trim();
        if (!MESSAGE_ID.matcher(trimmed).matches()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-reply-to",
                    "problem.invalid-reply-to");
        }
        return trimmed;
    }

    /**
     * Consomme un envoi sur le quota par utilisateur (fenêtre courte) et sur le quota par
     * utilisateur et conversation (fenêtre d'un jour). Un refus ne consomme rien. Rend les
     * compteurs à décrémenter si l'envoi échoue ensuite.
     *
     * @throws YadonyBusinessException 429 {@code media-rate-limited}, message {@code userMessageKey}
     *         ou {@code conversationMessageKey} selon le quota dépassé
     */
    static List<AtomicInteger> consumeQuota(Cache<String, AtomicInteger> userCache,
                                            Cache<String, AtomicInteger> conversationCache,
                                            UUID userId, UUID conversationId,
                                            int userLimit, int conversationLimit,
                                            String userMessageKey, String conversationMessageKey) {
        List<AtomicInteger> taken = new ArrayList<>(2);
        AtomicInteger user = userCache.get(userId.toString(), k -> new AtomicInteger());
        taken.add(user);
        AtomicInteger conversation = conversationCache.get(conversationId + ":" + userId,
                k -> new AtomicInteger());
        taken.add(conversation);
        boolean overUser = user.incrementAndGet() > userLimit;
        boolean overConversation = conversation.incrementAndGet() > conversationLimit;
        if (overUser || overConversation) {
            taken.forEach(AtomicInteger::decrementAndGet);
            throw YadonyBusinessException.localized(HttpStatus.TOO_MANY_REQUESTS, "media-rate-limited",
                    overUser ? userMessageKey : conversationMessageKey);
        }
        return taken;
    }
}

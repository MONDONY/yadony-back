package com.yadony.api.messaging;

import com.yadony.api.auth.UserPresenceView;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.messaging.dto.ConversationPresenceResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * « En ligne » et dernière connexion des interlocuteurs, dans la messagerie seulement (le profil
 * public reste au jour près).
 *
 * <p>Relu chaque minute par l'app tant que la liste ou un fil est à l'écran : base seulement,
 * jamais Firestore, et un nombre de requêtes qui ne dépend pas du nombre de fils.
 */
@Service
public class ConversationPresenceService {

    /** Plus de deux signaux de l'app (un toutes les 50 secondes) : un signal perdu ne se voit pas. */
    static final long ONLINE_WITHIN_SECONDS = 120;

    private final ConversationRepository conversationRepository;
    private final UserRepository userRepository;
    private final BidRepository bidRepository;
    private final BlockVisibility blockVisibility;
    private final Clock clock;

    @Autowired
    public ConversationPresenceService(ConversationRepository conversationRepository, UserRepository userRepository,
                                       BidRepository bidRepository, BlockVisibility blockVisibility) {
        this(conversationRepository, userRepository, bidRepository, blockVisibility, Clock.systemUTC());
    }

    ConversationPresenceService(ConversationRepository conversationRepository, UserRepository userRepository,
                                BidRepository bidRepository, BlockVisibility blockVisibility, Clock clock) {
        this.conversationRepository = conversationRepository;
        this.userRepository = userRepository;
        this.bidRepository = bidRepository;
        this.blockVisibility = blockVisibility;
        this.clock = clock;
    }

    /**
     * @param conversationId un seul fil (archivé compris), ou {@code null} pour les fils actifs de
     *        {@code userId}. Un fil inconnu ou d'autrui donne une liste vide, jamais une erreur.
     */
    @Transactional(readOnly = true)
    public ConversationPresenceResponse forUser(UUID userId, UUID conversationId) {
        List<ConversationEntity> conversations = conversationId == null
                ? conversationRepository.findByParticipant(userId, Pageable.unpaged()).getContent()
                : conversationRepository.findByIdAndParticipant(conversationId, userId).stream().toList();
        if (conversations.isEmpty()) {
            return new ConversationPresenceResponse(List.of());
        }

        // Tout blocage masque la présence, même quand un colis en cours garde le fil ouvert :
        // hiddenUserIdsFor, qui laisse passer ces couples, ne convient pas ici.
        Set<UUID> blocked = blockVisibility.blockedRelationIdsFor(userId);
        Map<UUID, BidEntity> bids = bidsOf(conversations);
        List<ConversationEntity> open = conversations.stream()
                .filter(c -> !blocked.contains(ConversationService.otherUserId(c, userId)))
                .filter(c -> isOpen(c, userId, c.getBidId() == null ? null : bids.get(c.getBidId())))
                .toList();
        if (open.isEmpty()) {
            return new ConversationPresenceResponse(List.of());
        }

        Map<UUID, LocalDateTime> lastSeen = userRepository.findPresenceByIds(open.stream()
                        .map(c -> ConversationService.otherUserId(c, userId)).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(UserPresenceView::getId, UserPresenceView::getLastSeenAt));
        LocalDateTime now = LocalDateTime.now(clock);
        return new ConversationPresenceResponse(open.stream()
                .filter(c -> lastSeen.containsKey(ConversationService.otherUserId(c, userId)))
                .map(c -> item(c.getId(), lastSeen.get(ConversationService.otherUserId(c, userId)), now))
                .toList());
    }

    private static ConversationPresenceResponse.Item item(UUID conversationId, LocalDateTime lastSeenAt,
                                                          LocalDateTime now) {
        long secondsAgo = Math.max(0, ChronoUnit.SECONDS.between(lastSeenAt, now));
        return new ConversationPresenceResponse.Item(conversationId, secondsAgo < ONLINE_WITHIN_SECONDS, secondsAgo);
    }

    private Map<UUID, BidEntity> bidsOf(List<ConversationEntity> conversations) {
        Set<UUID> bidIds = conversations.stream().map(ConversationEntity::getBidId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        return bidIds.isEmpty() ? Map.of() : bidRepository.findAllById(bidIds).stream()
                .collect(Collectors.toMap(BidEntity::getId, Function.identity()));
    }

    /**
     * Même règle que {@code readOnly} dans la réponse d'une conversation, plus les fils vidés et les
     * questions jamais écrites : l'autre ignore ce fil, il suffirait de l'ouvrir pour suivre sa
     * présence à son insu.
     */
    private static boolean isOpen(ConversationEntity conv, UUID userId, BidEntity bid) {
        return !conv.isMessagesPurged()
                && !conv.isInquiryWithoutMessage()
                && !conv.isReadOnlyFor(userId)
                && !ConversationService.isClosedBySenderNoShow(conv, bid)
                && !ConversationService.isClosedByNeverAccepted(conv, bid);
    }
}

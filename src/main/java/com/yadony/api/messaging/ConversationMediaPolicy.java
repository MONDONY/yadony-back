package com.yadony.api.messaging;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ContactWindow;
import com.yadony.api.matching.ParcelKind;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/**
 * Qui peut envoyer une photo ou un message vocal dans une conversation, et quand (FLUTTER-B4).
 *
 * <p>Même fenêtre que les appels ({@link ContactWindow}) : du bid accepté ET payé
 * (ACCEPTED, HANDED_OVER, IN_TRANSIT, ARRIVED) jusqu'à la livraison + {@code graceDays}
 * jours (COMPLETED), et pendant le retour d'un colis annulé après sa remise (FLUTTER-FM). La
 * conversation expéditeur ↔ voyageur s'ouvre aussi pendant la négociation d'un achat en ligne
 * ({@link ContactWindow#isChatOpen}, shopping lot 3), et le reste entre l'accord de cette négociation et ACCEPTED
 * ({@link ContactWindow#isShoppingAgreementAwaitingPayment}). Hors achat en ligne négocié, un bid AWAITING_PAYMENT est
 * exclu par construction : le mobile money
 * publie {@code BidAcceptedEvent} avant le paiement, seul le statut ACCEPTED atteste que
 * l'argent est pris, quel que soit le mode (carte, espèces avec commission, mobile money).
 *
 * <p>Les vocaux ({@link #checkVoice}, {@link #assertVoiceAllowed}) n'ont pas cette ouverture anticipée : pour un
 * achat en ligne aussi, ils attendent le transport payé, comme les appels (refonte R3).
 *
 * <p>Vaut pour les deux types de conversation d'un bid (expéditeur ↔ voyageur et
 * destinataire ↔ voyageur). Refusée sur une conversation fermée, en lecture seule ou
 * supprimée, entre comptes masqués l'un pour l'autre, ou pour un compte coupé de messagerie.
 */
@Component
public class ConversationMediaPolicy {

    /** Raison d'un refus, journalisée et utile aux tests ; le client ne reçoit que {@code media-not-allowed}. */
    public enum Denial { CONVERSATION_UNAVAILABLE, OUT_OF_WINDOW, BLOCKED, MESSAGING_MUTED, INQUIRY_TEXT_ONLY }

    public static final String ERROR_CODE = "media-not-allowed";

    private final BidRepository bidRepository;
    private final UserRepository userRepository;
    private final BlockVisibility blockVisibility;
    private final int graceDays;
    private final Clock clock;

    @Autowired
    public ConversationMediaPolicy(BidRepository bidRepository, UserRepository userRepository,
                                   BlockVisibility blockVisibility,
                                   @Value("${yadony.calls.delivery-grace-days:3}") int graceDays) {
        this(bidRepository, userRepository, blockVisibility, graceDays, Clock.systemUTC());
    }

    ConversationMediaPolicy(BidRepository bidRepository, UserRepository userRepository,
                            BlockVisibility blockVisibility, int graceDays, Clock clock) {
        this.bidRepository = bidRepository;
        this.userRepository = userRepository;
        this.blockVisibility = blockVisibility;
        this.graceDays = graceDays;
        this.clock = clock;
    }

    /** Variante qui charge le bid et l'utilisateur. */
    public Optional<Denial> check(ConversationEntity conv, UUID userId) {
        BidEntity bid = conv.getBidId() == null ? null : bidRepository.findById(conv.getBidId()).orElse(null);
        return check(conv, userId, bid, null);
    }

    /**
     * Évaluation sur le bid chargé : fenêtre de contact complète ({@link ContactWindow#isOpen(BidEntity,
     * int, LocalDateTime)}), retour d'un colis annulé après sa remise compris (FLUTTER-FM).
     */
    public Optional<Denial> check(ConversationEntity conv, UUID userId, BidEntity bid, UserEntity user) {
        return check(conv, userId, bid, user, false);
    }

    /**
     * Même évaluation ; {@code visibilityChecked} : la liste des conversations a déjà écarté les
     * contreparties masquées, le contrôle de blocage (symétrique) est sauté.
     */
    public Optional<Denial> check(ConversationEntity conv, UUID userId, BidEntity bid, UserEntity user,
                                  boolean visibilityChecked) {
        // Messagerie avant réservation : texte seul, aucune photo tant qu'il n'y a pas de bid.
        if (conv != null && conv.isInquiry()) {
            return Optional.of(Denial.INQUIRY_TEXT_ONLY);
        }
        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
        // Le retour ne concerne que l'expéditeur et le voyageur : la conversation destinataire
        // garde la fenêtre du seul statut.
        boolean open = conv != null && conv.isRecipientConversation()
                ? bid != null && ContactWindow.isOpen(bid.getStatus(), bid.getDeliveredAt(), graceDays, now)
                : ContactWindow.isChatOpen(bid, graceDays, now);
        return evaluate(conv, userId, open, user, visibilityChecked);
    }

    /**
     * Même évaluation pour un message vocal : seulement dans la fenêtre de contact
     * ({@link ContactWindow#isOpen(BidEntity, int, LocalDateTime)}), sans l'ouverture anticipée des photos
     * d'un achat en ligne.
     */
    public Optional<Denial> checkVoice(ConversationEntity conv, UUID userId, BidEntity bid, UserEntity user,
                                       boolean visibilityChecked) {
        Optional<Denial> media = check(conv, userId, bid, user, visibilityChecked);
        if (media.isPresent() || (conv != null && conv.isRecipientConversation())) {
            return media;
        }
        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
        return ContactWindow.isOpen(bid, graceDays, now) ? Optional.empty() : Optional.of(Denial.OUT_OF_WINDOW);
    }

    /**
     * Évaluation complète. Les filtres sans requête passent d'abord : la liste des
     * conversations l'appelle pour chaque fil, seuls ceux d'une commande en cours lisent
     * l'utilisateur et les blocages.
     *
     * @param user l'utilisateur s'il est déjà chargé, sinon {@code null} (lu ici au besoin)
     */
    public Optional<Denial> check(ConversationEntity conv, UUID userId, BidStatus bidStatus,
                                  LocalDateTime deliveredAt, UserEntity user) {
        return check(conv, userId, bidStatus, null, deliveredAt, user);
    }

    /**
     * Même évaluation, avec la nature du colis : la négociation d'un achat en ligne ouvre la
     * conversation expéditeur ↔ voyageur ({@link ContactWindow#isChatOpen}), jamais la
     * conversation destinataire.
     */
    public Optional<Denial> check(ConversationEntity conv, UUID userId, BidStatus bidStatus, ParcelKind parcelKind,
                                  LocalDateTime deliveredAt, UserEntity user) {
        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
        boolean open = conv != null && conv.isRecipientConversation()
                ? ContactWindow.isOpen(bidStatus, deliveredAt, graceDays, now)
                : ContactWindow.isChatOpen(bidStatus, parcelKind, deliveredAt, graceDays, now);
        return evaluate(conv, userId, open, user, false);
    }

    /**
     * @param visibilityChecked l'appelant a déjà écarté les contreparties masquées (liste des
     *                          conversations) : le contrôle de blocage, symétrique, est sauté.
     */
    private Optional<Denial> evaluate(ConversationEntity conv, UUID userId, boolean windowOpen, UserEntity user,
                                      boolean visibilityChecked) {
        if (conv == null || userId == null || conv.getDeletedAt() != null || conv.isClosed()
                || !isParticipant(conv, userId)
                || conv.isDeletedByUser(userId) || conv.isReadOnlyFor(userId)) {
            return Optional.of(Denial.CONVERSATION_UNAVAILABLE);
        }
        if (!windowOpen) {
            return Optional.of(Denial.OUT_OF_WINDOW);
        }
        UUID otherId = userId.equals(conv.participantAId()) ? conv.getTravelerId() : conv.participantAId();
        if (!visibilityChecked
                && (blockVisibility.isHidden(userId, otherId) || blockVisibility.isHidden(otherId, userId))) {
            return Optional.of(Denial.BLOCKED);
        }
        UserEntity actor = user != null ? user : userRepository.findById(userId).orElse(null);
        if (actor == null || actor.isMessagingMuted(clock.instant())) {
            return Optional.of(Denial.MESSAGING_MUTED);
        }
        return Optional.empty();
    }

    /** Lève un 403 {@code media-not-allowed} si la politique refuse. */
    public void assertAllowed(ConversationEntity conv, UserEntity user) {
        BidEntity bid = conv.getBidId() == null ? null : bidRepository.findById(conv.getBidId()).orElse(null);
        refuse(check(conv, user.getId(), bid, user));
    }

    /** Lève le même 403 {@code media-not-allowed} si un message vocal n'est pas (encore) permis. */
    public void assertVoiceAllowed(ConversationEntity conv, UserEntity user) {
        BidEntity bid = conv.getBidId() == null ? null : bidRepository.findById(conv.getBidId()).orElse(null);
        refuse(checkVoice(conv, user.getId(), bid, user, false));
    }

    private void refuse(Optional<Denial> denial) {
        if (denial.isPresent()) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, ERROR_CODE, "problem.media-not-allowed", graceDays);
        }
    }

    private static boolean isParticipant(ConversationEntity conv, UUID userId) {
        return userId.equals(conv.participantAId()) || userId.equals(conv.getTravelerId());
    }
}

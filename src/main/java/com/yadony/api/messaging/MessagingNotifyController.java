package com.yadony.api.messaging;

import com.yadony.api.common.supervision.ExchangeOrigin;
import com.yadony.api.common.supervision.ExchangeTrace;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.messaging.dto.NotifyMessageRequest;
import com.yadony.api.messaging.dto.NotifyMessageResponse;
import com.yadony.api.notifications.NotificationDispatcher;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@RestController
@RequestMapping("/internal/messaging")
public class MessagingNotifyController {

    @Value("${yadony.internal.secret:}")
    private String internalSecret;

    private final ConversationRepository conversationRepository;
    private final ConversationService conversationService;
    private final NotificationDispatcher notificationDispatcher;
    private final UserRepository userRepository;

    public MessagingNotifyController(ConversationRepository conversationRepository,
                                      ConversationService conversationService,
                                      NotificationDispatcher notificationDispatcher,
                                      UserRepository userRepository) {
        this.conversationRepository = conversationRepository;
        this.conversationService = conversationService;
        this.notificationDispatcher = notificationDispatcher;
        this.userRepository = userRepository;
    }

    @PostMapping("/notify")
    public ResponseEntity<NotifyMessageResponse> notify(
            @RequestHeader(value = "X-Internal-Secret", required = false) String secret,
            @Valid @RequestBody NotifyMessageRequest request) {

        if (internalSecret == null || internalSecret.isBlank()
                || secret == null
                || !MessageDigest.isEqual(
                        internalSecret.getBytes(StandardCharsets.UTF_8),
                        secret.getBytes(StandardCharsets.UTF_8))) {
            throw new YadonyBusinessException(HttpStatus.UNAUTHORIZED,
                    "invalid-internal-secret", "Unauthorized", "Invalid internal secret");
        }

        var conv = conversationRepository
                .findByFirestoreConversationId(request.conversationId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "conversation-not-found", "problem.conversation-not-found"));

        // Conversation destinataire fermée (changement de destinataire) : plus aucune
        // notification ni crédit de non-lus, l'ancien destinataire n'y a plus accès.
        // Conversation supprimée (purge d'une INQUIRY inactive) : traitée comme fermée. Un message
        // tardif ne doit ni recréer le document Firestore (réparation) ni dater une activité, sans
        // quoi le fil revivrait dans Firestore alors que la ligne, supprimée, n'est plus jamais purgée.
        if (conv.isClosed() || conv.getDeletedAt() != null) {
            return ResponseEntity.ok(new NotifyMessageResponse(null));
        }

        // Répare au passage le document Firestore s'il manque. Les conversations
        // créées pendant que le bean Firestore était nul n'ont que leur
        // sous-collection `messages` : la Cloud Function ne peut alors pas y lire
        // les participants, et l'aperçu du dernier message reste figé côté liste.
        conversationService.ensureFirestoreDocument(conv);

        // Défense en profondeur : le blocage réel de l'écriture d'un message par un
        // expéditeur muté est la règle de sécurité Firestore (moderation/{firebaseUid}),
        // les clients écrivant directement dans Firestore sans passer par ce backend.
        // Ce filet évite seulement de notifier le destinataire si, malgré tout, un
        // message d'un expéditeur muté est arrivé jusqu'ici.
        UserEntity sender = userRepository.findByFirebaseUid(request.senderFirebaseUid()).orElse(null);
        // Page « En direct » : de quel téléphone part le message. Sans compte, c'est la plateforme.
        ExchangeTrace.actor(sender == null ? ExchangeOrigin.SERVER
                : Objects.equals(sender.getId(), conv.getTravelerId())
                        ? ExchangeOrigin.TRAVELER_APP : ExchangeOrigin.SENDER_APP);
        if (sender != null && sender.isMessagingMuted(Instant.now())) {
            return ResponseEntity.ok(new NotifyMessageResponse(null));
        }

        // Preuve de contact du voyageur (signalement « destinataire absent », V301).
        // Best-effort : la notification du message ne doit jamais en dépendre.
        if (sender != null && sender.getId() != null && sender.getId().equals(conv.getTravelerId())) {
            try {
                conversationRepository.markTravelerMessaged(conv.getId(),
                        java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(MessagingNotifyController.class)
                        .warn("markTravelerMessaged a échoué pour la conversation {} : {}", conv.getId(), e.toString());
            }
        }

        // Messagerie avant réservation : le premier message du demandeur rend le fil visible du
        // créateur ; chaque message date la dernière activité. Deux écritures indépendantes et
        // best-effort : la notification du message ne dépend d'aucune des deux.
        if (conv.isInquiry()) {
            java.time.LocalDateTime now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
            if (sender != null && sender.getId() != null && sender.getId().equals(conv.getAskerId())) {
                try {
                    conversationRepository.markInquiryFirstMessage(conv.getId(), now);
                } catch (RuntimeException e) {
                    org.slf4j.LoggerFactory.getLogger(MessagingNotifyController.class)
                            .warn("markInquiryFirstMessage a échoué pour la conversation {} : {}", conv.getId(), e.toString());
                }
            }
            try {
                conversationRepository.markInquiryActivity(conv.getId(), now);
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(MessagingNotifyController.class)
                        .warn("markInquiryActivity a échoué pour la conversation {} : {}", conv.getId(), e.toString());
            }
        }

        String preview = request.messagePreview() != null ? request.messagePreview() : "[Image]";

        // Sourdine (FLUTTER-CM) : seule celle du DESTINATAIRE compte, celle de l'expéditeur
        // ne concerne que les messages qu'il reçoit. Expéditeur inconnu (ou message système) :
        // le dispatcher n'envoie rien de toute façon, false suffit.
        boolean pushMuted = false;
        if (sender != null) {
            UUID recipientId = conv.participantAId().equals(sender.getId())
                    ? conv.getTravelerId() : conv.participantAId();
            pushMuted = conv.isNotificationsMutedBy(recipientId);
        }

        // participantAId() : expéditeur ou destinataire selon le type. Le dispatcher ne fait
        // que choisir « l'autre » participant, et son texte (« Message de … ») est neutre.
        // Le push porte l'id en base, celui de GET /conversations/{id}, comme CALL_MISSED : l'app
        // n'ouvre une conversation que sur un UUID et retombait sur la liste des messages avec
        // l'identifiant Firestore (conv_…).
        String recipientFirebaseUid = notificationDispatcher.sendMessageNotification(
                conv.participantAId(), conv.getTravelerId(),
                request.senderFirebaseUid(), preview, conv.getId().toString(), pushMuted);

        return ResponseEntity.ok(new NotifyMessageResponse(recipientFirebaseUid));
    }
}

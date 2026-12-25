package com.yadony.api.messaging.dto;

import java.time.LocalDateTime;
import java.util.UUID;

public record ConversationResponse(
        UUID id,
        UUID bidId,
        String firestoreConversationId,
        ParticipantDTO otherParticipant,
        String lastMessagePreview,
        LocalDateTime lastMessageAt,
        boolean hasUnread,
        // Trip fields — null until bid+announcement are available
        String tripOrigin,
        String tripDestination,
        String tripDate,
        Double tripWeightKg,
        String bidStatus,
        // True when the other party deleted: current user sees history but cannot send
        boolean readOnly,
        // True when the current user deleted their own copy (restorable via /restore)
        boolean deletedBySelf,
        // "SENDER_TRAVELER" | "RECIPIENT_TRAVELER" (lot 3C). Absent chez un ancien back :
        // l'app retombe sur SENDER_TRAVELER.
        String kind,
        // Rôle de l'appelant dans une conversation RECIPIENT_TRAVELER : "TRAVELER" ou
        // "RECIPIENT" ; null pour SENDER_TRAVELER. Code stable, contrairement au libellé
        // localisé de otherParticipant.role.
        String viewerRole,
        // Appel audio in-app possible maintenant (règle d'éligibilité de calls/). Absent chez
        // un ancien back : l'app masque le bouton.
        boolean callAvailable,
        // Sourdine propre à l'appelant (FLUTTER-CM) : plus de push pour ce fil, non-lus
        // toujours comptés. Jamais exposé à l'autre participant. Absent chez un ancien back :
        // l'app retombe sur false.
        boolean notificationsMuted,
        // Photos permises maintenant (FLUTTER-B4, ConversationMediaPolicy) : bid accepté et
        // payé, jusqu'à livraison + 3 jours. Absent chez un ancien back : l'app retombe sur
        // false (trombone masqué/grisé).
        boolean mediaAllowed,
        // Statut brut du colis (nom de BidStatus : PENDING, ACCEPTED, HANDED_OVER, IN_TRANSIT,
        // ARRIVED, COMPLETED, CANCELLED…), pour le badge d'état de la liste (FLUTTER-EZ).
        // Distinct de bidStatus, code dérivé que l'app utilise pour ses filtres et bandeaux.
        // Null sans bid. Absent chez un ancien back : l'app n'affiche pas de badge.
        String parcelStatus,
        // Retour du colis à l'expéditeur en cours : annulation après remise, délai de retour
        // posé et colis pas encore rendu (même règle que BidModel.isAwaitingReturn côté app).
        // Absent chez un ancien back : l'app retombe sur false.
        boolean returnPending,
        // Livraison du colis (UTC), null tant qu'il n'est pas livré. Absent chez un ancien back.
        LocalDateTime deliveredAt,
        // Date prévue d'effacement des messages et photos (livraison + 3 jours, UTC), null tant
        // que le colis n'est pas livré. Absent chez un ancien back : l'app affiche l'avertissement
        // sans date.
        LocalDateTime messagesPurgeAt,
        // Messages et photos déjà effacés : la conversation est vide et fermée à l'écriture.
        // Absent chez un ancien back : l'app retombe sur false.
        boolean messagesPurged,
        // Mode de transport du trajet (nom de TransportMode : PLANE, CAR, BUS, BOAT…), lu sur
        // l'annonce du bid. Null sans bid ou sans annonce. Absent chez un ancien back : l'app
        // retombe sur le mode avion.
        String tripTransportMode,
        // Annonce visée par une conversation INQUIRY (messagerie avant réservation) ; conservée
        // après promotion en SENDER_TRAVELER. Null pour les autres conversations.
        UUID announcementId,
        // Nombre maximal de messages d'une INQUIRY dont le quota n'est pas levé ; null sinon.
        Integer inquiryMessageLimit,
        // Quota levé (un bid existe) : l'app n'affiche plus le compteur. Faux sinon.
        boolean inquiryQuotaLifted,
        // Messages vocaux permis maintenant (refonte R3) : distinct de mediaAllowed pour un achat en ligne, dont les
        // photos s'ouvrent dès la demande et les vocaux une fois le transport payé. Absent chez un ancien back :
        // l'app retombe sur mediaAllowed.
        boolean voiceAllowed,
        // Nature du colis (nom de ParcelKind : STANDARD, SHOPPING), null sans bid. L'app ouvre la discussion d'un
        // achat en ligne avec sa demande (résumé, prix, décision). Absent chez un ancien back : discussion ordinaire.
        String parcelKind
) {
    /** Forme d'avant les vocaux séparés et la nature du colis : vocaux comme les photos. */
    public ConversationResponse(UUID id, UUID bidId, String firestoreConversationId,
                                ParticipantDTO otherParticipant, String lastMessagePreview,
                                LocalDateTime lastMessageAt, boolean hasUnread, String tripOrigin,
                                String tripDestination, String tripDate, Double tripWeightKg,
                                String bidStatus, boolean readOnly, boolean deletedBySelf,
                                String kind, String viewerRole, boolean callAvailable,
                                boolean notificationsMuted, boolean mediaAllowed,
                                String parcelStatus, boolean returnPending, LocalDateTime deliveredAt,
                                LocalDateTime messagesPurgeAt, boolean messagesPurged,
                                String tripTransportMode, UUID announcementId,
                                Integer inquiryMessageLimit, boolean inquiryQuotaLifted) {
        this(id, bidId, firestoreConversationId, otherParticipant, lastMessagePreview, lastMessageAt,
                hasUnread, tripOrigin, tripDestination, tripDate, tripWeightKg, bidStatus, readOnly,
                deletedBySelf, kind, viewerRole, callAvailable, notificationsMuted, mediaAllowed,
                parcelStatus, returnPending, deliveredAt, messagesPurgeAt, messagesPurged,
                tripTransportMode, announcementId, inquiryMessageLimit, inquiryQuotaLifted,
                mediaAllowed, null);
    }

    /** Copie portant les vocaux permis et la nature du colis, lus sur le bid déjà chargé. */
    public ConversationResponse withParcel(boolean voiceAllowed, String parcelKind) {
        return new ConversationResponse(id, bidId, firestoreConversationId, otherParticipant,
                lastMessagePreview, lastMessageAt, hasUnread, tripOrigin, tripDestination, tripDate,
                tripWeightKg, bidStatus, readOnly, deletedBySelf, kind, viewerRole, callAvailable,
                notificationsMuted, mediaAllowed, parcelStatus, returnPending, deliveredAt,
                messagesPurgeAt, messagesPurged, tripTransportMode, announcementId,
                inquiryMessageLimit, inquiryQuotaLifted, voiceAllowed, parcelKind);
    }

    /** Forme d'avant la messagerie avant réservation : pas d'annonce, pas de quota. */
    public ConversationResponse(UUID id, UUID bidId, String firestoreConversationId,
                                ParticipantDTO otherParticipant, String lastMessagePreview,
                                LocalDateTime lastMessageAt, boolean hasUnread, String tripOrigin,
                                String tripDestination, String tripDate, Double tripWeightKg,
                                String bidStatus, boolean readOnly, boolean deletedBySelf,
                                String kind, String viewerRole, boolean callAvailable,
                                boolean notificationsMuted, boolean mediaAllowed,
                                String parcelStatus, boolean returnPending, LocalDateTime deliveredAt,
                                LocalDateTime messagesPurgeAt, boolean messagesPurged,
                                String tripTransportMode) {
        this(id, bidId, firestoreConversationId, otherParticipant, lastMessagePreview, lastMessageAt,
                hasUnread, tripOrigin, tripDestination, tripDate, tripWeightKg, bidStatus, readOnly,
                deletedBySelf, kind, viewerRole, callAvailable, notificationsMuted, mediaAllowed,
                parcelStatus, returnPending, deliveredAt, messagesPurgeAt, messagesPurged,
                tripTransportMode, null, null, false);
    }

    /** Copie portant l'état de la conversation de questions (annonce, plafond, quota levé). */
    public ConversationResponse withInquiry(UUID announcementId, Integer inquiryMessageLimit,
                                            boolean inquiryQuotaLifted) {
        return new ConversationResponse(id, bidId, firestoreConversationId, otherParticipant,
                lastMessagePreview, lastMessageAt, hasUnread, tripOrigin, tripDestination, tripDate,
                tripWeightKg, bidStatus, readOnly, deletedBySelf, kind, viewerRole, callAvailable,
                notificationsMuted, mediaAllowed, parcelStatus, returnPending, deliveredAt,
                messagesPurgeAt, messagesPurged, tripTransportMode, announcementId,
                inquiryMessageLimit, inquiryQuotaLifted, voiceAllowed, parcelKind);
    }

    /** Forme d'avant le mode du trajet : pas de mode. */
    public ConversationResponse(UUID id, UUID bidId, String firestoreConversationId,
                                ParticipantDTO otherParticipant, String lastMessagePreview,
                                LocalDateTime lastMessageAt, boolean hasUnread, String tripOrigin,
                                String tripDestination, String tripDate, Double tripWeightKg,
                                String bidStatus, boolean readOnly, boolean deletedBySelf,
                                String kind, String viewerRole, boolean callAvailable,
                                boolean notificationsMuted, boolean mediaAllowed,
                                String parcelStatus, boolean returnPending, LocalDateTime deliveredAt,
                                LocalDateTime messagesPurgeAt, boolean messagesPurged) {
        this(id, bidId, firestoreConversationId, otherParticipant, lastMessagePreview, lastMessageAt,
                hasUnread, tripOrigin, tripDestination, tripDate, tripWeightKg, bidStatus, readOnly,
                deletedBySelf, kind, viewerRole, callAvailable, notificationsMuted, mediaAllowed,
                parcelStatus, returnPending, deliveredAt, messagesPurgeAt, messagesPurged, null);
    }

    /** Copie portant le mode de transport du trajet, lu sur l'annonce déjà chargée. */
    public ConversationResponse withTripTransportMode(String tripTransportMode) {
        return new ConversationResponse(id, bidId, firestoreConversationId, otherParticipant,
                lastMessagePreview, lastMessageAt, hasUnread, tripOrigin, tripDestination, tripDate,
                tripWeightKg, bidStatus, readOnly, deletedBySelf, kind, viewerRole, callAvailable,
                notificationsMuted, mediaAllowed, parcelStatus, returnPending, deliveredAt,
                messagesPurgeAt, messagesPurged, tripTransportMode, announcementId,
                inquiryMessageLimit, inquiryQuotaLifted, voiceAllowed, parcelKind);
    }

    /** Forme d'avant la purge des messages après livraison. */
    public ConversationResponse(UUID id, UUID bidId, String firestoreConversationId,
                                ParticipantDTO otherParticipant, String lastMessagePreview,
                                LocalDateTime lastMessageAt, boolean hasUnread, String tripOrigin,
                                String tripDestination, String tripDate, Double tripWeightKg,
                                String bidStatus, boolean readOnly, boolean deletedBySelf,
                                String kind, String viewerRole, boolean callAvailable,
                                boolean notificationsMuted, boolean mediaAllowed,
                                String parcelStatus, boolean returnPending) {
        this(id, bidId, firestoreConversationId, otherParticipant, lastMessagePreview, lastMessageAt,
                hasUnread, tripOrigin, tripDestination, tripDate, tripWeightKg, bidStatus, readOnly,
                deletedBySelf, kind, viewerRole, callAvailable, notificationsMuted, mediaAllowed,
                parcelStatus, returnPending, null, null, false);
    }

    /** Copie portant l'échéance de purge des messages (3 jours après la livraison). */
    public ConversationResponse withMessageRetention(LocalDateTime deliveredAt, LocalDateTime messagesPurgeAt,
                                                     boolean messagesPurged) {
        return new ConversationResponse(id, bidId, firestoreConversationId, otherParticipant,
                lastMessagePreview, lastMessageAt, hasUnread, tripOrigin, tripDestination, tripDate,
                tripWeightKg, bidStatus, readOnly, deletedBySelf, kind, viewerRole, callAvailable,
                notificationsMuted, mediaAllowed, parcelStatus, returnPending, deliveredAt,
                messagesPurgeAt, messagesPurged, tripTransportMode, announcementId,
                inquiryMessageLimit, inquiryQuotaLifted, voiceAllowed, parcelKind);
    }

    /** Forme d'avant le statut du colis (FLUTTER-EZ) : pas de statut, pas de retour. */
    public ConversationResponse(UUID id, UUID bidId, String firestoreConversationId,
                                ParticipantDTO otherParticipant, String lastMessagePreview,
                                LocalDateTime lastMessageAt, boolean hasUnread, String tripOrigin,
                                String tripDestination, String tripDate, Double tripWeightKg,
                                String bidStatus, boolean readOnly, boolean deletedBySelf,
                                String kind, String viewerRole, boolean callAvailable,
                                boolean notificationsMuted, boolean mediaAllowed) {
        this(id, bidId, firestoreConversationId, otherParticipant, lastMessagePreview, lastMessageAt,
                hasUnread, tripOrigin, tripDestination, tripDate, tripWeightKg, bidStatus, readOnly,
                deletedBySelf, kind, viewerRole, callAvailable, notificationsMuted, mediaAllowed,
                null, false);
    }

    /** Copie portant l'état du colis (FLUTTER-EZ), lu sur le bid déjà chargé. */
    public ConversationResponse withParcelState(String parcelStatus, boolean returnPending) {
        return new ConversationResponse(id, bidId, firestoreConversationId, otherParticipant,
                lastMessagePreview, lastMessageAt, hasUnread, tripOrigin, tripDestination, tripDate,
                tripWeightKg, bidStatus, readOnly, deletedBySelf, kind, viewerRole, callAvailable,
                notificationsMuted, mediaAllowed, parcelStatus, returnPending, deliveredAt,
                messagesPurgeAt, messagesPurged, tripTransportMode, announcementId,
                inquiryMessageLimit, inquiryQuotaLifted, voiceAllowed, parcelKind);
    }

    /** Forme d'avant les photos (FLUTTER-B4) : photos non permises. */
    public ConversationResponse(UUID id, UUID bidId, String firestoreConversationId,
                                ParticipantDTO otherParticipant, String lastMessagePreview,
                                LocalDateTime lastMessageAt, boolean hasUnread, String tripOrigin,
                                String tripDestination, String tripDate, Double tripWeightKg,
                                String bidStatus, boolean readOnly, boolean deletedBySelf,
                                String kind, String viewerRole, boolean callAvailable,
                                boolean notificationsMuted) {
        this(id, bidId, firestoreConversationId, otherParticipant, lastMessagePreview, lastMessageAt,
                hasUnread, tripOrigin, tripDestination, tripDate, tripWeightKg, bidStatus, readOnly,
                deletedBySelf, kind, viewerRole, callAvailable, notificationsMuted, false);
    }

    /** Forme d'avant la sourdine (FLUTTER-CM) : non mise en sourdine. */
    public ConversationResponse(UUID id, UUID bidId, String firestoreConversationId,
                                ParticipantDTO otherParticipant, String lastMessagePreview,
                                LocalDateTime lastMessageAt, boolean hasUnread, String tripOrigin,
                                String tripDestination, String tripDate, Double tripWeightKg,
                                String bidStatus, boolean readOnly, boolean deletedBySelf,
                                String kind, String viewerRole, boolean callAvailable) {
        this(id, bidId, firestoreConversationId, otherParticipant, lastMessagePreview, lastMessageAt,
                hasUnread, tripOrigin, tripDestination, tripDate, tripWeightKg, bidStatus, readOnly,
                deletedBySelf, kind, viewerRole, callAvailable, false);
    }

    public ConversationResponse(UUID id, UUID bidId, String firestoreConversationId,
                                ParticipantDTO otherParticipant, String lastMessagePreview,
                                LocalDateTime lastMessageAt, boolean hasUnread, String tripOrigin,
                                String tripDestination, String tripDate, Double tripWeightKg,
                                String bidStatus, boolean readOnly, boolean deletedBySelf,
                                String kind, String viewerRole) {
        this(id, bidId, firestoreConversationId, otherParticipant, lastMessagePreview, lastMessageAt,
                hasUnread, tripOrigin, tripDestination, tripDate, tripWeightKg, bidStatus, readOnly,
                deletedBySelf, kind, viewerRole, false);
    }

    /** Conversation expéditeur ↔ voyageur : forme d'avant le lot 3C. */
    public ConversationResponse(UUID id, UUID bidId, String firestoreConversationId,
                                ParticipantDTO otherParticipant, String lastMessagePreview,
                                LocalDateTime lastMessageAt, boolean hasUnread, String tripOrigin,
                                String tripDestination, String tripDate, Double tripWeightKg,
                                String bidStatus, boolean readOnly, boolean deletedBySelf) {
        this(id, bidId, firestoreConversationId, otherParticipant, lastMessagePreview, lastMessageAt,
                hasUnread, tripOrigin, tripDestination, tripDate, tripWeightKg, bidStatus, readOnly,
                deletedBySelf, "SENDER_TRAVELER", null);
    }
}

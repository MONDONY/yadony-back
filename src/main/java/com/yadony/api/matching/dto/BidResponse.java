package com.yadony.api.matching.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.UUID;

public record BidResponse(
        UUID id,
        UUID announcementId,
        UUID senderId,
        String senderName,
        /**
         * Le numéro de l'expéditeur est joignable : le client peut afficher le bouton
         * d'appel. Le numéro lui-même s'obtient via {@code GET /bids/{id}/contact}, au
         * moment du tap — il ne voyage pas dans les réponses de liste.
         */
        boolean senderPhoneAvailable,
        Integer senderTotalShipments,
        boolean senderKycVerified,
        boolean senderIsProAccount,
        /** Déprécié : apps antérieures à GP Pro, à retirer. Toujours {@code false}. */
        boolean senderKiloPro,
        boolean senderGpPro,
        BigDecimal weightKg,
        String description,
        String contentCategory,
        String recipientName,
        String recipientPhone,
        String status,
        String rejectionReason,
        String handoverLocation,
        LocalDateTime handoverDeadline,
        boolean voyageurConfirmed,
        LocalDateTime disclaimerSignedAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        String departureCity,
        String arrivalCity,
        LocalDate departureDate,
        LocalTime departureTime,
        LocalTime arrivalTime,
        /** Date d'arrivée du trajet si différente du départ ; null = même jour. */
        java.time.LocalDate arrivalDate,
        BigDecimal pricePerKg,
        /** Tarif/kg BRUT affiché à l'expéditeur (net + commission). L'expéditeur
         * ne reçoit jamais le tarif net {@code pricePerKg}. */
        BigDecimal pricePerKgSenderEur,
        com.yadony.api.matching.TransportMode transportMode,
        String trackingNumber,
        String trackingToken,
        String confirmationCode,
        boolean confirmationCodePublicEnabled,
        UUID travelerId,
        String travelerName,
        /** Idem {@code senderPhoneAvailable}, côté voyageur. */
        boolean travelerPhoneAvailable,
        boolean travelerKycVerified,
        boolean travelerIsProAccount,
        /** Déprécié : apps antérieures à GP Pro, à retirer. Toujours {@code false}. */
        boolean travelerKiloPro,
        boolean travelerGpPro,
        Integer travelerTotalTrips,
        java.math.BigDecimal travelerAverageRating,
        boolean senderHasRated,
        boolean travelerHasRated,
        Integer confirmationCodeRefreshCount,
        LocalDateTime confirmationCodeRefreshWindowStart,
        String cancellationNoShowStatus,
        java.time.OffsetDateTime contestationDeadline,
        String deliveryNoShowStatus,
        java.time.OffsetDateTime deliveryNoShowContestationDeadline,
        Boolean deliveryNoShowReportedByTraveler,
        String paymentMethod,
        com.yadony.api.matching.BidPricingMode pricingMode,
        BigDecimal totalNetAmountEur,
        BigDecimal totalSenderAmountEur,
        java.time.OffsetDateTime departureAt,
        String returnCode,
        java.time.LocalDateTime returnDeadline,
        java.time.LocalDateTime returnedAt,
        String senderAvatarUrl,
        String travelerAvatarUrl,
        java.util.List<com.yadony.api.matching.dto.BidPhotoResponse> photos,
        /** ID de la {@code CancellationEntity} ouvrant droit au rematch (trajet annulé,
         * transport annulé/refusé par le voyageur, retrait après report ou annulation après
         * remise) — distinct des cancellations no-show, qui n'ouvrent pas droit au rematch.
         * Null si le bid n'a pas été affecté par une cancellation rematch. */
        UUID tripCancellationId,
        /** {@code rematchStatus} de cette cancellation ("NONE" / "SUGGESTED") — permet au
         * front d'afficher le CTA « Voir les trajets alternatifs ». Null si pas de
         * cancellation ouvrant droit au rematch pour ce bid. */
        String tripCancellationRematchStatus,
        String currency,
        String arrivalInstructions,
        /** Dernier report du trajet (vol annulé, voyage repoussé) et la réponse attendue de
         * l'expéditeur. Null si le trajet n'a jamais été reporté. */
        TripRescheduleInfo reschedule,
        /** Réponse du destinataire dont le compte est rattaché au colis : PENDING,
         * CONFIRMED ou DECLINED. L'expéditeur la reçoit toujours ; le voyageur ne reçoit
         * que CONFIRMED (null sinon) : un refus lui est signalé par
         * {@code recipientDeclined}. */
        String recipientAppStatus,
        /** Vue voyageur : le destinataire a masqué son numéro ({@code recipientPhone} est
         * alors null) et se joint par la messagerie de l'app. Toujours false pour
         * l'expéditeur. */
        boolean recipientPhoneHidden,
        /** Lieu de remise du colis au voyageur (adresse de départ du trajet), avec
         * ses coordonnées pour l'ouvrir dans l'app de cartes. Null si le trajet est
         * introuvable. */
        AddressDto handoverAddress,
        /** Lieu où le destinataire récupère le colis à l'arrivée (adresse d'arrivée
         * du trajet). Même visibilité que {@code arrivalInstructions} : null pour une
         * demande sortie de la course. */
        AddressDto deliveryAddress,
        /** Vue voyageur : le destinataire a refusé le colis ou s'en est retiré (lien
         * DECLINED). {@code recipientName} et {@code recipientPhone} sont alors null ; le
         * voyageur peut demander à l'expéditeur d'en désigner un autre
         * ({@code POST /bids/{id}/recipient/replacement-request}). Toujours false pour
         * l'expéditeur, qui lit {@code recipientAppStatus}. */
        boolean recipientDeclined,
        /** Dernière demande de remplacement faite par le voyageur depuis le refus courant
         * (UTC), null sinon. Une nouvelle demande est possible 12 h après. Servie à
         * l'expéditeur et au voyageur tant que le lien est DECLINED. */
        java.time.OffsetDateTime recipientReplacementRequestedAt,
        /** Expéditeur et voyageur peuvent encore se joindre directement (bouton téléphone de
         * la fiche colis) : même règle que l'appel in-app — de l'acceptation à l'arrivée, puis
         * {@code yadony.calls.delivery-grace-days} jours après la livraison confirmée
         * ({@link com.yadony.api.matching.ContactWindow}). Identique pour les deux parties. Ne
         * dit rien du numéro : sa révélation garde sa propre règle ({@code *PhoneAvailable}). */
        boolean contactWindowOpen,
        /** Colis chez le voyageur (HANDED_OVER, IN_TRANSIT, ARRIVED) dont le code de retrait
         * a été effacé (trop d'essais faux) ou a expiré. Servi aux deux parties, le code
         * lui-même restant réservé à l'expéditeur : l'expéditeur le régénère
         * ({@code POST /tracking/{bidId}/refresh-code}), le voyageur le lui demande
         * ({@code POST /tracking/{bidId}/request-code}, FLUTTER-G2). */
        boolean pickupCodeRenewalNeeded,
        /** Supplément de prix demandé par le voyageur à la remise : l'actif, sinon le dernier clos
         * (encart « refusé / expiré »), null sans demande. L'expéditeur n'en voit que le brut. */
        BidSupplementResponse supplement,
        /** L'appelant (voyageur du trajet) peut demander un supplément maintenant : interrupteur
         * allumé, colis accepté ou remis avant le départ, aucune demande active, plafond non
         * atteint, rail du colis pris en charge. SEULE source du bouton côté app. */
        boolean supplementRequestAllowed,
        /** {@link #totalSenderAmountEur} plus le brut d'un supplément payé (PAID, PAYOUT_PENDING,
         * PAID_OUT), null sans supplément payé. Devise du colis. */
        java.math.BigDecimal totalSenderAmountWithSupplementEur,
        /** {@link #totalNetAmountEur} plus le net de ce même supplément, null sans supplément payé
         * et TOUJOURS null pour l'expéditeur (même règle que {@code totalNetAmountEur}). */
        java.math.BigDecimal totalNetAmountWithSupplementEur,
        /** Modifications du colis accepté (kilos ou articles ajoutés par l'expéditeur) : les acquises, puis la
         * dernière non acquise si elle est ouverte ou close depuis moins de 7 jours. Vide sans modification.
         * L'expéditeur n'en voit que le brut ; le voyageur ne voit pas une demande dont le montant carte n'est pas
         * encore bloqué. */
        java.util.List<BidAmendmentResponse> amendments,
        /** L'appelant (expéditeur du colis) peut demander une modification maintenant : interrupteur allumé, colis
         * accepté, aucune transaction ouverte, plafond non atteint, fenêtre ouverte, un moyen de paiement possible.
         * Toujours false pour le voyageur. SEULE source de l'encart côté app. */
        boolean amendmentAllowed,
        /** {@link #weightKg} plus les kilos des modifications acquises ({@code weightKg} reste celui du colis
         * initial). */
        java.math.BigDecimal totalWeightKg,
        /** Argent du colis transaction par transaction et par destination, calculé par le serveur. Null (absent
         * du JSON) sans modification acquise ni ouverte : l'app garde alors ses cartes actuelles. */
        BidMoneyBreakdown moneyBreakdown,
        /** Suivi approximatif du voyageur (ville proche, avancement, historique de la fenêtre de CE colis).
         * Servi à l'expéditeur seul, sur le détail d'un colis pris en charge ; absent sinon. Aucune coordonnée. */
        com.yadony.api.tracking.dto.TravelerTrackingView travelerTracking,
        /** Taille du colis (S, M, L, XL) ; null = non indiquée (réservation d'avant ou sans taille).
         * Toujours sérialisée (null explicite), champ ajouté : les anciennes apps l'ignorent. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        String itemSize,
        /** Dernier retard annoncé par le voyageur (nouvelle fourchette d'arrivée estimée, motif, message) ; null
         * si le trajet n'en a jamais annoncé. Toujours sérialisé (null explicite), champ ajouté. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        TripDelayInfo latestTripDelay,
        /** Fin de la fourchette d'arrivée estimée du trajet ({@code arrivalDate} = début), bateau seulement ;
         * null sinon. Toujours sérialisé (null explicite), champ ajouté : les anciennes apps l'ignorent. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        java.time.LocalDate arrivalDateMax,
        /** Moment où l'argent part vers le transporteur : {@code DELIVERY} (livraison confirmée) ou {@code DEPOSIT}
         * (dépôt du colis chez le transporteur). Figé à l'acceptation, jamais recalculé ; {@code DELIVERY} tant que le
         * colis n'est pas accepté. Servi aux deux parties. Toujours sérialisé, champ ajouté : les anciennes apps
         * l'ignorent, une valeur absente ou inconnue se lit {@code DELIVERY}. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        String payoutTrigger,
        /** Volume réservé du colis en m³ (3 décimales), calculé par le serveur depuis les dimensions à la
         * réservation d'un trajet vendu au m³ ; null pour tout autre colis. Servi aux deux parties. Toujours
         * sérialisé (null explicite), champ ajouté : les anciennes apps l'ignorent. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        java.math.BigDecimal volumeM3,
        /** Heure (UTC) du dépôt du colis chez le transporteur, c'est-à-dire de l'étape {@code DEPART} enregistrée par
         * le serveur ; null tant que le colis n'est pas déposé. Pour un colis {@code DEPOSIT}, c'est le moment où le
         * versement au transporteur est lancé. Servi aux deux parties. Toujours sérialisé (null explicite), champ
         * ajouté : les anciennes apps l'ignorent. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        java.time.OffsetDateTime depositedAt,
        /** Vue expéditeur : le destinataire est un compte Yadony désigné par identifiant (colis avec
         * {@code recipientUserId}), quel que soit l'état du lien. Toujours false pour le voyageur. Toujours
         * sérialisé, champ ajouté : les anciennes apps l'ignorent. */
        boolean recipientDesignatedByUsername,
        /** Vue expéditeur : identifiant ACTUEL du compte désigné, tant que le destinataire n'a pas confirmé (lien
         * absent, PENDING ou DECLINED) ; null une fois le lien CONFIRMED, pour un colis par numéro, un compte
         * supprimé, et toujours null pour le voyageur. Toujours sérialisé (null explicite), champ ajouté. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        String recipientUsername,
        /** L'expéditeur est son propre destinataire : compte désigné = expéditeur, ou même numéro. Le nom seul ne
         * compte jamais. Toujours sérialisé, champ ajouté : absent chez un ancien back, l'app le lit {@code false}. */
        boolean recipientIsSender,
        /** Fiche colis, rubrique Lieux : magasin de départ du trajet (nom, adresse, horaires, ouvert ou fermé). Son
         * téléphone ({@code phoneE164}) n'est servi qu'à l'expéditeur du colis ; nul pour tout autre lecteur. Absent
         * sans magasin, dans les listes, ou drapeau {@code yadony.company.stores.enabled} éteint. */
        com.yadony.api.company.dto.StoreView departureStore,
        /** Magasin d'arrivée du trajet, mêmes règles que {@code departureStore} et même visibilité que
         * {@code deliveryAddress}. */
        com.yadony.api.company.dto.StoreView arrivalStore,
        /** Déclarations de remise et de livraison du colis : en cours ou contestées, puis closes depuis moins de 7
         * jours, plus récentes d'abord. Servies à l'expéditeur et au voyageur du colis, sur sa fiche ({@code GET
         * /bids/{id}} et réponse d'une action sur ce colis) : liste vide sans déclaration ou interrupteur éteint. Absent
         * des listes de colis (une lecture de plus par colis) et pour tout autre lecteur. Champ ajouté : les anciennes
         * apps l'ignorent. */
        java.util.List<BidDeclarationResponse> declarations,
        /** Valeur estimée du colis saisie par l'expéditeur, dans la devise {@code parcelValueCurrency} (celle du
         * trajet pour une réservation directe, celle de la demande d'envoi pour un colis issu d'une demande) ; null pour une réservation d'avant ou d'une ancienne app. Servie aux deux parties : le voyageur
         * sait ce qu'il accepte de porter. Toujours sérialisée (null explicite), champ ajouté. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        java.math.BigDecimal parcelValue,
        /** Devise de {@code parcelValue} ; null sans valeur. Toujours sérialisée (null explicite), champ ajouté. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        String parcelValueCurrency,
        /** Équivalent euros enregistré strictement supérieur à 500 €
         * ({@link com.yadony.api.common.customs.CustomsValuePolicy#THRESHOLD_EUR}) : l'expéditeur a signé le risque
         * de saisie douanière (pastille « Colis > 500 € »). false sans valeur. Champ ajouté : absent chez un ancien
         * back, l'app le lit {@code false}. */
        boolean highValueParcel,
        /** Nature du colis : {@code STANDARD} (remis au voyageur par l'expéditeur) ou {@code SHOPPING} (achat en ligne
         * livré chez le voyageur). Toujours servie, champ ajouté : une ancienne app l'ignore et lit un colis ordinaire. */
        String parcelKind,
        /** Fiche du colis achat en ligne (marchand, accord, commandes, réception) ; absente d'un colis ordinaire.
         * L'adresse de réception, le nom sur le colis et le téléphone du voyageur n'y figurent que selon
         * {@link ShoppingView} : voyageur du trajet, ou expéditeur d'un colis accepté (ACCEPTED à ARRIVED). Pour un
         * colis achat en ligne, {@code handoverLocation} et {@code handoverAddress} sont toujours absents. */
        ShoppingView shopping
) {}

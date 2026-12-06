package com.yadony.api.tracking.declaration.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Une confirmation ou une question en attente de l'appelant : un {@code kind} correspond à un seul écran de l'app
 * (voir {@code PendingConfirmationsService}). Dates en UTC.
 *
 * <p>Les champs après {@code snoozedUntil} portent ce que l'écran du {@code kind} affiche, pour que l'app n'ait pas à
 * lire la fiche de chaque colis. Chacun n'est servi qu'aux {@code kind} dont l'écran le montre (maquettes du 30/11),
 * et absent du JSON sinon ou sans valeur : un client doit tous les traiter comme facultatifs.
 *
 * @param declarationPhotoUrl  photo de la déclaration, URL présignée de courte durée ; vide sans photo
 * @param parcelSummary        contenu et poids, par exemple « Vêtements &amp; tissus · 5 kg »
 * @param snoozedUntil         question ({@code ASK_*}) reportée par « Pas encore » : l'app ne rouvre pas la fenêtre
 *                             avant cette heure, celle de la prochaine relance. Indication seulement : la ligne reste
 *                             listée, le serveur relance comme avant. Vide (absent du JSON) sans report en cours.
 * @param handoverDeadline     {@code ASK_SENDER_HANDOVER} (écran 1) : date limite de dépôt du colis (UTC), celle de la
 *                             fiche du colis ({@code BidResponse.handoverDeadline}) et des relances
 * @param arrivalCity          {@code ASK_TRAVELER_DELIVERY} (écran 6) : ville d'arrivée du trajet
 * @param arrivalDate          {@code ASK_TRAVELER_DELIVERY} (écran 6) : jour d'arrivée du trajet, fin de la fourchette
 *                             d'un bateau, sinon jour d'arrivée, sinon jour du départ (même règle que la question
 *                             « Avez-vous livré ? »)
 * @param recipientName        livraison (écrans 6, 7 et 8) : destinataire en « Prénom N. ». Au voyageur, absent quand
 *                             le destinataire a refusé le colis ou s'en est retiré (même règle que la fiche du colis)
 * @param deliveryPlace        {@code ASK_TRAVELER_DELIVERY} et {@code CONFIRM_DELIVERY} (écrans 6 et 7) : point de
 *                             livraison du trajet, libellé déjà montré aux deux parties sur la fiche du colis
 *                             ({@code BidResponse.deliveryAddress.label}) ; jamais une adresse du destinataire
 * @param weightKg             {@code CONFIRM_HANDOVER} (écrans 2a et 3b) : poids du colis, pour le total et la ligne
 *                             « Poids »
 * @param contentCategory      {@code CONFIRM_HANDOVER} (écran 3b) : contenu déclaré, valeur de
 *                             {@code BidResponse.contentCategory}
 * @param counterpartAvatarUrl {@code CONFIRM_HANDOVER} (écrans 2, 2a et 3b) : photo de profil de l'expéditeur, URL
 *                             comme sur la fiche du colis ({@code BidResponse.senderAvatarUrl})
 * @param paymentMethod        tous les {@code kind} : mode de paiement du colis, valeur de
 *                             {@code BidResponse.paymentMethod} ({@code STRIPE}, {@code CASH}, {@code MOBILE_MONEY}…),
 *                             pour que l'app adapte ses textes (un colis payé en espèces n'a pas de « paiement versé
 *                             au voyageur » : recette du 01/12, D-4). Absent du JSON quand il est inconnu
 * @param externalParcelId     {@code ASK_EXTERNAL_DELIVERY} : colis hors Yadony dont l'équipe du trajet (créateur et
 *                             porteur) doit dire s'il est livré ({@code POST /external-parcels/{id}/delivery-answer}).
 *                             Pour ce {@code kind}, {@code declarationId} et {@code bidId} sont nuls,
 *                             {@code counterpartName} est l'expéditeur en « Prénom N. », {@code recipientName} le
 *                             destinataire, et {@code declaredAt} est vide. Absent du JSON pour les autres
 */
public record PendingConfirmationDto(UUID declarationId, String kind, UUID bidId, UUID announcementId,
                                     String tripLabel, String counterpartName, String counterpartInitials,
                                     String parcelSummary, String trackingNumber, LocalDateTime declaredAt,
                                     LocalDateTime autoConfirmAt, String declarationPhotoUrl,
                                     LocalDateTime snoozedUntil,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) LocalDateTime handoverDeadline,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) String arrivalCity,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) LocalDate arrivalDate,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) String recipientName,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) String deliveryPlace,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal weightKg,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) String contentCategory,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) String counterpartAvatarUrl,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) String paymentMethod,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) UUID externalParcelId) {
}

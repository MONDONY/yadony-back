package com.yadony.api.admin.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Achat en ligne d'un colis, pour le support : ce que les deux parties voient, sans leur demander de captures.
 *
 * <p>L'adresse du voyageur, les captures de boutique (elles montrent son nom et son adresse) et le lien de suivi (la page
 * du transporteur montre souvent sa ville ou son nom) ne partent qu'avec {@code USER_VIEW} ; sans lui, la fiche dit
 * seulement qu'ils existent.
 *
 * @param state                état de la fiche ({@code ShoppingParcelState})
 * @param expectedDeliveryDate livraison attendue chez le voyageur
 * @param consentAt            accord de réception du voyageur
 * @param addressRevealedAt    première lecture de l'adresse par l'expéditeur
 * @param cartUrl              lien du panier joint à la demande
 * @param reception            null tant que le voyageur n'a rien déclaré
 * @param deferral             null si le colis n'est jamais resté à quai
 * @param stray                carton arrivé alors que le colis ne partira plus, null sinon
 */
public record AdminBidShoppingResponse(
        String state,
        String merchantName,
        String merchantCode,
        LocalDate expectedDeliveryDate,
        LocalDateTime consentAt,
        AddressStatus addressStatus,
        Address address,
        LocalDateTime addressRevealedAt,
        String cartUrl,
        Capture cartCapture,
        List<Item> items,
        List<Order> orders,
        Reception reception,
        Deferral deferral,
        Stray stray
) {

    /** {@code ERASED} : accord donné, puis adresse effacée avec le compte du voyageur. */
    public enum AddressStatus { NOT_GIVEN, MASKED, VISIBLE, ERASED }

    public record Address(String label, String street, String extra, String postalCode, String city, String country,
                          String recipientName, String phone) {

        @Override
        public String toString() {
            return "Address[masquée]";
        }
    }

    /** {@code NONE} : jamais jointe ; {@code PURGED} : effacée après la durée de conservation. */
    public enum CaptureStatus { NONE, MASKED, AVAILABLE, PURGED }

    /** Capture d'écran d'une boutique ; {@code url} signée, servie seulement si {@code AVAILABLE}. */
    public record Capture(CaptureStatus status, String url) {

        /** L'URL signée ouvre le fichier à qui la lit : jamais dans un journal. */
        @Override
        public String toString() {
            return "Capture[" + status + "]";
        }
    }

    public record Item(UUID id, String name, int quantity, String options, BigDecimal priceAmount, String priceCurrency,
                       String productUrl, String imageUrl) {

        @Override
        public String toString() {
            return "Item[" + id + "]";
        }
    }

    /**
     * {@code orderNumber} : null tant que l'expéditeur ne l'a pas donné. {@code trackingMasked} : un lien de suivi existe,
     * réservé à {@code USER_VIEW}.
     */
    public record Order(UUID id, String orderNumber, BigDecimal amount, String currency, LocalDateTime orderedAt,
                        LocalDate expectedDeliveryDate, String trackingUrl, boolean trackingMasked, Capture capture) {

        @Override
        public String toString() {
            return "Order[" + id + "]";
        }
    }

    /** {@code conform} : null tant que rien n'est tranché. {@code photosPurged} : les photos ont existé. */
    public record Reception(LocalDateTime receivedAt, BigDecimal weightKg, Boolean conform, String problemReason,
                            String problemComment, List<String> photoUrls, boolean photosPurged) {

        @Override
        public String toString() {
            return "Reception[" + receivedAt + ", " + problemReason + "]";
        }
    }

    /**
     * {@code deferredAt} : null une fois le colis ajouté à un autre voyage. {@code waitChosenAt} : l'expéditeur a choisi
     * d'attendre le prochain voyage.
     */
    public record Deferral(LocalDateTime deferredAt, int count, LocalDateTime waitChosenAt) {
    }

    public record Stray(LocalDateTime arrivedAt, String comment, List<String> photoUrls, boolean photosPurged) {

        @Override
        public String toString() {
            return "Stray[" + arrivedAt + "]";
        }
    }
}

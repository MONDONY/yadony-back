package com.yadony.api.matching.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Fiche d'un colis achat en ligne telle que la lit un participant ({@code BidResponse#shopping}). Ce que voit chaque
 * partie est décidé côté serveur : l'adresse de réception et le nom écrit sur le colis ne parviennent à l'expéditeur
 * qu'une fois le colis accepté ({@code ACCEPTED} à {@code ARRIVED}), et seulement à la lecture du colis (jamais dans une
 * liste). Le téléphone du voyageur n'y figure jamais : il ne sort que par {@code GET /bids/{id}/contact} (audité, réglage
 * « masquer mon numéro » respecté).
 *
 * @param state            étape de la fiche ({@code shopping_parcels.state}) ; {@code CLOSED} une fois le colis terminé
 * @param merchantCode     code du marchand dans le catalogue, null en saisie libre
 * @param consentGiven     le voyageur a donné son adresse de réception et son accord
 * @param receptionAddress adresse de réception chez le voyageur ; null pour l'expéditeur avant l'accord, après la fin du
 *                         colis ou dans une liste, et pour tout lecteur qui n'est pas partie au colis
 * @param orders           commandes passées chez le marchand ; vide pour un lecteur qui n'est pas partie au colis
 * @param reception        réception du colis par le voyageur, null tant qu'il n'a rien déclaré
 * @param deferredAt       moment où le colis a été reporté, null sinon
 * @param strayArrivalAt   moment où le carton resté ou arrivé chez le voyageur a été signalé (colis annulé ou refusé),
 *                         null sinon, et toujours null pour un lecteur qui n'est pas partie au colis
 * @param strayDeclarable  le voyageur du trajet peut déclarer « Je l'ai reçu » sur ce carton (même règle que
 *                         {@code POST /bids/{id}/shopping/stray-arrival}) ; toujours faux pour tout autre lecteur
 * @param cartUrl          lien du panier chez le marchand, joint à la demande ; servi au voyageur et à l'expéditeur dès
 *                         la demande, null pour tout autre lecteur ou sans lien
 * @param cartCaptureUrl   URL signée (1 h) de la capture du panier ; mêmes lecteurs, null sans capture ou une fois
 *                         purgée
 * @param items            articles de la sélection joints à la demande, dans leur ordre : servis aux deux parties à tout
 *                         statut, dans une liste comme au détail (aucune donnée personnelle) ; vide sans article et pour
 *                         tout autre lecteur
 * @param purchaser        qui passe la commande chez le marchand ({@code SENDER}, seul mode construit) ; servi à tout
 *                         lecteur (aucune donnée personnelle)
 * @param orderBefore      dernier jour pour commander, ce jour compris ; servi à l'expéditeur à la lecture d'un colis
 *                         isolé, null sinon (lot 4)
 * @param nextTrip         achat accepté resté à quai (lot 5) : choix de l'expéditeur et date du prochain voyage possible ;
 *                         servi aux deux parties, null dès que le colis n'est plus reporté
 */
public record ShoppingView(
        String state,
        String merchantCode,
        String merchantName,
        LocalDate expectedDeliveryDate,
        boolean consentGiven,
        ReceptionAddress receptionAddress,
        List<OrderView> orders,
        ReceptionView reception,
        LocalDateTime deferredAt,
        LocalDateTime strayArrivalAt,
        boolean strayDeclarable,
        String cartUrl,
        String cartCaptureUrl,
        List<ItemView> items,
        String purchaser,
        LocalDate orderBefore,
        NextTripView nextTrip
) {

    /** Arité d'avant {@code nextTrip} (lot 5). */
    public ShoppingView(String state, String merchantCode, String merchantName, LocalDate expectedDeliveryDate,
                        boolean consentGiven, ReceptionAddress receptionAddress, List<OrderView> orders,
                        ReceptionView reception, LocalDateTime deferredAt, LocalDateTime strayArrivalAt,
                        boolean strayDeclarable, String cartUrl, String cartCaptureUrl, List<ItemView> items,
                        String purchaser, LocalDate orderBefore) {
        this(state, merchantCode, merchantName, expectedDeliveryDate, consentGiven, receptionAddress, orders, reception,
                deferredAt, strayArrivalAt, strayDeclarable, cartUrl, cartCaptureUrl, items, purchaser, orderBefore,
                null);
    }

    /** Arité d'avant {@code orderBefore} (lot 4). */
    public ShoppingView(String state, String merchantCode, String merchantName, LocalDate expectedDeliveryDate,
                        boolean consentGiven, ReceptionAddress receptionAddress, List<OrderView> orders,
                        ReceptionView reception, LocalDateTime deferredAt, LocalDateTime strayArrivalAt,
                        boolean strayDeclarable, String cartUrl, String cartCaptureUrl, List<ItemView> items,
                        String purchaser) {
        this(state, merchantCode, merchantName, expectedDeliveryDate, consentGiven, receptionAddress, orders, reception,
                deferredAt, strayArrivalAt, strayDeclarable, cartUrl, cartCaptureUrl, items, purchaser, null);
    }

    /** La même fiche avec son dernier jour pour commander. */
    public ShoppingView withOrderBefore(LocalDate day) {
        return new ShoppingView(state, merchantCode, merchantName, expectedDeliveryDate, consentGiven, receptionAddress,
                orders, reception, deferredAt, strayArrivalAt, strayDeclarable, cartUrl, cartCaptureUrl, items,
                purchaser, day, nextTrip);
    }

    /** La même fiche avec son prochain voyage. */
    public ShoppingView withNextTrip(NextTripView next) {
        return new ShoppingView(state, merchantCode, merchantName, expectedDeliveryDate, consentGiven, receptionAddress,
                orders, reception, deferredAt, strayArrivalAt, strayDeclarable, cartUrl, cartCaptureUrl, items,
                purchaser, orderBefore, next);
    }

    /** Arité d'avant {@code purchaser} (lot 3) : l'expéditeur commande. */
    public ShoppingView(String state, String merchantCode, String merchantName, LocalDate expectedDeliveryDate,
                        boolean consentGiven, ReceptionAddress receptionAddress, List<OrderView> orders,
                        ReceptionView reception, LocalDateTime deferredAt, LocalDateTime strayArrivalAt,
                        boolean strayDeclarable, String cartUrl, String cartCaptureUrl, List<ItemView> items) {
        this(state, merchantCode, merchantName, expectedDeliveryDate, consentGiven, receptionAddress, orders, reception,
                deferredAt, strayArrivalAt, strayDeclarable, cartUrl, cartCaptureUrl, items, "SENDER", null);
    }

    /**
     * Achat resté à quai. {@code waitChosenAt} : moment où l'expéditeur a choisi d'attendre, null tant qu'il n'a rien
     * choisi. {@code departureDate} : prochain voyage publié du même voyageur vers la même ville où le colis tient, null
     * si aucun, et toujours null dans une liste.
     */
    public record NextTripView(LocalDateTime waitChosenAt, LocalDate departureDate) {
    }

    /**
     * Adresse où le marchand livre l'achat. {@code recipientName} est le nom écrit sur le colis, {@code phone} le numéro
     * que le voyageur a choisi pour le livreur (E.164), null s'il n'en donne pas : jamais celui de son compte, qui reste
     * derrière {@code GET /bids/{id}/contact}.
     */
    public record ReceptionAddress(String label, String street, String extra, String postalCode, String city,
                                   String country, String recipientName, String phone) {

        @Override
        public String toString() {
            return "ReceptionAddress[masquée]";
        }
    }

    /**
     * Commande chez le marchand ; {@code captureUrl} est l'URL signée (1 h) de la capture de confirmation.
     * {@code orderNumber} est vide, jamais null, tant que l'expéditeur ne l'a pas donné : une app d'avant le lot 5 le lit
     * comme un texte obligatoire. {@code orderedAt} (UTC) est le moment où l'expéditeur a dit « C'est commandé ».
     */
    public record OrderView(UUID id, String orderNumber, BigDecimal amount, String currency,
                            LocalDate expectedDeliveryDate, String trackingUrl, String captureUrl,
                            LocalDateTime orderedAt) {
    }

    /**
     * Article de la sélection : {@code imageUrl} est l'URL signée (1 h) de sa photo, null sans photo ou une fois purgée ;
     * {@code productUrl} est la page de l'article chez le marchand, que le voyageur ouvre dans son navigateur ;
     * {@code quantity} le nombre d'exemplaires voulus (1 à 99, 1 pour un article envoyé sans quantité) ; {@code options}
     * la taille, la couleur ou le détail voulus, null sans précisions (absent du JSON). Lot 2c : les deux champs sont
     * ajoutés en fin, un ancien client les ignore. {@code merchantCode} (lot 3) est la boutique de la vitrine d'où vient
     * l'article, null pour un « Autre site » ou un ancien build.
     */
    public record ItemView(UUID id, int position, String name, BigDecimal priceAmount, String priceCurrency,
                           String productUrl, String imageUrl, int quantity, String options, String merchantCode) {

        /** Arité d'avant la quantité et les précisions (lot 2c) : quantité 1, aucune précision, boutique inconnue. */
        public ItemView(UUID id, int position, String name, BigDecimal priceAmount, String priceCurrency,
                        String productUrl, String imageUrl) {
            this(id, position, name, priceAmount, priceCurrency, productUrl, imageUrl, 1, null, null);
        }

        /** Arité du lot 2c (quantité et précisions), sans boutique. */
        public ItemView(UUID id, int position, String name, BigDecimal priceAmount, String priceCurrency,
                        String productUrl, String imageUrl, int quantity, String options) {
            this(id, position, name, priceAmount, priceCurrency, productUrl, imageUrl, quantity, options, null);
        }

        /** Arité du lot 3 (boutique), sans quantité ni précisions. */
        public ItemView(UUID id, int position, String name, BigDecimal priceAmount, String priceCurrency,
                        String productUrl, String imageUrl, String merchantCode) {
            this(id, position, name, priceAmount, priceCurrency, productUrl, imageUrl, 1, null, merchantCode);
        }
    }

    /**
     * Réception déclarée par le voyageur ; {@code photoUrls} sont des URL signées (1 h), comme les photos de suivi :
     * toutes les photos envoyées, celles d'un problème signalé comprises.
     */
    public record ReceptionView(LocalDateTime receivedAt, BigDecimal weightKg, List<String> photoUrls,
                                Boolean conform, String problemReason, String problemComment) {
    }
}

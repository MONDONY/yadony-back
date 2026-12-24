package com.yadony.api.matching;

import com.yadony.api.matching.dto.ShoppingDeliveryWindow;
import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import com.yadony.api.matching.dto.ShoppingShopDelay;
import com.yadony.api.matching.dto.ShoppingView;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Le colis achat en ligne (shopping) vu depuis {@code matching/} : port implémenté par {@code shopping/}
 * ({@code ShoppingGateAdapter}), pour que la création d'un colis n'injecte jamais un service de {@code shopping/}.
 * Même schéma que les ports de {@code externalparcels/port/}, dans l'autre sens.
 */
public interface ShoppingGate {

    /** Pays où livrent les boutiques de la vitrine : pays de départ des trajets, faute de mieux. */
    String DEFAULT_DEPARTURE_COUNTRY = "FR";

    /**
     * Contrôle une demande de colis achat en ligne, avant toute écriture : drapeau allumé (404
     * {@code feature-disabled} sinon : c'est le seul endroit où le drapeau compte), trajet en avion, sans magasin de
     * départ ({@code shopping-store-trip-not-supported}), valeur du colis connue, date de livraison ni passée ni trop
     * proche du départ, articles de la sélection : 20 au plus ({@code shopping-too-many-items}), nom, prix et devise
     * ({@code shopping-invalid-item}), lien HTTPS public ({@code shopping-invalid-item-url}), photo de l'expéditeur
     * ({@code invalid-photo-key}) ; lien du panier HTTPS s'il est fourni ({@code shopping-invalid-cart-url}), capture
     * de l'expéditeur sous {@code bids/{senderId}/} ({@code invalid-photo-key}) ; preuve : au moins un article OU une
     * capture ({@code shopping-cart-proof-required}), un lien du panier seul ne suffit plus (lot 2b) (422 sinon).
     * Lot 3 : seul l'expéditeur commande ({@code purchaser} absent ou {@code SENDER}, sinon
     * {@code shopping-purchaser-not-supported}) ; date de livraison dans la fenêtre des boutiques
     * ({@link #deliveryWindow}, {@link #checkDeliveryDate}). Lot 4 : transport payable en espèces à la livraison,
     * refusé ({@code shopping-cash-not-allowed}) seulement si l'interrupteur est éteint ({@link #cashAllowed()}) ou si
     * le trajet a un magasin d'arrivée (un magasinier remettrait le colis, rien ne dit qu'il encaisse). L'offre ferme
     * du formulaire classique refuse les espèces avant cet appel ({@code BidService.createBid}). Le moyen de paiement,
     * déjà résolu, suit pour le reste les règles de tout colis (moyen accepté par le trajet, devise, Mobile Money en XOF
     * ou XAF).
     *
     * @param senderId      expéditeur de la demande : seules ses images (capture du panier, photos d'articles) sont
     *                      acceptées
     * @param paymentMethod moyen de paiement du transport résolu par l'appelant (carte pour {@code /bids/checkout})
     */
    void validateCreation(AnnouncementEntity announcement, ShoppingDetailsRequest details, BigDecimal parcelValue,
                          UUID senderId, com.yadony.api.payments.cash.PaymentMethod paymentMethod);

    /**
     * Poids d'une commande en ligne contre le maximum que le voyageur a dit accepter ({@code shopping_max_kg}, option
     * allumée seulement) : 422 {@code shopping-too-heavy} au-delà. Option éteinte ou sans maximum : aucune limite propre
     * au shopping. Appelé avec {@link #validateCreation}, sur les trois chemins de création.
     */
    void requireWeightAccepted(AnnouncementEntity announcement, BigDecimal weightKg);

    /**
     * Seuls les trajets avec l'option « Je reçois des achats en ligne » sont-ils proposés
     * ({@code yadony.shopping.trip-option-required}) ? Faux : ils passent simplement devant les autres.
     */
    boolean tripOptionRequired();

    /**
     * Le formulaire classique ({@code POST /announcements/{id}/bids}, {@code POST /bids/checkout}) accepte-t-il encore un
     * bloc {@code shopping} ({@code yadony.shopping.classic-path-enabled}) ? Faux : 422
     * {@code shopping-classic-path-closed}, la commande passe par la discussion de prix.
     */
    boolean classicPathEnabled();

    /**
     * Une commande en ligne peut-elle se proposer avec le transport payé en espèces à la livraison
     * ({@code yadony.shopping.cash-allowed}, lot 4) ? Ne compte qu'à la création ({@link #validateCreation}) et dans la
     * liste des trajets ({@code ShoppingTripSearch}, {@code includeCash}) : une commande en espèces déjà ouverte continue
     * de vivre interrupteur éteint.
     */
    boolean cashAllowed();

    /**
     * Enregistre la fiche achat en ligne du colis qui vient d'être sauvegardé, en {@code AWAITING_CONSENT}, avec la
     * preuve du panier et les articles de la sélection (positions 0 à n-1). Idempotent, pour la reprise d'un paiement en
     * attente : une fiche déjà là est mise à jour, jamais doublée, et les articles envoyés remplacent les anciens
     * (supprimés en douceur et détachés de leur image). Une image (capture du panier ou photo d'un article) déjà portée
     * par une autre demande vivante est refusée (422 {@code invalid-photo-key}, la transaction de la création annule
     * tout). {@code details} nul = colis ordinaire : une fiche laissée par la demande précédente est retirée avec ses
     * articles, capture du panier et images détachées.
     */
    void recordCreation(BidEntity savedBid, ShoppingDetailsRequest details);

    /**
     * Garde de l'accord de réception : un colis achat en ligne ne reçoit ni contre-offre ni acceptation du voyageur
     * tant que celui-ci n'a pas donné l'adresse où recevoir l'achat et coché son accord (422
     * {@code shopping-reception-consent-required} sinon), quel que soit le moyen de paiement : carte
     * ({@code PUT /bids/{id}/accept}), espèces ({@code POST /bids/{id}/accept-with-commission}), Mobile Money
     * ({@code POST /bids/{id}/mobile-money/accept}) et discussion de prix. Sans effet pour un colis ordinaire.
     */
    void requireReceptionConsent(BidEntity bid);

    /**
     * Fiche du colis achat en ligne telle que la lit l'appelant ; vide pour un colis ordinaire ou une fiche absente.
     * L'adresse de réception et le nom sur le colis n'y figurent que pour le voyageur du trajet, ou pour l'expéditeur
     * dont le colis est {@code ACCEPTED}, {@code HANDED_OVER}, {@code IN_TRANSIT} ou {@code ARRIVED}, à la lecture du
     * colis seulement ({@code singleBid}) : la première fois, la révélation est horodatée et auditée (sans donnée
     * personnelle). Dans une liste, l'expéditeur reçoit tout le reste sans adresse et rien n'est révélé. Jamais le
     * téléphone du voyageur ({@code GET /bids/{id}/contact}). Le panier (lien, capture signée et articles de la
     * sélection, photos signées) est servi aux deux parties dès la demande, liste comprise. Un lecteur qui n'est ni l'un
     * ni l'autre reçoit le résumé seul (marchand, date, accord), sans panier, article, commande ni adresse.
     *
     * @param singleBid lecture d'un colis isolé ({@code GET /bids/{id}}, relecture après une mutation), faux pour une
     *                  liste
     */
    Optional<ShoppingView> viewFor(BidEntity bid, boolean callerIsSender, boolean callerIsTraveler, boolean singleBid);

    /**
     * Dernier jour pour commander, ce jour compris : le départ, moins la marge avant le départ, moins le délai maximum de
     * la boutique la plus lente de cette demande. Même règle que la recherche des voyageurs ({@code orderBefore}). Nul
     * sans date de départ.
     */
    java.time.LocalDate orderBefore(ShoppingView view, java.time.LocalDate departureDate);

    /**
     * Le colis achat en ligne est-il reporté ? Vrai si et seulement si sa fiche porte une date de report
     * ({@code deferred_at}), quel que soit son état (reporté, problème signalé, reçu après report) : c'est l'unique
     * vérité du report. Faux pour un colis ordinaire, une fiche absente ou jamais reportée. Un colis reporté reste
     * accepté, ne retient plus son trajet et s'annule sans frais.
     */
    boolean isDeferred(java.util.UUID bidId);

    /**
     * Le voyageur a-t-il confirmé une réception conforme de l'achat ({@code received_at} posé et
     * {@code received_conform} vrai), quel que soit l'état de la fiche ? Faux pour un colis ordinaire, une fiche absente,
     * un achat pas encore reçu ou reçu avec un problème. Après une réception conforme, l'expéditeur n'annule plus depuis
     * l'app (409 {@code shopping-cancel-after-reception}) : il passe par « Signaler un problème ».
     */
    boolean isReceivedConform(java.util.UUID bidId);

    /**
     * Le voyageur a-t-il signalé un problème à la réception de l'achat (dernière réception non conforme :
     * {@code received_at} posé et {@code received_conform} faux) ? Seule condition du refus d'un achat en ligne
     * ({@code POST /bids/{id}/refuse-parcel}) : sans elle, le voyageur se retire par l'annulation, comptée dans sa
     * fiabilité. Faux pour un colis ordinaire ou une fiche absente.
     */
    boolean hasProblemReported(java.util.UUID bidId);

    /**
     * Fenêtre de livraison chez le voyageur d'une commande passée sur ces boutiques (codes de la vitrine), calculée à
     * partir de {@code today} : début = plus grand minimum, fin = plus grand maximum des fourchettes ; lente si une
     * fin atteint 15 jours ; pays de livraison et code de la boutique la plus lente (à égalité, la première dans la
     * vitrine). Un code inconnu, une liste vide ou nulle comptent avec la fourchette « Autre site »
     * ({@code yadony.shopping.unknown-merchant-days-min/max}). Sans écriture ni contrôle du drapeau.
     */
    ShoppingDeliveryWindow deliveryWindow(Collection<String> merchantCodes, LocalDate today);

    /**
     * Délai maximum de chaque boutique active, dans l'ordre de la vitrine, puis {@code other} (« Autre site »), avec les
     * mêmes fourchettes que {@link #deliveryWindow}. Sert les dates limites de commande des prochains départs
     * ({@code ShoppingTripSearch.departures}).
     */
    List<ShoppingShopDelay> shopDelays();

    /**
     * Date de livraison retenue dans cette fenêtre (lot 4 : la fin du délai pour toutes les boutiques) : nulle → fin
     * de fourchette ; antérieure à la fin → 422 {@code shopping-delivery-fixed}, quelle que soit la boutique ; égale ou
     * après la fin → acceptée telle quelle (plus tard est sûr). Un jour de tolérance couvre le changement de jour UTC
     * entre la vue des trajets et l'envoi de la proposition.
     */
    LocalDate checkDeliveryDate(ShoppingDeliveryWindow window, LocalDate requested);

    /** Drapeau du shopping : 404 {@code feature-disabled} s'il est éteint ({@code ShoppingProperties.requireEnabled}). */
    void requireEnabled();

    /**
     * Drapeau du shopping allumé ET compte autorisé : quand {@code yadony.shopping.posthog-gate-enabled} est allumé,
     * seuls les comptes du drapeau PostHog {@code shopping-achat-en-ligne} passent (PostHog injoignable : refus).
     * Sinon, le 404 {@code feature-disabled} de l'interrupteur éteint, à l'identique. Points d'entrée de l'expéditeur
     * seulement : création d'un colis achat en ligne (offre ferme, {@code /bids/checkout}, proposition de prix) et
     * recherche des voyageurs pour sa commande ({@code ShoppingTripSearch}), avant {@link #validateCreation}. Tout ce
     * qui agit sur un achat déjà créé (accord, acceptation, paiement, discussion, commandes, réception, annulation)
     * ne l'appelle jamais : un voyageur hors drapeau traite l'achat d'un testeur.
     *
     * @param firebaseUid UID Firebase du compte appelant ({@code distinct_id} de PostHog)
     */
    void requireEnabledFor(String firebaseUid);

    /**
     * Marge (en jours) entre la livraison chez le voyageur et le départ du trajet
     * ({@code yadony.shopping.min-days-before-departure}) : même valeur que le contrôle de la création.
     */
    int minDaysBeforeDeparture();
}

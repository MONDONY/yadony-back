package com.yadony.api.matching;

import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import com.yadony.api.payments.cash.PaymentMethod;

import java.math.BigDecimal;

/**
 * Le colis achat en ligne (shopping) vu depuis {@code matching/} : port implémenté par {@code shopping/}
 * ({@code ShoppingGateAdapter}), pour que la création d'un colis n'injecte jamais un service de {@code shopping/}.
 * Même schéma que les ports de {@code externalparcels/port/}, dans l'autre sens.
 */
public interface ShoppingGate {

    /**
     * Contrôle une demande de colis achat en ligne, avant toute écriture : drapeau allumé (404
     * {@code feature-disabled} sinon), trajet en avion, paiement par carte, valeur du colis connue, date de livraison
     * ni passée ni trop proche du départ (422 sinon).
     *
     * @param method moyen de paiement résolu de la demande ({@code STRIPE} pour le paiement carte direct)
     */
    void validateCreation(AnnouncementEntity announcement, ShoppingDetailsRequest details, PaymentMethod method,
                          BigDecimal parcelValue);

    /**
     * Enregistre la fiche achat en ligne du colis qui vient d'être sauvegardé, en {@code AWAITING_CONSENT}.
     * Idempotent, pour la reprise d'un paiement en attente : une fiche déjà là est mise à jour, jamais doublée.
     * {@code details} nul = colis ordinaire : une fiche laissée par la demande précédente est retirée.
     */
    void recordCreation(BidEntity savedBid, ShoppingDetailsRequest details);

    /**
     * Garde de l'accord de réception : un colis achat en ligne ne reçoit ni contre-offre ni acceptation du voyageur
     * tant que celui-ci n'a pas donné l'adresse où recevoir l'achat et coché son accord (422
     * {@code shopping-reception-consent-required} sinon). Sans effet pour un colis ordinaire.
     */
    void requireReceptionConsent(BidEntity bid);
}

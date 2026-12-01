package com.yadony.api.tracking.events;

import java.util.UUID;

/**
 * Publié par {@code TrackingService} au scan DEPART qui génère le code de retrait :
 * le colis est remis au voyageur, ou reçu au magasin de départ ({@code atDepartureStore}, trajet avec magasin de
 * départ et drapeau des magasins allumé). Le destinataire qui suit le colis dans l'app ({@code matching/reception})
 * est prévenu que son code est disponible, avec le texte qui dit où est le colis.
 */
public record ParcelDepartedEvent(UUID bidId, boolean atDepartureStore) {}

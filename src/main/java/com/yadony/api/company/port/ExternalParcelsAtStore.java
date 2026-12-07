package com.yadony.api.company.port;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Les colis hors Yadony vus depuis {@code company/} (guichet d'un magasin) : lecture seule. Implémenté dans
 * {@code externalparcels/} ({@code ExternalParcelsAtStoreAdapter}), qui possède ces données : {@code company/} n'injecte
 * aucun service de ce paquet, comme {@code tracking/StorekeeperPort} dans l'autre sens.
 *
 * <p>Drapeau {@code yadony.external-parcels.enabled} éteint : toutes les méthodes rendent vide, sans erreur (le guichet
 * ne voit alors que des colis Yadony). Seuls les trajets de la société propriétaire du magasin comptent. Jamais de
 * numéro de téléphone ni de nom complet : les personnes en prénom et initiale ({@code null} pour un colis anonymisé).
 */
public interface ExternalParcelsAtStore {

    /** Côtés du magasin pour un colis ({@link ExternalAtStore#side()}). */
    String DEPARTURE = "DEPARTURE";
    String ARRIVAL = "ARRIVAL";

    /**
     * Un colis hors Yadony et son trajet. {@code side} : côté du magasin demandé pour les listes
     * ({@link #toReceive}, {@link #toDeliver}), {@code null} pour une recherche ({@link #byTrackingNumber},
     * {@link #byPublicToken}), qui ne connaît pas le magasin : l'appelant le déduit de {@code departureStoreId} et
     * {@code arrivalStoreId}. {@code companyId} : la société qui a créé le trajet. {@code recipientShortName} est rendu
     * tel quel ; c'est à l'appelant de ne le montrer que côté arrivée.
     */
    record ExternalAtStore(UUID id, String trackingNumber, String contentCategory, BigDecimal weightKg,
                           String senderShortName, String recipientShortName, String status,
                           UUID announcementId, String side, String routeLabel, LocalDate departureDate,
                           UUID companyId, UUID departureStoreId, UUID arrivalStoreId) {}

    /**
     * Colis à recevoir ou à remettre au voyageur, triés par date de départ puis numéro : colis chez le voyageur
     * ({@code WITH_TRAVELER}) sur les trajets dont le magasin d'arrivée est {@code storeId} (côté {@code ARRIVAL}), et
     * colis déposés au magasin ({@code AT_DEPARTURE_STORE}) sur les trajets dont c'est le magasin de départ (côté
     * {@code DEPARTURE}, « à remettre au voyageur » comme les colis Yadony reçus au magasin). {@code q} : numéro, ou
     * début du prénom de l'expéditeur, ou du destinataire (côté arrivée seulement), sans casse ni accent.
     */
    List<ExternalAtStore> toReceive(UUID storeId, String q);

    /** Colis arrivés ({@code ARRIVED}) sur les trajets dont le magasin d'arrivée est {@code storeId}, à remettre au destinataire. */
    List<ExternalAtStore> toDeliver(UUID storeId, String q);

    /** Colis de ce numéro de suivi, au format enregistré ({@code DON-XXXXXXXX}), quel que soit son magasin. */
    Optional<ExternalAtStore> byTrackingNumber(String normalized);

    /** Colis du lien public {@code /c/{jeton}}, cherché par l'empreinte du jeton (jamais par le jeton) ; vide si le jeton est mal formé. */
    Optional<ExternalAtStore> byPublicToken(String token);

    /**
     * Colis encore au magasin de départ de chaque trajet ({@code AT_DEPARTURE_STORE}), pour le lot « Remettre les N
     * colis ». Trajets sans colis : absents.
     */
    Map<UUID, Integer> countAtDepartureStore(Collection<UUID> announcementIds);

    /**
     * Étapes de colis hors Yadony faites à ce magasin entre {@code from} (inclus) et {@code to} (exclu), les plus
     * récentes d'abord, 500 au plus.
     */
    List<JournalLine> journal(UUID storeId, Instant from, Instant to);

    /** Une étape du journal : {@code step} est le type de l'étape ({@code CREATED}, {@code HANDED_TO_TRAVELER}, ...). */
    record JournalLine(Instant at, UUID parcelId, String trackingNumber, String step, UUID actorId) {}
}

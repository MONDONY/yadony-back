package com.yadony.api.matching.port;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

/**
 * Les colis hors Yadony vus depuis {@code matching/} : seulement leurs compteurs, pour la fiche du trajet. Défini ici,
 * chez le consommateur, et implémenté dans {@code externalparcels/} ({@code ExternalParcelCountsAdapter}) : le paquet
 * {@code matching} n'injecte aucun service de {@code externalparcels}, comme {@code tracking/TripArrivalPort}, dans
 * l'autre sens.
 */
public interface ExternalParcelCounts {

    /** Nombre et kilos des colis d'un trajet. */
    record Counts(int count, BigDecimal kg) {}

    /**
     * Compteurs des colis hors Yadony du trajet pour un lecteur de l'équipe du trajet : tous les colis sauf les
     * annulés et les rendus à l'expéditeur (un colis livré compte : il a voyagé sur ce trajet). Aucun colis :
     * {@code Counts(0, 0)}. Vide, sans aucune autre lecture, quand le drapeau {@code yadony.external-parcels.enabled}
     * est éteint (testé en premier) ; vide aussi si {@code viewerId} est nul ou si le lecteur n'est pas de l'équipe.
     */
    Optional<Counts> forTripTeam(UUID announcementId, UUID viewerId);
}

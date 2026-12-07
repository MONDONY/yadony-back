package com.yadony.api.matching.port;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Les colis hors Yadony vus depuis {@code matching/} (et {@code cancellation/}) : leurs compteurs pour la fiche du
 * trajet, ce que « Je suis arrivé » doit en savoir, et s'ils interdisent d'annuler ou de supprimer le trajet. Défini
 * ici, chez le consommateur, et implémenté dans {@code externalparcels/} ({@code ExternalParcelCountsAdapter}) : ni
 * {@code matching} ni {@code cancellation} n'injectent un service de {@code externalparcels}, comme
 * {@code tracking/TripArrivalPort}, dans l'autre sens.
 */
public interface ExternalParcelCounts {

    /** Nombre et kilos des colis d'un trajet. */
    record Counts(int count, BigDecimal kg) {}

    /**
     * Colis hors Yadony du trajet pour « Je suis arrivé » : {@code live} s'il en reste à transporter (au magasin de
     * départ ou chez le voyageur), {@code withTraveler} s'il y en a en route (chez le voyageur).
     */
    record ArrivalFacts(boolean live, boolean withTraveler) {
        public static final ArrivalFacts NONE = new ArrivalFacts(false, false);
    }

    /**
     * Compteurs des colis hors Yadony du trajet pour un lecteur de l'équipe du trajet : tous les colis sauf les
     * annulés et les rendus à l'expéditeur (un colis livré compte : il a voyagé sur ce trajet). Aucun colis :
     * {@code Counts(0, 0)}. Vide, sans aucune autre lecture, quand le drapeau {@code yadony.external-parcels.enabled}
     * est éteint (testé en premier) ; vide aussi si {@code viewerId} est nul ou si le lecteur n'est pas de l'équipe.
     */
    Optional<Counts> forTripTeam(UUID announcementId, UUID viewerId);

    /**
     * Ce que « Je suis arrivé » ({@code markArrived}) doit savoir des colis hors Yadony du trajet. Drapeau éteint :
     * {@link ArrivalFacts#NONE} sans aucune lecture (testé en premier), le comportement d'avant les colis hors Yadony.
     */
    ArrivalFacts arrivalFacts(UUID announcementId);

    /**
     * Le trajet porte-t-il des colis hors Yadony vivants (au magasin de départ, chez le voyageur ou arrivés, ni livrés
     * ni rendus ni annulés) ? Ils interdisent d'annuler ou de supprimer le trajet. Lu même drapeau éteint : un colis
     * enregistré avant l'extinction reste à solder, et sans colis la réponse est « non », comme avant.
     */
    boolean blocksTripRemoval(UUID announcementId);

    /**
     * Des colis hors Yadony retiennent-ils le trajet « En cours » (bascule au départ, fin du trajet) ? Plus étroit que
     * {@link #blocksTripRemoval}, qui reste la règle de l'annulation et de la suppression :
     * <ul>
     *   <li>drapeau {@code yadony.external-parcels.enabled} éteint : non (testé en premier, rien n'est lu) ; un
     *       drapeau éteint en urgence ne doit pas empêcher un trajet aux colis Yadony payés de se terminer ;</li>
     *   <li>départ inconnu, à venir ou depuis moins de {@code tripCloseGrace} (30 jours) : tout colis vivant (au
     *       magasin de départ, chez le voyageur ou arrivé) le retient ;</li>
     *   <li>au-delà : seul un colis arrivé depuis moins de {@code tripCloseGrace} le retient. Un colis jamais clos ne
     *       bloque donc pas son trajet à vie ; il garde sa question de livraison.</li>
     * </ul>
     */
    boolean holdsTripOpen(UUID announcementId, LocalDate departureDate);

    /** Parmi ces trajets, ceux qui portent au moins un colis hors Yadony (tâche de rattrapage de fin des trajets). */
    Set<UUID> tripsWithExternalParcels(Collection<UUID> announcementIds);
}

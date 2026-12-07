package com.yadony.api.externalparcels.port;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Le trajet vu depuis {@code externalparcels/} : verrou, kilos et droits d'agir. Implémenté dans {@code matching/}
 * ({@code ExternalParcelTripAdapter}), comme {@code tracking/TripArrivalPort} : le paquet n'injecte aucun service
 * d'un autre paquet. L'appelant tient la transaction (verrou du trajet puis écriture sous le même verrou).
 */
public interface TripPort {

    /**
     * Le trajet tel que les colis hors Yadony le lisent. Les codes pays (ISO 3166-1 alpha-2, nuls sur un ancien trajet)
     * donnent l'indicatif des numéros saisis sans « + » : celui du départ pour l'expéditeur, celui de l'arrivée pour
     * le destinataire.
     */
    record TripView(UUID id, UUID creatorId, UUID carrierIdOrNull, String status, boolean perKg,
                    boolean dedicated, UUID arrivalStoreId, String departureCity, String arrivalCity,
                    LocalDateTime departureAt, String departureCountryCode, String arrivalCountryCode) {}

    /** Côté du trajet où a lieu le geste. */
    enum Side { DEPARTURE, ARRIVAL }

    /** Droit d'agir : l'auteur, le magasin du côté (s'il y en a un) et sa qualité (CREATOR, CARRIER, STOREKEEPER). */
    record ScanRight(UUID actorId, UUID storeIdOrNull, String kind) {}

    /** Verrouille le trajet (verrou pessimiste) et le décrit ; 404 {@code announcement-not-found} s'il n'existe pas. */
    TripView lockForExternalParcel(UUID announcementId);

    /**
     * Le trajet tel que la page publique d'un colis le montre : lecture seule, sans verrou ni droit (la page est
     * ouverte par le jeton du colis, pas par un compte). Vide si le trajet n'existe plus.
     */
    Optional<TripView> findForPublicPage(UUID announcementId);

    /**
     * Prénom du créateur du trajet, tel que « Mes colis » le montre à l'expéditeur et au destinataire ; vide si le
     * trajet ou son créateur n'existe plus, ou si le compte n'a pas de prénom. Lecture seule, rien d'autre du compte
     * ne sort.
     */
    Optional<String> travelerFirstName(UUID announcementId);

    /**
     * Prend {@code kg} sur le trajet (sous son verrou) ; 422 {@code weight-exceeds-capacity} avec la propriété
     * {@code remainingKg} si le poids dépasse le reste. Kilo libre ou trajet sans kilos : rien ne change.
     */
    void reserveKg(UUID announcementId, BigDecimal kg);

    /** Rend {@code kg} au trajet (sous son verrou) et rouvre un trajet plein. */
    void releaseKg(UUID announcementId, BigDecimal kg);

    /** Contrôle qui peut agir sur ce côté du trajet (mêmes règles que le suivi des colis) ; 403 sinon. */
    ScanRight assertCanAct(UUID announcementId, UUID userId, Side side);

    /**
     * Le lecteur fait-il partie de l'équipe du trajet ? Créateur, porteur ou magasinier (KYC vérifié) d'un des deux
     * magasins : la règle de lecture du suivi des colis. Faux si le trajet ou le compte n'existe pas. Lecture seule.
     */
    boolean isTeamMember(UUID announcementId, UUID userId);

    /**
     * Trajets que ce compte porte (porteur désigné, pas créateur), bornés : départ depuis au plus 90 jours, 200 au plus,
     * les plus récents d'abord. Sert la liste « à confirmer » côté porteur ; le créateur, lui, est toujours interrogé
     * par la copie {@code trip_creator_id} des colis, sans borne de date.
     */
    List<UUID> announcementIdsCarriedBy(UUID userId);

    /**
     * Fuseau du lieu d'arrivée du trajet (ville, sinon pays d'arrivée, sinon fuseau du trajet), celui de la pause de
     * nuit des relances de livraison ; fuseau par défaut si le trajet n'existe plus. Lecture seule.
     */
    ZoneId arrivalZone(UUID announcementId);

    /**
     * Fuseau d'un lieu du trajet. {@code cityTime} : l'heure est bien celle de la ville du trajet, et peut être dite
     * « heure de Dakar » (fuseau trouvé par la ville, ou par un pays qui n'a qu'un fuseau). Faux quand le fuseau vient
     * d'un pays qui en a plusieurs (États-Unis, Canada, Brésil, Russie, RD Congo...) : c'est le fuseau principal du
     * pays, pas forcément celui de la ville, l'appelant nomme alors le fuseau et pas la ville.
     */
    record LocalZone(ZoneId zone, boolean cityTime) {}

    /**
     * Fuseau du lieu de ce côté du trajet (ville de départ ou d'arrivée, sinon son pays), pour montrer une heure
     * locale sur la page publique. Vide si ni la ville ni le pays ne le donnent, ou si le trajet n'existe plus : jamais
     * un fuseau par défaut, l'appelant affiche alors l'heure UTC en le disant. Lecture seule.
     */
    Optional<LocalZone> knownZone(UUID announcementId, Side side);
}

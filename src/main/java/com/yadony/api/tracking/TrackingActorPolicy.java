package com.yadony.api.tracking;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.company.StoreRules;
import com.yadony.api.matching.AnnouncementEntity;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Qui peut agir sur le suivi d'un colis, et de quel côté du trajet (spec §5, points tranchés 4, 6, 8).
 *
 * <ul>
 *   <li><b>Créateur</b> du trajet (la société) : les deux côtés, sans KYC, même avec un porteur assigné.</li>
 *   <li><b>Porteur</b> ({@code carrier_id}) : les deux côtés, KYC VERIFIED exigé (403 {@code carrier-kyc-required}).
 *       Un ancien porteur retiré de l'équipe garde {@code carrier_id} tant qu'un colis lui a été remis.</li>
 *   <li><b>Magasinier</b> : seulement du côté dont le magasin est le sien (lien d'équipe ACCEPTED, rôle STOREKEEPER,
 *       magasin ACTIVE), KYC VERIFIED vérifié à chaque geste (403 {@code storekeeper-kyc-required}). Un magasinier
 *       d'un autre magasin, de cette société ou d'une autre : 403 {@code wrong-store} avec le nom du magasin attendu.
 *       Un membre retiré ou parti n'a plus de lien ACCEPTED : plus aucun droit, tout de suite. Drapeau
 *       {@code yadony.company.stores.enabled} éteint : le magasinier n'existe pas ici.</li>
 * </ul>
 *
 * <p>La règle « magasinier de ce magasin » vient de {@code company/} par {@link StorekeeperPort} ({@code StoreRules}) ;
 * les noms des magasins sont lus par leur dépôt. Aucun service de {@code company/} : aucun cycle de beans.
 */
@Component
public class TrackingActorPolicy {

    public enum ActorKind { CREATOR, CARRIER, STOREKEEPER }

    /**
     * Lecture du suivi (spec §8, décision de relecture tour 1). {@code FULL} : créateur, inchangé. Lectures masquées,
     * jamais de montant ni de téléphone : {@code MASKED_CARRIER} le porteur, aucun nom de personne (écran 32) ;
     * {@code MASKED_DEPARTURE_STORE} le magasinier de départ, l'expéditeur en prénom + initiale, jamais le
     * destinataire ; {@code MASKED_ARRIVAL_STORE} le magasinier d'arrivée, expéditeur et destinataire en prénom +
     * initiale. {@code NONE} : aucun accès.
     */
    public enum ReadAccess {
        FULL, MASKED_CARRIER, MASKED_DEPARTURE_STORE, MASKED_ARRIVAL_STORE, NONE;

        public boolean masked() {
            return this == MASKED_CARRIER || this == MASKED_DEPARTURE_STORE || this == MASKED_ARRIVAL_STORE;
        }

        public boolean showsSenderInitials() {
            return this == MASKED_DEPARTURE_STORE || this == MASKED_ARRIVAL_STORE;
        }

        public boolean showsRecipientInitials() {
            return this == MASKED_ARRIVAL_STORE;
        }
    }

    /** Auteur d'un geste et magasin où il a lieu : celui du magasinier, sinon celui du côté s'il existe, sinon null. */
    public record ScanActor(UUID actorId, UUID storeIdOrNull, ActorKind kind) {

        /** Champs d'audit de l'auteur d'un geste : {@code actorKind}, et {@code storeId} s'il y en a un (modifiable). */
        public Map<String, Object> auditFields() {
            Map<String, Object> fields = new HashMap<>();
            fields.put("actorKind", kind.name());
            if (storeIdOrNull != null) {
                fields.put("storeId", storeIdOrNull.toString());
            }
            return fields;
        }
    }

    /** Lecture du suivi et magasins dont l'appelant voit les lieux ({@link #reading}). */
    public record Reading(ReadAccess access, Set<UUID> placeScope) {}

    private final StorekeeperPort keepers;
    private final StoreRepository stores;

    public TrackingActorPolicy(StorekeeperPort keepers, StoreRepository stores) {
        this.keepers = keepers;
        this.stores = stores;
    }

    /**
     * Contrôle partagé de tout geste physique sur le colis (scan, photo, nouveau code, livraison), du côté
     * {@code side}. Refus ordinaire : 403 ({@code forbiddenCode}, {@code forbiddenKey}).
     */
    public ScanActor assertCanScan(AnnouncementEntity announcement, UserEntity user, TrackingSide side,
                                   String forbiddenCode, String forbiddenKey) {
        UUID sideStore = sideStore(announcement, side);
        if (isCreator(announcement, user)) {
            return new ScanActor(user.getId(), sideStore, ActorKind.CREATOR);
        }
        if (isCarrier(announcement, user)) {
            if (user.getKycStatus() != KycStatus.VERIFIED) {
                throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "carrier-kyc-required",
                        "problem.carrier-kyc-required.scan");
            }
            return new ScanActor(user.getId(), sideStore, ActorKind.CARRIER);
        }
        List<StorekeeperPort.KeeperStore> keeperLinks = keepers.keeperStores(user.getId());
        if (!keeperLinks.isEmpty() && sideStore != null) {
            if (!actingStores(keeperLinks, announcement).contains(sideStore)) {
                throw wrongStore(sideStore);
            }
            if (!StoreRules.kycVerified(user)) {
                throw StoreRules.storekeeperKycRequired();
            }
            return new ScanActor(user.getId(), sideStore, ActorKind.STOREKEEPER);
        }
        throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, forbiddenCode, forbiddenKey);
    }

    /** Lecture du suivi seule ({@link #reading}). */
    public ReadAccess readAccess(AnnouncementEntity announcement, UserEntity user) {
        return reading(announcement, user).access();
    }

    /**
     * Lecture du suivi : complète pour le créateur, masquée pour le porteur et le magasinier d'un des deux magasins.
     * Le magasinier lit seulement avec un KYC VERIFIED (comme la liste de son magasin, {@code StoreParcelQuery}) ;
     * sinon aucune lecture par ce lien. {@code placeScope} : magasins dont un magasinier voit le GPS et les photos
     * des étapes (revue finale, point 3), seulement ceux du trajet qui sont les siens ; {@code null} = aucune
     * restriction (créateur et porteur, qui voient les lieux de toutes les étapes comme avant). Les liens du
     * magasinier sont lus une seule fois.
     */
    public Reading reading(AnnouncementEntity announcement, UserEntity user) {
        if (isCreator(announcement, user)) {
            return new Reading(ReadAccess.FULL, null);
        }
        boolean carrier = isCarrier(announcement, user);
        UUID departure = announcement.getDepartureStoreId();
        UUID arrival = announcement.getArrivalStoreId();
        Set<UUID> acting = departure != null || arrival != null ? readableStores(announcement, user) : Set.of();
        // Magasinier : la lecture de son côté ; des deux magasins du trajet, la plus large (l'arrivée).
        ReadAccess access = arrival != null && acting.contains(arrival) ? ReadAccess.MASKED_ARRIVAL_STORE
                : departure != null && acting.contains(departure) ? ReadAccess.MASKED_DEPARTURE_STORE
                : carrier ? ReadAccess.MASKED_CARRIER : ReadAccess.NONE;
        return new Reading(access, carrier ? null : acting);
    }

    /**
     * Refus lisible d'une lecture du suivi refusée ({@link #reading} = NONE) à un magasinier de la société du trajet
     * (correctifs app, points b et e) ; vide pour tout autre appelant, qui garde le 403 générique de l'appelant (rien
     * n'est révélé à une autre société). Lu seulement après un refus : aucune requête de plus sur le chemin permis.
     * <ul>
     *   <li>Magasinier d'un des magasins du trajet sans KYC VERIFIED : 403 {@code storekeeper-kyc-required}.</li>
     *   <li>Magasinier d'un autre magasin de la même société : 403 {@code wrong-store} avec
     *       {@code expectedStoreName}, le magasin où est attendu le colis ({@link #expectedSide}).</li>
     * </ul>
     * Drapeau éteint : aucun lien de magasinier, donc vide.
     */
    public java.util.Optional<YadonyBusinessException> readRefusal(AnnouncementEntity announcement, UserEntity user,
                                                                  com.yadony.api.matching.BidStatus status) {
        UUID departure = announcement.getDepartureStoreId();
        UUID arrival = announcement.getArrivalStoreId();
        if (departure == null && arrival == null) {
            return java.util.Optional.empty();
        }
        Set<UUID> acting = actingStores(keepers.keeperStores(user.getId()), announcement);
        if (acting.isEmpty()) {
            return java.util.Optional.empty();
        }
        if ((departure != null && acting.contains(departure)) || (arrival != null && acting.contains(arrival))) {
            return StoreRules.kycVerified(user) ? java.util.Optional.empty()
                    : java.util.Optional.of(StoreRules.storekeeperKycRequired());
        }
        UUID expected = sideStore(announcement, expectedSide(status));
        if (expected == null) {
            expected = departure != null ? departure : arrival;
        }
        return java.util.Optional.of(wrongStore(expected));
    }

    /**
     * Côté où un colis est attendu : au départ tant qu'il n'est pas remis au voyageur (jusqu'à HANDED_OVER), à
     * l'arrivée ensuite.
     */
    static TrackingSide expectedSide(com.yadony.api.matching.BidStatus status) {
        if (status == null) {
            return TrackingSide.DEPARTURE;
        }
        return switch (status) {
            case IN_TRANSIT, ARRIVED, COMPLETED -> TrackingSide.ARRIVAL;
            default -> TrackingSide.DEPARTURE;
        };
    }

    /** Magasins du trajet (départ ou arrivée) où ce magasinier lit, KYC VERIFIED exigé ; vide sinon. */
    private Set<UUID> readableStores(AnnouncementEntity announcement, UserEntity user) {
        if (!StoreRules.kycVerified(user)) {
            return Set.of();
        }
        return actingStores(keepers.keeperStores(user.getId()), announcement).stream()
                .filter(id -> id.equals(announcement.getDepartureStoreId()) || id.equals(announcement.getArrivalStoreId()))
                .collect(Collectors.toUnmodifiableSet());
    }

    /** Drapeau {@code yadony.company.stores.enabled}. */
    public boolean storesEnabled() {
        return keepers.storesEnabled();
    }

    /** {@link StorekeeperPort#usesDepartureStore}. */
    public boolean usesDepartureStore(AnnouncementEntity announcement) {
        return keepers.usesDepartureStore(announcement);
    }

    /**
     * Nom du magasin de départ du trajet, pour les libellés des étapes (« Au magasin · … », spec §6) ; {@code null}
     * sans magasin de départ, drapeau éteint ou magasin introuvable : libellés d'avant. Un magasin archivé garde son
     * nom (l'étape a eu lieu chez lui).
     */
    public String departureStoreName(AnnouncementEntity announcement) {
        if (!usesDepartureStore(announcement)) {
            return null;
        }
        return stores.findById(announcement.getDepartureStoreId()).map(StoreEntity::getName).orElse(null);
    }

    /** {@link StorekeeperPort#usesArrivalStore}. */
    public boolean usesArrivalStore(AnnouncementEntity announcement) {
        return keepers.usesArrivalStore(announcement);
    }

    /**
     * Nom du magasin d'arrivée, pour le libellé « Arrivé au magasin · … » ; {@code null} sans magasin d'arrivée,
     * drapeau éteint ou magasin introuvable. Un magasin archivé garde son nom.
     */
    public String arrivalStoreName(AnnouncementEntity announcement) {
        if (!usesArrivalStore(announcement)) {
            return null;
        }
        return stores.findById(announcement.getArrivalStoreId()).map(StoreEntity::getName).orElse(null);
    }

    /** 403 {@code wrong-store} : le nom du magasin attendu (écran 29), jamais son identifiant interne ni son téléphone. */
    private YadonyBusinessException wrongStore(UUID expectedStoreId) {
        String name = stores.findById(expectedStoreId).map(StoreEntity::getName).orElse(null);
        Map<String, Object> props = new HashMap<>();
        if (name != null) {
            props.put("expectedStoreName", name);
        }
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, StoreRules.WRONG_STORE, "problem.wrong-store",
                Map.copyOf(props), name != null ? name : "");
    }

    /**
     * Magasins où ces liens donnent droit sur ce trajet : lien avec la société créatrice du trajet seulement. Un
     * magasinier d'une autre société a des liens, mais aucun ici (403 {@code wrong-store}).
     */
    private static Set<UUID> actingStores(List<StorekeeperPort.KeeperStore> links, AnnouncementEntity announcement) {
        UUID creator = announcement.getTravelerId();
        if (creator == null) {
            return Set.of();
        }
        return links.stream().filter(l -> creator.equals(l.companyId())).map(StorekeeperPort.KeeperStore::storeId)
                .collect(Collectors.toSet());
    }

    private static UUID sideStore(AnnouncementEntity a, TrackingSide side) {
        return side == TrackingSide.ARRIVAL ? a.getArrivalStoreId() : a.getDepartureStoreId();
    }

    private static boolean isCreator(AnnouncementEntity a, UserEntity user) {
        return a.getTravelerId() != null && a.getTravelerId().equals(user.getId());
    }

    private static boolean isCarrier(AnnouncementEntity a, UserEntity user) {
        return a.getCarrierId() != null && a.getCarrierId().equals(user.getId());
    }
}

package com.yadony.api.tracking;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.CompanyMemberEntity;
import com.yadony.api.company.CompanyMemberRepository;
import com.yadony.api.company.CompanyMemberRole;
import com.yadony.api.company.CompanyMemberStatus;
import com.yadony.api.company.CompanyProperties;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.company.StoreStatus;
import com.yadony.api.matching.AnnouncementEntity;
import org.springframework.beans.factory.annotation.Autowired;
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
 * <p>Lit les liens d'équipe et les magasins de {@code company/} par leurs dépôts (comme {@code CompanyPolicy}), sans
 * service de {@code company/} : aucun cycle de beans.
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
    public record ScanActor(UUID actorId, UUID storeIdOrNull, ActorKind kind) {}

    static final String WRONG_STORE = "wrong-store";
    static final String STOREKEEPER_KYC_REQUIRED = "storekeeper-kyc-required";

    private final CompanyMemberRepository members;
    private final StoreRepository stores;
    private final CompanyProperties properties;

    @Autowired
    public TrackingActorPolicy(CompanyMemberRepository members, StoreRepository stores, CompanyProperties properties) {
        this.members = members;
        this.stores = stores;
        this.properties = properties;
    }

    /** Sans magasins (services construits à la main dans les tests) : créateur et porteur seulement, comme avant. */
    public static TrackingActorPolicy withoutStores() {
        return new TrackingActorPolicy(null, null, null);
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
        List<KeeperLink> keeperLinks = coherentKeeperLinks(user);
        if (!keeperLinks.isEmpty() && sideStore != null) {
            if (!actingStores(keeperLinks, announcement).contains(sideStore)) {
                throw wrongStore(sideStore);
            }
            if (user.getKycStatus() != KycStatus.VERIFIED) {
                throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, STOREKEEPER_KYC_REQUIRED,
                        "problem.storekeeper-kyc-required");
            }
            return new ScanActor(user.getId(), sideStore, ActorKind.STOREKEEPER);
        }
        throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, forbiddenCode, forbiddenKey);
    }

    /**
     * Lecture du suivi : complète pour le créateur, masquée pour le porteur et le magasinier d'un des deux magasins.
     * Le magasinier lit seulement avec un KYC VERIFIED (comme la liste de son magasin, {@code StoreParcelQuery}) ;
     * sinon aucune lecture par ce lien.
     */
    public ReadAccess readAccess(AnnouncementEntity announcement, UserEntity user) {
        if (isCreator(announcement, user)) {
            return ReadAccess.FULL;
        }
        UUID departure = announcement.getDepartureStoreId();
        UUID arrival = announcement.getArrivalStoreId();
        if (departure != null || arrival != null) {
            // Magasinier : la lecture de son côté ; des deux magasins du trajet, la plus large (l'arrivée).
            Set<UUID> acting = readableStores(announcement, user);
            if (arrival != null && acting.contains(arrival)) {
                return ReadAccess.MASKED_ARRIVAL_STORE;
            }
            if (departure != null && acting.contains(departure)) {
                return ReadAccess.MASKED_DEPARTURE_STORE;
            }
        }
        return isCarrier(announcement, user) ? ReadAccess.MASKED_CARRIER : ReadAccess.NONE;
    }

    /**
     * Magasins dont un magasinier peut voir le GPS et les photos des étapes (revue finale, point 3) : seulement ceux
     * du trajet qui sont les siens (KYC VERIFIED). {@code null} = aucune restriction : créateur et porteur, qui voient
     * les lieux de toutes les étapes comme avant.
     */
    public Set<UUID> storeReadScope(AnnouncementEntity announcement, UserEntity user) {
        if (isCreator(announcement, user) || isCarrier(announcement, user)) {
            return null;
        }
        return readableStores(announcement, user);
    }

    /** Magasins du trajet (départ ou arrivée) où ce magasinier lit, KYC VERIFIED exigé ; vide sinon. */
    private Set<UUID> readableStores(AnnouncementEntity announcement, UserEntity user) {
        if (user.getKycStatus() != KycStatus.VERIFIED) {
            return Set.of();
        }
        return actingStores(coherentKeeperLinks(user), announcement).stream()
                .filter(id -> id.equals(announcement.getDepartureStoreId()) || id.equals(announcement.getArrivalStoreId()))
                .collect(Collectors.toUnmodifiableSet());
    }

    /** Drapeau {@code yadony.company.stores.enabled} ; faux sans réglages (services construits à la main). */
    public boolean storesEnabled() {
        return properties != null && properties.storesEnabled();
    }

    /**
     * 404 des gestes qui n'existent qu'avec les magasins (lots « Remettre les colis », « Je suis arrivé ») quand le
     * drapeau est éteint : le drapeau est un vrai interrupteur (revue finale, point 13).
     */
    static YadonyBusinessException storesDisabled() {
        // Même 404 que les autres endpoints des magasins drapeau éteint (StoreService#disabled).
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "store-not-found", "problem.store-not-found");
    }

    /** {@link CompanyProperties#usesDepartureStore} ; faux sans réglages (services construits à la main). */
    public boolean usesDepartureStore(AnnouncementEntity announcement) {
        return properties != null && properties.usesDepartureStore(announcement);
    }

    /**
     * Nom du magasin de départ du trajet, pour les libellés des étapes (« Au magasin · … », spec §6) ; {@code null}
     * sans magasin de départ, drapeau éteint ou magasin introuvable : libellés d'avant. Un magasin archivé garde son
     * nom (l'étape a eu lieu chez lui).
     */
    public String departureStoreName(AnnouncementEntity announcement) {
        if (stores == null || !usesDepartureStore(announcement)) {
            return null;
        }
        return stores.findById(announcement.getDepartureStoreId()).map(StoreEntity::getName).orElse(null);
    }

    /** {@link CompanyProperties#usesArrivalStore} ; faux sans réglages (services construits à la main). */
    public boolean usesArrivalStore(AnnouncementEntity announcement) {
        return properties != null && properties.usesArrivalStore(announcement);
    }

    /**
     * Nom du magasin d'arrivée, pour le libellé « Arrivé au magasin · … » ; {@code null} sans magasin d'arrivée,
     * drapeau éteint ou magasin introuvable. Un magasin archivé garde son nom.
     */
    public String arrivalStoreName(AnnouncementEntity announcement) {
        if (stores == null || !usesArrivalStore(announcement)) {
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
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, WRONG_STORE, "problem.wrong-store",
                Map.copyOf(props), name != null ? name : "");
    }

    /** Lien de magasinier cohérent : le magasin du lien appartient à la société du lien. */
    private record KeeperLink(UUID companyId, UUID storeId) {}

    /**
     * Liens ACCEPTED de rôle STOREKEEPER de cette personne dont le magasin est ACTIVE et appartient à la société du
     * lien ({@code store.company_id == link.company_id}) ; un lien incohérent n'ouvre rien. Vide drapeau éteint ou
     * sans dépôts. Sert aussi à reconnaître un magasinier d'une autre société (403 {@code wrong-store}).
     */
    private List<KeeperLink> coherentKeeperLinks(UserEntity user) {
        if (members == null || stores == null || properties == null || !properties.storesEnabled()
                || user.getId() == null) {
            return List.of();
        }
        List<CompanyMemberEntity> links = members.findByMemberIdAndRoleAndStatus(user.getId(),
                CompanyMemberRole.STOREKEEPER, CompanyMemberStatus.ACCEPTED).stream()
                .filter(l -> l.getStoreId() != null && l.getCompanyId() != null).toList();
        if (links.isEmpty()) {
            return List.of();
        }
        Map<UUID, StoreEntity> active = stores.findAllById(links.stream().map(CompanyMemberEntity::getStoreId)
                        .distinct().toList()).stream()
                .filter(s -> s.getStatus() == StoreStatus.ACTIVE)
                .collect(Collectors.toMap(StoreEntity::getId, s -> s, (a, b) -> a));
        return links.stream()
                .filter(l -> active.containsKey(l.getStoreId())
                        && l.getCompanyId().equals(active.get(l.getStoreId()).getCompanyId()))
                .map(l -> new KeeperLink(l.getCompanyId(), l.getStoreId()))
                .toList();
    }

    /** Magasins où ces liens donnent droit sur ce trajet : lien avec la société créatrice du trajet seulement. */
    private static Set<UUID> actingStores(List<KeeperLink> links, AnnouncementEntity announcement) {
        UUID creator = announcement.getTravelerId();
        if (creator == null) {
            return Set.of();
        }
        return links.stream().filter(l -> creator.equals(l.companyId())).map(KeeperLink::storeId)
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

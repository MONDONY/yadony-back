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
import java.util.Objects;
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

    /** {@code FULL} : créateur ; {@code MASKED} : porteur, magasinier d'un des deux magasins ; {@code NONE} : les autres. */
    public enum ReadAccess { FULL, MASKED, NONE }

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

    /** Droit de geste, sans le contrôle du KYC (comme l'ancien {@code TrackingActors.canScan}). */
    public boolean canScan(AnnouncementEntity announcement, UserEntity user, TrackingSide side) {
        if (isCreator(announcement, user) || isCarrier(announcement, user)) {
            return true;
        }
        UUID expected = sideStore(announcement, side);
        return expected != null && keeperStores(user).contains(expected);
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
        Set<UUID> keeperStores = keeperStores(user);
        if (!keeperStores.isEmpty() && sideStore != null) {
            if (!keeperStores.contains(sideStore)) {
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

    /** Lecture du suivi : complète pour le créateur, masquée pour le porteur et le magasinier d'un des deux magasins. */
    public ReadAccess readAccess(AnnouncementEntity announcement, UserEntity user) {
        if (isCreator(announcement, user)) {
            return ReadAccess.FULL;
        }
        if (isCarrier(announcement, user)) {
            return ReadAccess.MASKED;
        }
        UUID departure = announcement.getDepartureStoreId();
        UUID arrival = announcement.getArrivalStoreId();
        if (departure == null && arrival == null) {
            return ReadAccess.NONE;
        }
        Set<UUID> keeperStores = keeperStores(user);
        return (departure != null && keeperStores.contains(departure))
                || (arrival != null && keeperStores.contains(arrival)) ? ReadAccess.MASKED : ReadAccess.NONE;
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

    /** Magasins ACTIVE où cette personne est magasinier ACCEPTED ; vide drapeau éteint ou sans dépôts. */
    private Set<UUID> keeperStores(UserEntity user) {
        if (members == null || stores == null || properties == null || !properties.storesEnabled()
                || user.getId() == null) {
            return Set.of();
        }
        List<UUID> ids = members.findByMemberIdAndRoleAndStatus(user.getId(), CompanyMemberRole.STOREKEEPER,
                        CompanyMemberStatus.ACCEPTED).stream()
                .map(CompanyMemberEntity::getStoreId).filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Set.of();
        }
        return stores.findAllById(ids).stream().filter(s -> s.getStatus() == StoreStatus.ACTIVE)
                .map(StoreEntity::getId).collect(Collectors.toSet());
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

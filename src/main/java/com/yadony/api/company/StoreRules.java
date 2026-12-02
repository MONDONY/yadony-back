package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.tracking.StorekeeperPort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Seule règle « magasinier de ce magasin » et seules réponses communes des magasins. Un magasinier agit pour un
 * magasin quand son lien d'équipe est ACCEPTED de rôle STOREKEEPER, que le magasin est ACTIVE et appartient à la
 * société du lien, et que son KYC est VERIFIED ({@link #kycVerified}, vérifié à chaque geste). Lue par le suivi
 * ({@code TrackingActorPolicy}, par {@link StorekeeperPort}), la liste des colis du magasin ({@link StoreParcelQuery})
 * et le porteur ({@link CarrierAssignmentService}).
 */
@Component
public class StoreRules implements StorekeeperPort {

    /** 403 d'un magasinier hors de son magasin. */
    public static final String WRONG_STORE = "wrong-store";
    public static final String STOREKEEPER_KYC_REQUIRED = "storekeeper-kyc-required";

    private final CompanyMemberRepository members;
    private final StoreRepository stores;
    private final CompanyProperties properties;

    public StoreRules(CompanyMemberRepository members, StoreRepository stores, CompanyProperties properties) {
        this.members = members;
        this.stores = stores;
        this.properties = properties;
    }

    /**
     * 404 {@code store-not-found} : magasin inconnu, archivé ou d'une autre société, et toute route des magasins
     * drapeau éteint (le drapeau est un vrai interrupteur, revue finale point 13).
     */
    public static YadonyBusinessException storeNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "store-not-found", "problem.store-not-found");
    }

    /** 403 {@code storekeeper-kyc-required} : un magasinier n'agit qu'avec un KYC VERIFIED. */
    public static YadonyBusinessException storekeeperKycRequired() {
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, STOREKEEPER_KYC_REQUIRED,
                "problem.storekeeper-kyc-required");
    }

    public static boolean kycVerified(UserEntity user) {
        return user != null && user.getKycStatus() == KycStatus.VERIFIED;
    }

    @Override
    public boolean storesEnabled() {
        return properties.storesEnabled();
    }

    @Override
    public boolean usesDepartureStore(AnnouncementEntity trip) {
        return storesEnabled() && trip != null && trip.getDepartureStoreId() != null;
    }

    @Override
    public boolean usesArrivalStore(AnnouncementEntity trip) {
        return storesEnabled() && trip != null && trip.getArrivalStoreId() != null;
    }

    /** Un lien incohérent (magasin d'une autre société, archivé) n'ouvre rien. */
    @Override
    public List<KeeperStore> keeperStores(UUID memberId) {
        if (!storesEnabled() || memberId == null) {
            return List.of();
        }
        List<CompanyMemberEntity> links = members.findByMemberIdAndRoleAndStatus(memberId,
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
                .map(l -> new KeeperStore(l.getCompanyId(), l.getStoreId()))
                .toList();
    }
}

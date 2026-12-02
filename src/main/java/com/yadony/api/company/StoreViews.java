package com.yadony.api.company;

import com.yadony.api.auth.PublicStoresPort;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.dto.PublicStoreView;
import com.yadony.api.company.dto.StoreView;
import com.yadony.api.matching.TripStorePort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

/**
 * Magasins d'une société vus par les autres paquets : choix d'un magasin sur un trajet ({@link TripStorePort}),
 * fiche du trajet et fiche colis, profil public ({@link PublicStoresPort}). La vue passe toujours par
 * {@link StoreService#view} (seul appelant des horaires) ; le téléphone n'en sort que sur demande explicite.
 */
@Component
public class StoreViews implements TripStorePort, PublicStoresPort {

    private final StoreRepository stores;
    private final UserRepository users;
    private final CompanyPolicy policy;
    private final StoreService storeService;
    private final CompanyProperties properties;
    private final Clock clock;

    public StoreViews(StoreRepository stores, UserRepository users, CompanyPolicy policy, StoreService storeService,
                      CompanyProperties properties, Clock clock) {
        this.stores = stores;
        this.users = users;
        this.policy = policy;
        this.storeService = storeService;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public boolean enabled() {
        return properties.storesEnabled();
    }

    /**
     * Verrou de la ligne société AVANT la lecture du magasin : {@link StoreService#archive} prend le même. Un
     * archivage simultané attend donc la fin de la transaction du trajet (et voit alors le trajet qui l'utilise),
     * ou bien le trajet attend l'archivage et ne trouve plus le magasin ACTIVE.
     */
    @Override
    public StoreAddress claim(UUID companyId, UUID storeId) {
        return claimAll(companyId, List.of(storeId)).get(0);
    }

    @Override
    public List<StoreAddress> claimAll(UUID companyId, List<UUID> storeIds) {
        if (!policy.isCompany(companyId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "stores-company-only",
                    "problem.stores-company-only");
        }
        users.lockForUpdate(companyId);
        return storeIds.stream()
                .map(storeId -> stores.findByIdAndCompanyIdAndStatus(storeId, companyId, StoreStatus.ACTIVE)
                        .orElseThrow(StoreRules::storeNotFound))
                .map(store -> new StoreAddress(store.getId(), store.getAddressLabel(), store.getLat(), store.getLng()))
                .toList();
    }

    /** Un magasin archivé reste lisible : un trajet terminé garde son magasin dans l'historique. */
    @Override
    public StoreView view(UUID storeId, boolean withPhone) {
        if (storeId == null || !enabled()) {
            return null;
        }
        return stores.findById(storeId).map(s -> storeService.view(s, clock.instant(), withPhone)).orElse(null);
    }

    @Override
    public List<PublicStoreView> forProfile(UUID userId) {
        if (userId == null || !enabled() || !policy.isCompany(userId)) {
            return List.of();
        }
        return stores.findByCompanyIdAndStatusOrderByNameAsc(userId, StoreStatus.ACTIVE).stream()
                .map(s -> PublicStoreView.of(storeService.view(s, clock.instant(), false)))
                .toList();
    }
}

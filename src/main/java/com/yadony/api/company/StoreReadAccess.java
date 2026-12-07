package com.yadony.api.company;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Seul droit de lecture d'un magasin pour son guichet : « Colis du magasin » ({@link StoreParcelQuery}), la recherche
 * unique ({@link StoreLookupService}) et le journal du jour ({@link StoreJournalService}). La société propriétaire du
 * magasin, ou un magasinier dont le lien ACCEPTED de rôle STOREKEEPER désigne ce magasin, magasin ACTIVE et appartenant
 * à la société du lien ({@link StoreRules#keeperStores}), KYC VERIFIED vérifié à chaque appel. Drapeau
 * {@code yadony.company.stores.enabled} éteint, magasin inconnu ou archivé : 404 {@code store-not-found}. Un magasinier
 * d'un autre magasin : 403 {@code wrong-store}.
 */
@Component
class StoreReadAccess {

    private final StoreRepository stores;
    private final StoreRules rules;
    private final UserRepository users;

    StoreReadAccess(StoreRepository stores, StoreRules rules, UserRepository users) {
        this.stores = stores;
        this.rules = rules;
        this.users = users;
    }

    /** Magasin ACTIVE lisible par l'appelant ; 404 drapeau éteint ou magasin inconnu/archivé, 403 sinon. */
    StoreEntity readableStore(UUID callerId, UUID storeId) {
        if (!rules.storesEnabled()) {
            throw StoreRules.storeNotFound();
        }
        StoreEntity store = stores.findById(storeId).filter(s -> s.getStatus() == StoreStatus.ACTIVE)
                .orElseThrow(StoreRules::storeNotFound);
        requireReader(callerId, store);
        return store;
    }

    static YadonyBusinessException wrongStore() {
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, StoreRules.WRONG_STORE,
                "problem.wrong-store.parcels");
    }

    private void requireReader(UUID callerId, StoreEntity store) {
        if (store.getCompanyId().equals(callerId)) {
            return;
        }
        boolean keeper = rules.keeperStores(callerId).stream()
                .anyMatch(l -> store.getId().equals(l.storeId()) && store.getCompanyId().equals(l.companyId()));
        if (!keeper) {
            throw wrongStore();
        }
        if (!StoreRules.kycVerified(users.findById(callerId).orElse(null))) {
            throw StoreRules.storekeeperKycRequired();
        }
    }
}

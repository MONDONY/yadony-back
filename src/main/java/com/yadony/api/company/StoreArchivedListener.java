package com.yadony.api.company;

import com.yadony.api.company.events.StoreArchivedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** Un magasin est archivé : ses magasiniers sont retirés de l'équipe, avertis et audités. */
@Component
public class StoreArchivedListener {

    private final CompanyMemberService members;

    StoreArchivedListener(CompanyMemberService members) {
        this.members = members;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onStoreArchived(StoreArchivedEvent event) {
        members.removeStorekeepersOfArchivedStore(event.companyId(), event.storeId());
    }
}

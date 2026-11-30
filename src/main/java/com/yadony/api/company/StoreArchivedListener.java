package com.yadony.api.company;

import com.yadony.api.company.events.StoreArchivedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Un magasin est archivé : ses magasiniers sont retirés de l'équipe, avertis et audités ; ses liens d'invitation
 * encore ouverts sont révoqués.
 */
@Component
public class StoreArchivedListener {

    private final CompanyMemberService members;
    private final InviteLinkService inviteLinks;

    StoreArchivedListener(CompanyMemberService members, InviteLinkService inviteLinks) {
        this.members = members;
        this.inviteLinks = inviteLinks;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onStoreArchived(StoreArchivedEvent event) {
        members.removeStorekeepersOfArchivedStore(event.companyId(), event.storeId());
        inviteLinks.revokeLinksOfArchivedStore(event.companyId(), event.storeId());
    }
}

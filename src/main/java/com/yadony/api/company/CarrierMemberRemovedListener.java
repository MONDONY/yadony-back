package com.yadony.api.company;

import com.yadony.api.company.events.CompanyMemberRemovedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Un voyageur quitte l'équipe d'une société (retiré, parti, ou invitation annulée) : il est détaché des trajets
 * à venir de cette société, sauf ceux où un colis lui est déjà remis.
 */
@Component
public class CarrierMemberRemovedListener {

    private final CarrierAssignmentService carriers;
    private final CompanyMemberService members;
    private final CarrierNotifications notifications;

    CarrierMemberRemovedListener(CarrierAssignmentService carriers, CompanyMemberService members,
                                 CarrierNotifications notifications) {
        this.carriers = carriers;
        this.members = members;
        this.notifications = notifications;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onMemberRemoved(CompanyMemberRemovedEvent event) {
        // Réinvité et accepté entre-temps : il fait de nouveau partie de l'équipe, ses trajets restent.
        if (members.isAcceptedMember(event.companyId(), event.memberId())) {
            return;
        }
        notifications.companyDetached(event.companyId(), event.memberId(),
                carriers.detachFromUpcoming(event.companyId(), event.memberId()));
    }
}

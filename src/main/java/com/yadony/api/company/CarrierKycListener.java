package com.yadony.api.company;

import com.yadony.api.kyc.events.UserKycRevokedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.UUID;

/**
 * Vérification d'identité retirée à un voyageur : il ne porte plus les trajets à venir des sociétés dont il est
 * membre accepté, sauf ceux où un colis lui est déjà remis. Chaque société en est informée.
 */
@Component
class CarrierKycListener {

    private final CarrierAssignmentService carriers;
    private final CompanyMemberRepository members;
    private final CarrierNotifications notifications;

    CarrierKycListener(CarrierAssignmentService carriers, CompanyMemberRepository members,
                       CarrierNotifications notifications) {
        this.carriers = carriers;
        this.members = members;
        this.notifications = notifications;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onKycRevoked(UserKycRevokedEvent event) {
        List<UUID> companies = members.findByMemberIdAndStatusOrderByInvitedAtDesc(event.userId(),
                CompanyMemberStatus.ACCEPTED).stream().filter(l -> l.getRole() == CompanyMemberRole.TRAVELER)
                .map(CompanyMemberEntity::getCompanyId).toList();
        for (UUID companyId : companies) {
            notifications.companyDetached(companyId, event.userId(),
                    carriers.detachFromUpcoming(companyId, event.userId()));
        }
    }
}

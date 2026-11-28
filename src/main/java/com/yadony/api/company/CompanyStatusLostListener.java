package com.yadony.api.company;

import com.yadony.api.common.AuditService;
import com.yadony.api.company.events.CompanyStatusLostEvent;
import com.yadony.api.matching.AnnouncementRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Une société perd son statut (retrait du badge GP Pro, sortie volontaire). Aucune donnée ne change : les liens de
 * l'équipe restent comme historique dormant, les trajets déjà confiés gardent leur porteur et vont à leur terme ;
 * seuls les nouveaux trajets de l'ancienne société repassent sous le plafond hebdomadaire. Ce listener prévient la
 * société et chaque porteur de trajets à venir, puis laisse une trace d'audit.
 *
 * <p>Transaction à part, en écriture : une transaction en lecture seule perdrait les notifications en silence.
 */
@Component
class CompanyStatusLostListener {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CompanyStatusLostListener.class);

    private final CarrierNotifications notifications;
    private final AnnouncementRepository announcements;
    private final AuditService audit;

    CompanyStatusLostListener(CarrierNotifications notifications, AnnouncementRepository announcements,
                              AuditService audit) {
        this.notifications = notifications;
        this.announcements = announcements;
        this.audit = audit;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onCompanyStatusLost(CompanyStatusLostEvent event) {
        UUID companyId = event.companyId();
        try {
            notifications.companyStatusLost(companyId);
        } catch (RuntimeException e) {
            // Un destinataire en échec ne prive pas les suivants.
            log.warn("Notification de perte du statut société non envoyée : {}", e.getClass().getSimpleName());
        }
        List<UUID> carriers = announcements.findDistinctCarrierIdsOfUpcomingTripsByCompany(companyId);
        int notified = 0;
        for (UUID carrierId : carriers) {
            try {
                notifications.carrierCompanyStatusLost(carrierId, companyId);
                notified++;
            } catch (RuntimeException e) {
                log.warn("Notification de perte du statut société non envoyée à un porteur : {}",
                        e.getClass().getSimpleName());
            }
        }
        audit.log("USER", companyId, "COMPANY_STATUS_LOST", null, Map.of("carriersNotified", notified));
    }
}

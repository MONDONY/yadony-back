package com.yadony.api.company;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * Échéance du porteur d'un trajet de société sans porteur : un rappel à la société à 72 h du départ, puis, à
 * l'échéance ({@code carrierDeadlineHours}, 48 h), l'annonce qu'elle est elle-même le voyageur. Rien n'est annulé
 * ni remboursé. Idempotent par {@code carrier_reminder_stage} (0 aucun, 1 rappel, 2 repli annoncé), avancé de façon
 * atomique avant l'envoi, dans la transaction de chaque trajet. La frontière de 48 h est celle de
 * {@link CarrierStates}, jamais recopiée.
 */
@Component
public class CarrierDeadlineScheduler {

    private static final Logger log = LoggerFactory.getLogger(CarrierDeadlineScheduler.class);

    static final int REMINDER_HOURS = 72;
    private static final short STAGE_REMINDED = 1;
    private static final short STAGE_FALLBACK = 2;

    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final CompanyPolicy policy;
    private final CarrierNotifications notifications;
    private final CompanyMemberRepository members;
    private final CompanyProperties properties;
    private final TransactionTemplate tx;
    private final Clock clock;

    CarrierDeadlineScheduler(AnnouncementRepository announcements, UserRepository users, CompanyPolicy policy,
                             CarrierNotifications notifications, CompanyMemberRepository members,
                             CompanyProperties properties,
                             TransactionTemplate tx, Clock clock) {
        this.announcements = announcements;
        this.users = users;
        this.policy = policy;
        this.notifications = notifications;
        this.members = members;
        this.properties = properties;
        this.tx = tx;
        this.clock = clock;
    }

    @Scheduled(cron = "0 5 * * * *")
    public void runHourly() {
        run(clock.instant());
    }

    public void run(Instant now) {
        if (!properties.carrierUiEnabled()) {
            return; // l'app n'a pas encore les écrans du porteur : aucun rappel ni repli annoncé
        }
        // Fenêtre grossière en dates (un jour de marge pour les fuseaux) ; l'instant exact se tranche ensuite.
        var from = now.atZone(ZoneOffset.UTC).toLocalDate().minusDays(1);
        var to = now.plus(Duration.ofHours(REMINDER_HOURS)).atZone(ZoneOffset.UTC).toLocalDate().plusDays(1);
        for (AnnouncementEntity trip : announcements.findCompanyTripsWithoutCarrierDepartingBetween(from, to)) {
            try {
                tx.executeWithoutResult(status -> process(trip, now));
            } catch (RuntimeException e) {
                log.warn("Rappel du porteur ignoré pour le trajet {} : {}", trip.getId(), e.toString());
            }
        }
    }

    private void process(AnnouncementEntity trip, Instant now) {
        Instant departure = CarrierStates.departureInstant(trip);
        if (departure == null || !departure.isAfter(now)) {
            return; // parti : plus rien à rappeler
        }
        if (!members.existsByCompanyIdAndRoleAndStatus(trip.getTravelerId(), CompanyMemberRole.TRAVELER,
                CompanyMemberStatus.ACCEPTED)) {
            return; // une société sans voyageur accepté (un magasinier ne porte pas) ne peut jamais avoir de porteur : rien à rappeler
        }
        boolean company = users.findById(trip.getTravelerId()).map(policy::isCompany).orElse(false);
        CarrierState state = CarrierStates.of(trip, company, now, properties.carrierDeadlineHours());
        if (state == CarrierState.COMPANY_FALLBACK && trip.getCarrierReminderStage() < STAGE_FALLBACK) {
            if (announcements.advanceCarrierReminderStage(trip.getId(), STAGE_FALLBACK) == 1) {
                notifications.companyFallback(trip.getTravelerId(), trip);
            }
        } else if (state == CarrierState.PENDING && trip.getCarrierReminderStage() < STAGE_REMINDED
                && !departure.isAfter(now.plus(Duration.ofHours(REMINDER_HOURS)))) {
            if (announcements.advanceCarrierReminderStage(trip.getId(), STAGE_REMINDED) == 1) {
                notifications.companyReminder(trip.getTravelerId(), trip);
            }
        }
    }
}

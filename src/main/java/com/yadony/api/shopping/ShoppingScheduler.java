package com.yadony.api.shopping;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Tâches planifiées des colis achat en ligne, toutes idempotentes (réservation par UPDATE conditionnel ou statut relu
 * sous verrou) :
 * <ul>
 *   <li>rappels J-2 et J-1 avant le départ, aux deux parties, tant que l'achat n'est pas reçu
 *       ({@link ShoppingReminderService}), toutes les heures ;</li>
 *   <li>relance du client quand le voyageur n'a pas répondu à sa demande sous 24 h
 *       ({@link ShoppingReplyReminderService}), toutes les heures ;</li>
 *   <li>annulation avec remboursement intégral des achats reportés depuis plus de {@code deferralMaxDays} jours
 *       ({@link ShoppingDeferralExpiryService}), chaque jour.</li>
 * </ul>
 * Comme {@link ShoppingDeferralCatchUpJob}, elles tournent sans condition sur le drapeau {@code yadony.shopping.enabled} :
 * l'exclusion tient au type du colis, un achat déjà accepté reste protégé drapeau éteint. Une transaction neuve par
 * colis : une erreur, journalisée avec l'identifiant du colis et le type d'erreur seuls (ni message ni trace : une
 * violation de contrainte de PostgreSQL cite la ligne entière, rue et nom compris), ne bloque pas les autres. Crons
 * {@code yadony.shopping.reminder-cron}, {@code reply-overdue-cron} et {@code expiry-cron} (« - » = jamais, profils de
 * test).
 */
@Component
public class ShoppingScheduler {

    private static final Logger log = LoggerFactory.getLogger(ShoppingScheduler.class);

    /** Lot par passage : un incident qui laisse s'accumuler des colis ne doit pas faire durer un passage sans fin. */
    static final int BATCH_SIZE = 500;

    private final ShoppingParcelRepository parcels;
    private final ShoppingReminderService reminders;
    private final ShoppingDeferralExpiryService expiry;
    private final ShoppingReplyReminderService replies;

    public ShoppingScheduler(ShoppingParcelRepository parcels, ShoppingReminderService reminders,
                             ShoppingDeferralExpiryService expiry, ShoppingReplyReminderService replies) {
        this.parcels = parcels;
        this.reminders = reminders;
        this.expiry = expiry;
        this.replies = replies;
    }

    @Scheduled(cron = "${yadony.shopping.reminder-cron:0 5 * * * *}", zone = "UTC")
    public void sendReminders() {
        sendRemindersAt(LocalDateTime.now(ZoneOffset.UTC));
    }

    @Scheduled(cron = "${yadony.shopping.reply-overdue-cron:0 20 * * * *}", zone = "UTC")
    public void remindOverdueReplies() {
        remindOverdueRepliesAt(LocalDateTime.now(ZoneOffset.UTC));
    }

    @Scheduled(cron = "${yadony.shopping.expiry-cron:0 15 3 * * *}", zone = "UTC")
    public void cancelExpiredDeferrals() {
        cancelExpiredDeferralsAt(LocalDateTime.now(ZoneOffset.UTC));
    }

    /**
     * Rappels dus à l'instant {@code now}. Présélection par jour de départ (la veille à J+3 : le fuseau du trajet peut
     * décaler la date locale), l'heure exacte est jugée par le service.
     */
    public void sendRemindersAt(LocalDateTime now) {
        int sent = 0;
        for (UUID bidId : parcels.findReminderCandidates(now.toLocalDate().minusDays(1), now.toLocalDate().plusDays(3),
                PageRequest.of(0, BATCH_SIZE))) {
            try {
                if (reminders.remindIfDue(bidId, now)) {
                    sent++;
                }
            } catch (RuntimeException e) {
                log.error("Shopping: rappel du colis {} impossible ({})", bidId, e.getClass().getSimpleName());
            }
        }
        if (sent > 0) {
            log.info("Shopping: {} rappel(s) de départ envoyé(s) à {}", sent, now);
        }
    }

    /** Relances dues à l'instant {@code now} : demandes sans première réponse du voyageur. */
    public void remindOverdueRepliesAt(LocalDateTime now) {
        int sent = 0;
        for (UUID bidId : parcels.findReplyOverdueCandidates(replies.cutoff(now), PageRequest.of(0, BATCH_SIZE))) {
            try {
                if (replies.remindIfDue(bidId, now)) {
                    sent++;
                }
            } catch (RuntimeException e) {
                log.error("Shopping: relance de la demande {} impossible ({})", bidId, e.getClass().getSimpleName());
            }
        }
        if (sent > 0) {
            log.info("Shopping: {} demande(s) sans réponse relancée(s) à {}", sent, now);
        }
    }

    /** Annulations des reports échus à l'instant {@code now}. */
    public void cancelExpiredDeferralsAt(LocalDateTime now) {
        int cancelled = 0;
        for (UUID bidId : parcels.findExpiredDeferralBidIds(expiry.cutoff(now), PageRequest.of(0, BATCH_SIZE))) {
            try {
                if (expiry.expireIfDue(bidId, now)) {
                    cancelled++;
                }
            } catch (RuntimeException e) {
                log.error("Shopping: annulation du report échu du colis {} impossible ({})", bidId,
                        e.getClass().getSimpleName());
            }
        }
        if (cancelled > 0) {
            log.info("Shopping: {} colis reporté(s) trop longtemps annulé(s) à {}", cancelled, now);
        }
    }
}

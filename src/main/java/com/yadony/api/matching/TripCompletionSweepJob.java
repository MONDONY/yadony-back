package com.yadony.api.matching;

import com.yadony.api.matching.port.ExternalParcelCounts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Rattrapage horaire de la fin des trajets qui portent des colis hors Yadony. La fin normale est déclenchée par le
 * dernier colis clos ({@code ExternalParcelClosedEvent}), en asynchrone et sans nouvel essai : un arrêt de l'appli
 * peut la perdre. Un colis jamais clos cesse aussi de retenir son trajet au bout de {@code trip-close-grace}
 * ({@link ExternalParcelCounts#holdsTripOpen}) sans qu'aucun événement ne le signale. Cette tâche relance alors
 * {@link AnnouncementCompletionListener#completeIfDone} sur les trajets « En cours » sans colis Yadony en route qui
 * portent des colis hors Yadony ; les autres trajets ne sont jamais touchés (leur fin ne dépend que des colis Yadony).
 *
 * <p>Toutes les heures (minute 20, hors de la bascule horaire du départ à la minute 0) : un trajet resté « En cours »
 * à tort sort de « En cours » dans l'heure, pour deux requêtes bornées par passage. Lecture par pages de
 * {@link #PAGE_SIZE} trajets, par identifiant croissant ; chaque trajet dans sa propre transaction, sous son verrou de
 * ligne. Idempotent (un trajet terminé n'est plus lu, un contrôle concurrent voit COMPLETED sous le verrou). Le back
 * n'a pas de verrou de tâche planifiée (ni ShedLock ni équivalent : une seule instance) ; le verrou de ligne suffit à
 * rendre deux passages simultanés inoffensifs. Tourne même drapeau éteint : un drapeau éteint en urgence doit laisser
 * se terminer les trajets que des colis hors Yadony retenaient. Cron {@code yadony.external-parcels.trip-completion-cron},
 * {@code "-"} en profil test.
 */
@Component
public class TripCompletionSweepJob {

    private static final Logger log = LoggerFactory.getLogger(TripCompletionSweepJob.class);

    static final int PAGE_SIZE = 200;
    /** Plus petit identifiant (ordre de PostgreSQL et H2, octets non signés), comme la rétention. */
    private static final UUID FIRST = new UUID(0L, 0L);

    private final AnnouncementRepository announcements;
    private final AnnouncementCompletionListener completion;
    private ExternalParcelCounts externalParcelCounts;

    public TripCompletionSweepJob(AnnouncementRepository announcements, AnnouncementCompletionListener completion) {
        this.announcements = announcements;
        this.completion = completion;
    }

    @Autowired(required = false)
    void setExternalParcelCounts(ExternalParcelCounts externalParcelCounts) {
        this.externalParcelCounts = externalParcelCounts;
    }

    @Scheduled(cron = "${yadony.external-parcels.trip-completion-cron:0 20 * * * *}", zone = "UTC")
    public void run() {
        sweep();
    }

    /**
     * Un passage complet.
     *
     * @return nombre de trajets passés COMPLETED
     */
    int sweep() {
        if (externalParcelCounts == null) {
            return 0;
        }
        int completed = 0;
        UUID after = FIRST;
        while (true) {
            List<UUID> page;
            try {
                page = announcements.findInProgressIdsWithoutBidsIn(List.copyOf(BidStatus.IN_FLIGHT), after,
                        PageRequest.of(0, PAGE_SIZE));
            } catch (RuntimeException e) {
                log.error("Rattrapage de fin des trajets : lecture des candidats échouée : {}", e.toString());
                return completed;
            }
            if (page.isEmpty()) {
                break;
            }
            after = page.get(page.size() - 1);
            Set<UUID> withExternalParcels = externalParcelCounts.tripsWithExternalParcels(page);
            for (UUID id : page) {
                if (!withExternalParcels.contains(id)) {
                    continue;
                }
                try {
                    if (completion.completeIfDone(id)) {
                        completed++;
                    }
                } catch (RuntimeException e) {
                    log.error("Rattrapage de fin du trajet {} échoué : {}", id, e.toString());
                }
            }
            if (page.size() < PAGE_SIZE) {
                break;
            }
        }
        if (completed > 0) {
            log.info("Rattrapage de fin des trajets : {} trajet(s) terminé(s)", completed);
        }
        return completed;
    }
}

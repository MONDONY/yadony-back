package com.yadony.api.matching;

import com.yadony.api.common.MatchingTextUtil;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.config.PlatformSettingsService;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.notifications.NotificationPrefsService;
import com.yadony.api.notifications.NotificationText;
import com.yadony.api.notifications.NotificationTexts;
import com.yadony.api.notifications.PushThrottle;
import com.yadony.api.requests.event.PackageRequestCreatedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Notification TEMPS RÉEL « un colis matche un de mes trajets » (côté voyageur).
 *
 * <p>Miroir de {@code CorridorAlertTripMatchListener} : à la création d'une demande
 * de colis ({@link PackageRequestCreatedEvent}, après commit), trouve les voyageurs
 * dont un trajet ACTIVE/FULL matche (même règle corridor + poids + fenêtre de date
 * que l'écran « Colis sur mes trajets ») et notifie immédiatement ceux qui n'ont pas
 * coupé la cloche ({@code pushTripPackageMatch}). Une demande ne déclenche qu'un seul
 * envoi par voyageur (single-shot), donc pas de cooldown nécessaire ici.
 *
 * <p>Avec le réglage {@code nearby_package_match_enabled}, prévient aussi les voyageurs dont le trajet n'a
 * qu'une ville en commun avec la demande, l'autre étant dans le même pays. {@link PushThrottle} n'en laisse
 * sonner qu'une par jour ; les autres restent dans la liste des notifications.
 */
@Component
public class PackageMatchTravelerNotifyListener {

    private static final Logger log =
            LoggerFactory.getLogger(PackageMatchTravelerNotifyListener.class);

    private final MatchingService matchingService;
    private final NotificationPrefsService notificationPrefsService;
    private final NotificationDispatcher notificationDispatcher;
    private final PlatformSettingsService platformSettingsService;

    public PackageMatchTravelerNotifyListener(MatchingService matchingService,
                                              NotificationPrefsService notificationPrefsService,
                                              NotificationDispatcher notificationDispatcher,
                                              PlatformSettingsService platformSettingsService) {
        this.matchingService = matchingService;
        this.notificationPrefsService = notificationPrefsService;
        this.notificationDispatcher = notificationDispatcher;
        this.platformSettingsService = platformSettingsService;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onPackageRequestCreated(PackageRequestCreatedEvent event) {
        matchingService.findTravelersMatchingPackage(event.requestId())
                .forEach(travelerId -> notify(event, travelerId, false));
        // Colis d'une ville voisine : réglage du back-office, éteint tant que l'app publiée ne sait pas
        // proposer un tel trajet.
        if (platformSettingsService.nearbyPackageMatchEnabled()) {
            matchingService.findNearbyTravelers(event.requestId())
                    .forEach(travelerId -> notify(event, travelerId, true));
        }
    }

    private void notify(PackageRequestCreatedEvent event, UUID travelerId, boolean nearby) {
        try {
            if (!notificationPrefsService.isPackageMatchEnabled(travelerId)) {
                return; // le voyageur a coupé la cloche
            }
            Messages messages = notificationDispatcher.messagesFor(travelerId);
            NotificationText text = nearby
                    ? NotificationTexts.packageMatchNearby(messages, event.departureCity(), event.arrivalCity())
                    : NotificationTexts.packageMatch(messages, event.departureCity(), event.arrivalCity());
            Map<String, String> data = new HashMap<>(Map.of(
                    "type", "PACKAGE_MATCH",
                    "requestId", event.requestId().toString(),
                    "corridor", MatchingTextUtil.corridorLabel(event.departureCity(), event.arrivalCity())));
            if (nearby) {
                data.put(PushThrottle.MATCH_KEY, PushThrottle.MATCH_NEARBY);
            }
            // Confidentialité — le colis appartient à un tiers : rien ne part si
            // l'expéditeur et le voyageur sont masqués l'un pour l'autre.
            notificationDispatcher.notifyUnlessBlocked(
                    travelerId, event.senderId(), text.title(), text.body(), data);
        } catch (Exception e) {
            log.error("[PackageMatchTravelerNotify] error for travelerId={}: {}",
                    travelerId, e.getMessage());
        }
    }
}

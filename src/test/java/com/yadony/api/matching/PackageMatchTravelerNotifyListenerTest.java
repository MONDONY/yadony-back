package com.yadony.api.matching;

import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.config.PlatformSettingsService;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.notifications.NotificationPrefsService;
import com.yadony.api.requests.event.PackageRequestCreatedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PackageMatchTravelerNotifyListenerTest {

    @Mock MatchingService matchingService;
    @Mock NotificationPrefsService notificationPrefsService;
    @Mock NotificationDispatcher notificationDispatcher;
    @Mock PlatformSettingsService platformSettingsService;
    @InjectMocks PackageMatchTravelerNotifyListener listener;

    final UUID requestId = UUID.randomUUID();
    final UUID senderId = UUID.randomUUID();
    final UUID travelerId = UUID.randomUUID();

    /** Dispatcher mocké : sans stub, {@code messagesFor} rend {@code null} → NPE. Français par défaut. */
    @BeforeEach
    void stubMessages() {
        lenient().when(notificationDispatcher.messagesFor(any())).thenReturn(TestMessages.fr());
    }

    private PackageRequestCreatedEvent event() {
        return new PackageRequestCreatedEvent(
                requestId, senderId, "Paris", "Bamako", LocalDate.now().plusDays(5));
    }

    @Test
    void onCreated_matchAndEnabled_notifiesWithDeepLinkPayload() {
        when(matchingService.findTravelersMatchingPackage(requestId)).thenReturn(List.of(travelerId));
        when(notificationPrefsService.isPackageMatchEnabled(travelerId)).thenReturn(true);

        listener.onPackageRequestCreated(event());

        verify(notificationDispatcher).notifyUnlessBlocked(
                eq(travelerId), eq(senderId), contains("colis pour votre trajet"), any(),
                argThat(d -> "PACKAGE_MATCH".equals(d.get("type"))
                        && requestId.toString().equals(d.get("requestId"))));
    }

    @Test
    void onCreated_matchButDisabled_doesNotNotify() {
        when(matchingService.findTravelersMatchingPackage(requestId)).thenReturn(List.of(travelerId));
        when(notificationPrefsService.isPackageMatchEnabled(travelerId)).thenReturn(false);

        listener.onPackageRequestCreated(event());

        verify(notificationDispatcher, never()).notifyUnlessBlocked(any(), any(), any(), any(), anyMap());
        verify(notificationDispatcher, never()).notifyUser(any(), any(), any(), anyMap());
    }

    @Test
    void onCreated_noMatch_doesNotNotify() {
        when(matchingService.findTravelersMatchingPackage(requestId)).thenReturn(List.of());

        listener.onPackageRequestCreated(event());

        verifyNoInteractions(notificationPrefsService, notificationDispatcher);
    }

    /**
     * Confidentialité — le voyageur et l'expéditeur sont masqués l'un pour l'autre : le
     * listener passe l'émetteur au dispatcher, qui supprime l'envoi. La voie générique
     * {@code notifyUser}, aveugle au blocage, ne doit jamais être empruntée ici.
     */
    @Test
    void onCreated_travelerBlockedWithSender_dispatcherSuppresses() {
        when(matchingService.findTravelersMatchingPackage(requestId)).thenReturn(List.of(travelerId));
        when(notificationPrefsService.isPackageMatchEnabled(travelerId)).thenReturn(true);
        when(notificationDispatcher.notifyUnlessBlocked(
                eq(travelerId), eq(senderId), any(), any(), anyMap())).thenReturn(false);

        listener.onPackageRequestCreated(event());

        verify(notificationDispatcher).notifyUnlessBlocked(
                eq(travelerId), eq(senderId), any(), any(), anyMap());
        verify(notificationDispatcher, never()).notifyUser(any(), any(), any(), anyMap());
    }

    // ── Colis d'une ville voisine ───────────────────────────────────────────

    @Test
    void nearbyOff_neverLooksForNearbyTravelers() {
        when(matchingService.findTravelersMatchingPackage(requestId)).thenReturn(List.of());

        listener.onPackageRequestCreated(event());

        verify(matchingService, never()).findNearbyTravelers(any());
    }

    /** Aucune correspondance exacte : la recherche élargie se fait quand même. */
    @Test
    void nearbyOn_notifiesWithTheNearbyFlag() {
        when(platformSettingsService.nearbyPackageMatchEnabled()).thenReturn(true);
        when(matchingService.findTravelersMatchingPackage(requestId)).thenReturn(List.of());
        when(matchingService.findNearbyTravelers(requestId)).thenReturn(List.of(travelerId));
        when(notificationPrefsService.isPackageMatchEnabled(travelerId)).thenReturn(true);

        listener.onPackageRequestCreated(event());

        verify(notificationDispatcher).notifyUnlessBlocked(
                eq(travelerId), eq(senderId), eq("Un colis sur votre route"),
                eq("Paris vers Bamako : proposez votre trajet."),
                argThat(d -> "PACKAGE_MATCH".equals(d.get("type"))
                        && "NEARBY".equals(d.get("match"))
                        && requestId.toString().equals(d.get("requestId"))));
    }

    @Test
    void nearbyOn_exactMatchKeepsTheCurrentNotification() {
        when(platformSettingsService.nearbyPackageMatchEnabled()).thenReturn(true);
        when(matchingService.findTravelersMatchingPackage(requestId)).thenReturn(List.of(travelerId));
        when(matchingService.findNearbyTravelers(requestId)).thenReturn(List.of());
        when(notificationPrefsService.isPackageMatchEnabled(travelerId)).thenReturn(true);

        listener.onPackageRequestCreated(event());

        verify(notificationDispatcher).notifyUnlessBlocked(
                eq(travelerId), eq(senderId), contains("colis pour votre trajet"), any(),
                argThat(d -> !d.containsKey("match")));
    }

    @Test
    void nearbyOn_bellOff_doesNotNotify() {
        when(platformSettingsService.nearbyPackageMatchEnabled()).thenReturn(true);
        when(matchingService.findNearbyTravelers(requestId)).thenReturn(List.of(travelerId));
        when(notificationPrefsService.isPackageMatchEnabled(travelerId)).thenReturn(false);

        listener.onPackageRequestCreated(event());

        verify(notificationDispatcher, never()).notifyUnlessBlocked(any(), any(), any(), any(), anyMap());
    }

    @Test
    void oneFailure_doesNotStopTheOthers() {
        UUID other = UUID.randomUUID();
        when(platformSettingsService.nearbyPackageMatchEnabled()).thenReturn(true);
        when(matchingService.findNearbyTravelers(requestId)).thenReturn(List.of(travelerId, other));
        when(notificationPrefsService.isPackageMatchEnabled(travelerId)).thenThrow(new IllegalStateException("panne"));
        when(notificationPrefsService.isPackageMatchEnabled(other)).thenReturn(true);

        listener.onPackageRequestCreated(event());

        verify(notificationDispatcher).notifyUnlessBlocked(eq(other), eq(senderId), any(), any(), anyMap());
    }
}

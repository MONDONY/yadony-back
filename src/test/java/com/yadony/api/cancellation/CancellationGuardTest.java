package com.yadony.api.cancellation;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.ShoppingGate;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** Verrou D3 — pas d'annulation en transit ni après le départ réel d'un colis remis. */
class CancellationGuardTest {

    private BidEntity bid(BidStatus status) {
        BidEntity b = new BidEntity();
        ReflectionTestUtils.setField(b, "status", status);
        return b;
    }

    private AnnouncementEntity announcement(OffsetDateTime departureAt) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setDepartureAt(departureAt);
        return a;
    }

    @Test
    void handed_over_before_departure_is_cancellable() {
        assertThatCode(() -> CancellationGuard.assertCancellable(
                bid(BidStatus.HANDED_OVER), announcement(OffsetDateTime.now().plusHours(5))))
                .doesNotThrowAnyException();
    }

    @Test
    void handed_over_after_departure_is_locked() {
        assertThatThrownBy(() -> CancellationGuard.assertCancellable(
                bid(BidStatus.HANDED_OVER), announcement(OffsetDateTime.now().minusMinutes(1))))
                .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    void in_transit_is_always_locked() {
        assertThatThrownBy(() -> CancellationGuard.assertCancellable(
                bid(BidStatus.IN_TRANSIT), announcement(OffsetDateTime.now().plusHours(5))))
                .isInstanceOf(YadonyBusinessException.class);
    }

    /** Régression C1 : ARRIVED est la suite de IN_TRANSIT, il doit être aussi verrouillé.
     *  Sans ARRIVED dans le verrou, la fenêtre d'annulation remboursée se rouvrait
     *  au moment même où le colis est arrivé (trou financier). */
    @Test
    void arrived_is_always_locked() {
        assertThatThrownBy(() -> CancellationGuard.assertCancellable(
                bid(BidStatus.ARRIVED), announcement(OffsetDateTime.now().plusHours(5))))
                .isInstanceOf(YadonyBusinessException.class);
    }

    /** Régression C1 : verrouillé même sans departureAt renseigné sur l'annonce —
     *  le statut ARRIVED se suffit à lui-même, il ne dépend pas du backstop de départ. */
    @Test
    void arrived_is_locked_even_without_departure_at() {
        assertThatThrownBy(() -> CancellationGuard.assertCancellable(
                bid(BidStatus.ARRIVED), announcement(null)))
                .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    void handed_over_without_departure_at_is_cancellable() {
        assertThatCode(() -> CancellationGuard.assertCancellable(
                bid(BidStatus.HANDED_OVER), announcement(null)))
                .doesNotThrowAnyException();
    }

    /** Transit facultatif : sans departureAt, la date de départ ferme la fenêtre dès le
     *  lendemain. Avant, un colis récupéré restait annulable (et remboursé) tout le voyage. */
    @Test
    void handed_over_without_departure_at_is_locked_the_day_after_departure_date() {
        AnnouncementEntity a = announcement(null);
        a.setDepartureDate(java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(1));
        assertThatThrownBy(() -> CancellationGuard.assertCancellable(bid(BidStatus.HANDED_OVER), a))
                .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    void handed_over_on_departure_date_without_departure_at_is_still_cancellable() {
        AnnouncementEntity a = announcement(null);
        a.setDepartureDate(java.time.LocalDate.now(java.time.ZoneOffset.UTC));
        assertThatCode(() -> CancellationGuard.assertCancellable(bid(BidStatus.HANDED_OVER), a))
                .doesNotThrowAnyException();
    }

    /**
     * D11 : sans heure de départ, la date se lit en UTC, comme le reste du shopping, quel que soit le fuseau de
     * l'horloge (ou de la JVM). À 00:30 à Paris le 18, il est 23:30 UTC le 17 : un trajet du 17 n'est pas encore parti.
     */
    @Test
    void departure_date_is_read_in_utc_whatever_the_clock_zone() {
        java.time.Instant lateEveningUtc = java.time.Instant.parse("2026-12-17T23:30:00Z");
        java.time.Clock paris = java.time.Clock.fixed(lateEveningUtc, java.time.ZoneId.of("Europe/Paris"));
        AnnouncementEntity a = announcement(null);
        a.setDepartureDate(java.time.LocalDate.of(2026, 12, 17));

        org.assertj.core.api.Assertions.assertThat(CancellationGuard.hasDeparted(a, paris)).isFalse();
        a.setDepartureDate(java.time.LocalDate.of(2026, 12, 16));
        org.assertj.core.api.Assertions.assertThat(CancellationGuard.hasDeparted(a, paris)).isTrue();
    }

    /** D11 : l'heure de départ se compare à l'horloge donnée (injectée), pas à l'horloge système. */
    @Test
    void departure_time_is_compared_to_the_given_clock() {
        java.time.Instant now = java.time.Instant.parse("2026-12-17T10:00:00Z");
        java.time.Clock clock = java.time.Clock.fixed(now, java.time.ZoneOffset.UTC);

        org.assertj.core.api.Assertions.assertThat(CancellationGuard.hasDeparted(
                announcement(OffsetDateTime.parse("2026-12-17T10:00:00Z")), clock)).as("à la minute du départ").isTrue();
        org.assertj.core.api.Assertions.assertThat(CancellationGuard.hasDeparted(
                announcement(OffsetDateTime.parse("2026-12-17T10:00:01Z")), clock)).isFalse();
        org.assertj.core.api.Assertions.assertThat(CancellationGuard.hasDeparted(null, clock)).isFalse();
    }

    @Test
    void accepted_after_departure_is_still_cancellable() {
        // Le verrou de départ ne s'applique qu'au colis remis (HANDED_OVER).
        assertThatCode(() -> CancellationGuard.assertCancellable(
                bid(BidStatus.ACCEPTED), announcement(OffsetDateTime.now().minusHours(1))))
                .doesNotThrowAnyException();
    }

    // ── Achat en ligne reçu conforme : l'expéditeur n'annule plus ────────────

    private BidEntity shoppingBid() {
        BidEntity b = bid(BidStatus.ACCEPTED);
        ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
        b.setParcelKind(ParcelKind.SHOPPING);
        return b;
    }

    @Test
    void sender_cannot_cancel_a_shopping_parcel_received_conform() {
        BidEntity b = shoppingBid();
        ShoppingGate gate = mock(ShoppingGate.class);
        when(gate.isReceivedConform(b.getId())).thenReturn(true);

        assertThatThrownBy(() -> CancellationGuard.assertSenderMayCancelShopping(b, true, gate))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("shopping-cancel-after-reception"));
    }

    @Test
    void sender_may_cancel_a_shopping_parcel_received_after_the_departure() {
        // Reçu trop tard, resté à quai (lot 5) : attendre le prochain voyage ou annuler sans frais, au choix du client.
        BidEntity b = shoppingBid();
        ShoppingGate gate = mock(ShoppingGate.class);
        when(gate.isReceivedConform(b.getId())).thenReturn(true);
        when(gate.isDeferred(b.getId())).thenReturn(true);

        assertThatCode(() -> CancellationGuard.assertSenderMayCancelShopping(b, true, gate)).doesNotThrowAnyException();
    }

    @Test
    void traveler_and_unreceived_or_standard_parcels_keep_their_paths() {
        BidEntity b = shoppingBid();
        ShoppingGate gate = mock(ShoppingGate.class);
        when(gate.isReceivedConform(b.getId())).thenReturn(false);
        assertThatCode(() -> CancellationGuard.assertSenderMayCancelShopping(b, true, gate)).doesNotThrowAnyException();

        ShoppingGate received = mock(ShoppingGate.class);
        assertThatCode(() -> CancellationGuard.assertSenderMayCancelShopping(b, false, received))
                .as("le voyageur garde son annulation").doesNotThrowAnyException();
        assertThatCode(() -> CancellationGuard.assertSenderMayCancelShopping(b, true, null))
                .as("sans port").doesNotThrowAnyException();

        BidEntity standard = bid(BidStatus.ACCEPTED);
        assertThatCode(() -> CancellationGuard.assertSenderMayCancelShopping(standard, true, received))
                .doesNotThrowAnyException();
        verifyNoInteractions(received);
    }
}

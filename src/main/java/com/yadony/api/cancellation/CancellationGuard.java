package com.yadony.api.cancellation;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.PayoutTrigger;
import com.yadony.api.matching.ShoppingGate;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * Verrou d'annulation (D3) partagé entre {@code BidService.cancelBid} et
 * {@code CancellationService.cancelAfterHandover}.
 *
 * <p>Règle : plus d'annulation une fois le colis en transit (ou arrivé), ni une fois le départ
 * atteint pour un colis déjà remis. Le scan TRANSIT étant facultatif, c'est ce second
 * verrou qui ferme en pratique la fenêtre pour un colis récupéré.
 */
public final class CancellationGuard {

    /** Statuts d'un colis déposé : {@link PayoutTrigger#DEPOSITED_STATUSES} (définition unique). */
    static final Set<BidStatus> DEPOSITED_STATUSES = PayoutTrigger.DEPOSITED_STATUSES;

    private CancellationGuard() {
    }

    /**
     * Colis payé au dépôt ({@link PayoutTrigger#DEPOSIT}, figé à l'acceptation), déposé, et dont la plateforme a
     * RÉELLEMENT versé de l'argent au transporteur ({@code payouts}) : jamais sur la seule règle figée, jamais pour un
     * principal en espèces. La règle et le statut sont lus d'abord : un colis payé à la livraison, ou pas encore
     * déposé, ne déclenche aucune lecture de paiement.
     *
     * @param payouts {@code null} vaut {@link DepositPayoutPort#ASSUME_PAID} (repli prudent)
     */
    public static boolean depositPaid(BidEntity bid, DepositPayoutPort payouts) {
        if (bid == null || bid.getId() == null || bid.getPayoutTrigger() != PayoutTrigger.DEPOSIT
                || !DEPOSITED_STATUSES.contains(bid.getStatus())) {
            return false;
        }
        return (payouts == null ? DepositPayoutPort.ASSUME_PAID : payouts).paidAtDeposit(bid.getId());
    }

    /**
     * Annulation, refus du colis : 409 {@code deposit-paid-no-refund} si le transporteur a déjà été payé au dépôt
     * ({@link #depositPaid}). Aucun remboursement automatique après ce versement : le support ouvre un litige.
     */
    public static void assertNoRefundAfterDepositPayout(BidEntity bid, DepositPayoutPort payouts) {
        if (depositPaid(bid, payouts)) {
            throw depositPaidNoRefund();
        }
    }

    /** 409 {@code deposit-paid-no-refund} : le transporteur a déjà été payé au dépôt du colis. */
    public static YadonyBusinessException depositPaidNoRefund() {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, "deposit-paid-no-refund",
                "problem.deposit-paid-no-refund");
    }

    /** Code du refus d'annuler un achat en ligne déjà reçu conforme par le voyageur. */
    public static final String SHOPPING_CANCEL_AFTER_RECEPTION = "shopping-cancel-after-reception";

    /**
     * Achat en ligne reçu conforme par le voyageur (conception, § 7) : l'expéditeur n'annule plus depuis l'app, ni avant
     * ni après la remise (409 {@code shopping-cancel-after-reception}), il passe par « Signaler un problème ». Sans quoi
     * l'annulation serait gratuite sur un colis mis de côté, ou ouvrirait la procédure de retour en 3 jours d'un colis
     * remis, impossible pour un expéditeur qui vit à l'étranger. Le voyageur et le système gardent leurs chemins. Sans
     * effet pour un colis ordinaire ou sans port. À appeler avant toute écriture.
     *
     * <p>Exception (lot 5) : un achat reçu après le départ du trajet reste à quai. Le client choisit d'attendre le prochain
     * voyage ou d'annuler sans frais, comme pour un achat pas encore reçu ; le carton suit alors la règle des trente
     * jours ({@code ShoppingParcelClosure}). Une fois ajouté à un autre voyage, il n'est plus reporté : la règle revient.
     *
     * @param bySender l'appelant est l'expéditeur (et pas le voyageur du trajet)
     */
    public static void assertSenderMayCancelShopping(BidEntity bid, boolean bySender, ShoppingGate shoppingGate) {
        if (bySender && bid.getParcelKind() == ParcelKind.SHOPPING && shoppingGate != null
                && shoppingGate.isReceivedConform(bid.getId()) && !shoppingGate.isDeferred(bid.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, SHOPPING_CANCEL_AFTER_RECEPTION,
                    "problem." + SHOPPING_CANCEL_AFTER_RECEPTION);
        }
    }

    public static void assertCancellable(BidEntity bid, AnnouncementEntity announcement) {
        // ARRIVED est la suite immédiate de IN_TRANSIT (colis arrivé à destination,
        // en attente de retrait) : il doit être exactement aussi verrouillé, sinon
        // la fenêtre d'annulation remboursée se rouvrirait après l'arrivée.
        if (bid.getStatus() == BidStatus.IN_TRANSIT || bid.getStatus() == BidStatus.ARRIVED) {
            throw locked();
        }
        if (bid.getStatus() == BidStatus.HANDED_OVER && hasDeparted(announcement)) {
            throw locked();
        }
    }

    /**
     * Le trajet est-il parti ? Heure de départ réelle si elle est connue ; à défaut, le
     * lendemain de la date de départ. Sans ce repli, un trajet sans {@code departureAt}
     * laissait un colis récupéré annulable (et remboursé) pendant tout le voyage, faille
     * que seul le scan TRANSIT, désormais facultatif, refermait. Horloge système UTC.
     */
    public static boolean hasDeparted(AnnouncementEntity announcement) {
        return hasDeparted(announcement, Clock.systemUTC());
    }

    /**
     * {@link #hasDeparted(AnnouncementEntity)} à l'heure de {@code clock} (horloge injectée par l'appelant, figée en
     * test). La date du jour se lit toujours en UTC, comme le reste du shopping, quel que soit le fuseau de l'horloge
     * ou de la JVM : à 00:30 à Paris le 18 (23:30 UTC le 17), un trajet du 17 n'est pas encore parti.
     */
    public static boolean hasDeparted(AnnouncementEntity announcement, Clock clock) {
        if (announcement == null) {
            return false;
        }
        if (announcement.getDepartureAt() != null) {
            return !OffsetDateTime.now(clock).isBefore(announcement.getDepartureAt());
        }
        return announcement.getDepartureDate() != null
                && announcement.getDepartureDate().isBefore(LocalDate.now(clock.withZone(ZoneOffset.UTC)));
    }

    private static YadonyBusinessException locked() {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, "cancel-locked", "problem.cancel-locked");
    }
}

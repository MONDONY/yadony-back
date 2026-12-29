package com.yadony.api.notifications;

import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.AnnouncementRemovalReason;
import com.yadony.api.promo.PromoDiscountKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Chaque libellé du catalogue, au PIRE CAS réaliste : villes les plus longues
 * des corridors, nom déjà réduit à 16 caractères, montants XOF, nombres à deux
 * chiffres. Le titre tient sur une ligne, le corps sur deux, sans tiret cadratin,
 * sans flèche, sans ville dans le titre — dans les deux langues.
 */
@DisplayName("Catalogue des libellés : caps au pire cas")
class NotificationTextsTest {
    private static final PromoDiscountKind PRICE = PromoDiscountKind.PRICE_PERCENT;
    private static final PromoDiscountKind FEE = PromoDiscountKind.COMMISSION_PERCENT;

    private static final String NOM = "Kouassi-Konan Ahouansou";          // → « Kouassi-Konan A. », 16
    private static final String DEPART = "Charleville-Mézières";           // 20
    private static final String ARRIVEE = "Villeneuve-d'Ascq";             // 17
    private static final BigDecimal MONTANT = new BigDecimal("1250.00");
    private static final BigDecimal POIDS = new BigDecimal("32.5");

    /**
     * Tous les codes Yadony qu'une recharge échouée peut porter : les valeurs de
     * {@code PawapayFailureCodes} (lues par réflexion, pour qu'un code ajouté entre dans le pire
     * cas sans retoucher ce test) plus le repli {@code other}.
     */
    private static final List<String> TOPUP_FAILURE_CODES = topupFailureCodes();

    @SuppressWarnings("unchecked")
    private static List<String> topupFailureCodes() {
        try {
            var field = com.yadony.api.payments.pawapay.PawapayFailureCodes.class.getDeclaredField("BY_PAWAPAY_CODE");
            field.setAccessible(true);
            var codes = new java.util.TreeSet<>(((Map<String, String>) field.get(null)).values());
            codes.add(com.yadony.api.payments.pawapay.PawapayFailureCodes.OTHER);
            return List.copyOf(codes);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Stream<Messages> deuxLangues() {
        return Stream.of(TestMessages.fr(), TestMessages.en());
    }

    /** Tous les libellés, avec leurs arguments de pire cas, dans la langue {@code m}. */
    private static Map<String, NotificationText> pireCas(Messages m) {
        Map<String, NotificationText> map = new LinkedHashMap<>();
        map.put("newBid", NotificationTexts.newBid(m, NOM, POIDS, DEPART + " → " + ARRIVEE));
        map.put("newBid sans poids", NotificationTexts.newBid(m, NOM, null, DEPART + " → " + ARRIVEE));
        map.put("bidAccepted", NotificationTexts.bidAccepted(m, NOM));
        for (String variant : new String[] {"sender-trips", "traveler-packages"}) {
            map.put("firstActionReminder 99 " + variant, NotificationTexts.firstActionReminder(m, variant, 99));
            map.put("firstActionReminder 1 " + variant, NotificationTexts.firstActionReminder(m, variant, 1));
        }
        for (String variant : new String[] {"sender-none", "traveler-none", "unknown", "welcome"}) {
            map.put("firstActionReminder " + variant, NotificationTexts.firstActionReminder(m, variant, 0));
        }
        map.put("bidAcceptedPayNow", NotificationTexts.bidAcceptedPayNow(m));
        map.put("bidRejected", NotificationTexts.bidRejected(m));
        map.put("handoverDeadlinePassed", NotificationTexts.handoverDeadlinePassed(m));
        map.put("handoverDeadlinePassedRefunded", NotificationTexts.handoverDeadlinePassedRefunded(m));
        map.put("cardAuthorizationExpired", NotificationTexts.cardAuthorizationExpired(m));
        map.put("handoverExpired", NotificationTexts.handoverExpired(m, false));
        map.put("handoverExpired commission rendue", NotificationTexts.handoverExpired(m, true));
        map.put("bidRejectedTripWithdrawn", NotificationTexts.bidRejectedTripWithdrawn(m));
        map.put("bidCancelledByAdminForSender remboursé", NotificationTexts.bidCancelledByAdminForSender(m, true));
        map.put("bidCancelledByAdminForSender", NotificationTexts.bidCancelledByAdminForSender(m, false));
        map.put("bidCancelledByAdminForTraveler retour", NotificationTexts.bidCancelledByAdminForTraveler(m, true));
        map.put("bidCancelledByAdminForTraveler", NotificationTexts.bidCancelledByAdminForTraveler(m, false));
        for (com.yadony.api.matching.BidRejectionReason r : com.yadony.api.matching.BidRejectionReason.values()) {
            map.put("bidRejectedWithReason " + r, NotificationTexts.bidRejectedWithReason(m, r.name(), false));
            map.put("bidRejectedWithReason refund " + r, NotificationTexts.bidRejectedWithReason(m, r.name(), true));
        }
        for (NotificationTexts.BidLoss loss : NotificationTexts.BidLoss.values()) {
            map.put("bidLostWithRematch " + loss, NotificationTexts.bidLostWithRematch(m, loss, 12));
            map.put("bidLostWithRematch 1 " + loss, NotificationTexts.bidLostWithRematch(m, loss, 1));
            map.put("bidLostRefund " + loss, NotificationTexts.bidLostRefund(m, loss));
        }
        map.put("bidExpired", NotificationTexts.bidExpired(m));
        map.put("parcelRefused", NotificationTexts.parcelRefused(m,
                "Le contenu déclaré ne correspond pas du tout à ce qui a été présenté à la remise"));
        map.put("parcelRefused sans motif", NotificationTexts.parcelRefused(m, null));
        map.put("tripCancelledRefund", NotificationTexts.tripCancelledRefund(m));
        map.put("tripCancelledWithRematch", NotificationTexts.tripCancelledWithRematch(m, 12));
        map.put("tripCancelledNoTraveler", NotificationTexts.tripCancelledNoTraveler(m));
        // Septembre a l'abréviation la plus longue (« sept. ») et mercredi le jour le plus long.
        java.time.LocalDate longestDate = java.time.LocalDate.of(2026, 9, 30);
        map.put("tripRescheduled", NotificationTexts.tripRescheduled(m, longestDate, true));
        map.put("tripRescheduled info", NotificationTexts.tripRescheduled(m, longestDate, false));
        map.put("tripDelayed", NotificationTexts.tripDelayed(m, longestDate, longestDate.plusMonths(2)));
        map.put("tripDelayed single", NotificationTexts.tripDelayed(m, longestDate, longestDate));
        map.put("searchSuggestion", NotificationTexts.searchSuggestion(m, DEPART, ARRIVEE, longestDate));
        map.put("searchSuggestion sans date", NotificationTexts.searchSuggestion(m, DEPART, ARRIVEE, null));
        map.put("tripRescheduleKept", NotificationTexts.tripRescheduleKept(m, NOM));
        map.put("tripRescheduleKept sans prénom", NotificationTexts.tripRescheduleKept(m, null));
        map.put("tripRescheduleWithdrawn", NotificationTexts.tripRescheduleWithdrawn(m));
        map.put("travelerNoShow", NotificationTexts.travelerNoShow(m));
        String nom20 = "A".repeat(20);
        map.put("tripArrived", NotificationTexts.tripArrived(m, nom20, false));
        map.put("tripArrived sans nom", NotificationTexts.tripArrived(m, null, false));
        map.put("tripArrived soi-même", NotificationTexts.tripArrived(m, nom20, true));
        map.put("tripArrivalPrompt", NotificationTexts.tripArrivalPrompt(m));
        map.put("confirmationCodeReady", NotificationTexts.confirmationCodeReady(m, nom20, false));
        map.put("confirmationCodeReady sans nom", NotificationTexts.confirmationCodeReady(m, null, false));
        map.put("confirmationCodeReady soi-même", NotificationTexts.confirmationCodeReady(m, nom20, true));
        for (boolean arrivalStore : new boolean[] {true, false}) {
            map.put("confirmationCodeReadyAtStore soi-même " + arrivalStore,
                    NotificationTexts.confirmationCodeReadyAtStore(m, nom20, true, arrivalStore));
            map.put("confirmationCodeReadyAtStore " + arrivalStore,
                    NotificationTexts.confirmationCodeReadyAtStore(m, nom20, false, arrivalStore));
        }
        map.put("recipientCodeReady", NotificationTexts.recipientCodeReady(m));
        map.put("tripInProgress", NotificationTexts.tripInProgress(m));
        map.put("tripDeparturePrompt", NotificationTexts.tripDeparturePrompt(m));
        map.put("handoverReminder", NotificationTexts.handoverReminder(m,
                "Aéroport Roissy Charles-de-Gaulle, terminal 2E, porte 12, devant le comptoir"));
        map.put("handoverReminder sans lieu", NotificationTexts.handoverReminder(m, " "));
        map.put("handoverDeclared", NotificationTexts.handoverDeclared(m, NOM));
        map.put("handoverDeclared sans nom", NotificationTexts.handoverDeclared(m, null));
        map.put("handoverQuestion", NotificationTexts.handoverQuestion(m, NOM));
        map.put("handoverQuestion sans nom", NotificationTexts.handoverQuestion(m, null));
        map.put("deliveryQuestion", NotificationTexts.deliveryQuestion(m, NOM));
        map.put("deliveryQuestion sans nom", NotificationTexts.deliveryQuestion(m, " "));
        map.put("externalDeliveryQuestion un colis", NotificationTexts.externalDeliveryQuestion(m, 1, ARRIVEE));
        map.put("externalDeliveryQuestion plusieurs colis", NotificationTexts.externalDeliveryQuestion(m, 50, ARRIVEE));
        map.put("externalDeliveryQuestion sans ville", NotificationTexts.externalDeliveryQuestion(m, 2, " "));
        map.put("handoverDenied", NotificationTexts.handoverDenied(m, NOM));
        map.put("handoverDenied sans nom", NotificationTexts.handoverDenied(m, " "));
        map.put("deliveryDeclared", NotificationTexts.deliveryDeclared(m, NOM));
        map.put("deliveryDeclared sans nom", NotificationTexts.deliveryDeclared(m, null));
        map.put("deliveryDenied", NotificationTexts.deliveryDenied(m, NOM));
        map.put("deliveryDenied sans nom", NotificationTexts.deliveryDenied(m, " "));
        map.put("confirmationCodeBlocked", NotificationTexts.confirmationCodeBlocked(m));
        map.put("confirmationCodeRequested", NotificationTexts.confirmationCodeRequested(m));
                map.put("deliveryConfirmed", NotificationTexts.deliveryConfirmed(m, NOM));
        map.put("deliveryConfirmed sans nom", NotificationTexts.deliveryConfirmed(m, null));
        map.put("ratingRequested", NotificationTexts.ratingRequested(m, NOM));
        map.put("ratingRequested sans nom", NotificationTexts.ratingRequested(m, null));
        map.put("ratingReminder 1 jour", NotificationTexts.ratingReminder(m, NOM, 1));
        map.put("ratingReminder 14 jours", NotificationTexts.ratingReminder(m, NOM, 14));
        map.put("ratingReminderGrouped une personne", NotificationTexts.ratingReminderGrouped(m, 99, List.of(NOM)));
        map.put("ratingReminderGrouped deux personnes",
                NotificationTexts.ratingReminderGrouped(m, 99, List.of(NOM, NOM)));
        map.put("ratingReminderGrouped trois personnes et plus",
                NotificationTexts.ratingReminderGrouped(m, 99, java.util.Collections.nCopies(99, NOM)));
        map.put("deliveryNoShowForSender", NotificationTexts.deliveryNoShowForSender(m));
        map.put("deliveryNoShowForTraveler", NotificationTexts.deliveryNoShowForTraveler(m));
        map.put("deliveryRetryAppointmentForTraveler", NotificationTexts.deliveryRetryAppointmentForTraveler(m));
        map.put("parcelUnclaimedForSender", NotificationTexts.parcelUnclaimedForSender(m));
        map.put("parcelUnclaimedForTraveler", NotificationTexts.parcelUnclaimedForTraveler(m));
        map.put("parcelUnclaimedForSender espèces", NotificationTexts.parcelUnclaimedForSender(m, true));
        map.put("parcelUnclaimedForTraveler espèces", NotificationTexts.parcelUnclaimedForTraveler(m, true));
        map.put("parcelReturnedForSender", NotificationTexts.parcelReturnedForSender(m));
        map.put("parcelReturnedForTraveler", NotificationTexts.parcelReturnedForTraveler(m));
        map.put("returnDeadlineWarningForSender", NotificationTexts.returnDeadlineWarningForSender(m));
        map.put("returnDeadlineWarningForTraveler", NotificationTexts.returnDeadlineWarningForTraveler(m));
        map.put("parcelReturnRequired", NotificationTexts.parcelReturnRequired(m));
        map.put("parcelReturnRequiredWithRematch 1", NotificationTexts.parcelReturnRequiredWithRematch(m, 1));
        map.put("parcelReturnRequiredWithRematch 12", NotificationTexts.parcelReturnRequiredWithRematch(m, 12));
        map.put("parcelReturnToSender", NotificationTexts.parcelReturnToSender(m, java.time.LocalDate.of(2026, 9, 30)));
        map.put("returnDeadlineExpired", NotificationTexts.returnDeadlineExpired(m));
        map.put("disputeOpenedForSender", NotificationTexts.disputeOpenedForSender(m));
        map.put("disputeOpenedForTraveler", NotificationTexts.disputeOpenedForTraveler(m));
        map.put("cardExpired", NotificationTexts.cardExpired(m, "Visa", "4242"));
        map.put("nightDigest 1", NotificationTexts.nightDigest(m, 1));
        map.put("nightDigest 128", NotificationTexts.nightDigest(m, 128));
        map.put("disputeResolved", NotificationTexts.disputeResolved(m));
        // Délai de contestation à trois chiffres : le réglage n'est pas borné.
        map.put("senderNoShowReported", NotificationTexts.senderNoShowReported(m, 168));
        map.put("senderNoShowWithdrawn", NotificationTexts.senderNoShowWithdrawn(m));
        map.put("noShowConfirmedHandover", NotificationTexts.noShowConfirmedHandover(m));
        map.put("noShowConfirmedDelivery", NotificationTexts.noShowConfirmedDelivery(m));
        map.put("noShowRejected", NotificationTexts.noShowRejected(m));
        map.put("bidNegotiationProposal", NotificationTexts.bidNegotiationProposal(m, "1250.50"));
        map.put("bidNegotiationCounter", NotificationTexts.bidNegotiationCounter(m, "1250.50", 3));
        map.put("bidNegotiationAccepted", NotificationTexts.bidNegotiationAccepted(m, "1250.50"));
        // Espèces à la livraison (shopping lot 4) : montant en F CFA à sept chiffres, le plus long réaliste.
        String cashAmount = NotificationTexts.amount(new BigDecimal("1250000"), "XOF");
        map.put("bidNegotiationProposal espèces", NotificationTexts.bidNegotiationProposal(m, cashAmount, true));
        map.put("bidNegotiationCounter espèces", NotificationTexts.bidNegotiationCounter(m, cashAmount, 12, true));
        map.put("bidNegotiationAccepted espèces", NotificationTexts.bidNegotiationAccepted(m, cashAmount, true));
        map.put("bidNegotiationCommissionDue", NotificationTexts.bidNegotiationCommissionDue(m, NOM));
        map.put("bidNegotiationCommissionDue sans nom", NotificationTexts.bidNegotiationCommissionDue(m, null));
        map.put("bidNegotiationPaymentReceived", NotificationTexts.bidNegotiationPaymentReceived(m));
        map.put("bidNegotiationClosed", NotificationTexts.bidNegotiationClosed(m));
        map.put("bidNegotiationExpired", NotificationTexts.bidNegotiationExpired(m));
        map.put("negotiationStarted", NotificationTexts.negotiationStarted(m, MONTANT, "XOF"));
        map.put("negotiationCounter", NotificationTexts.negotiationCounter(m, MONTANT, "XOF", 3));
        map.put("negotiationAwaitingTrip", NotificationTexts.negotiationAwaitingTrip(m, MONTANT, "XOF"));
        map.put("negotiationAwaitingPayment", NotificationTexts.negotiationAwaitingPayment(m, MONTANT, "XOF"));
        map.put("negotiationTripChanged", NotificationTexts.negotiationTripChanged(m));
        map.put("commissionPending", NotificationTexts.commissionPending(m, MONTANT, "XOF"));
        map.put("commissionDeclined", NotificationTexts.commissionDeclined(m));
        map.put("depositPendingSender", NotificationTexts.depositPendingSender(m, MONTANT, "XOF"));
        map.put("depositPendingTraveler", NotificationTexts.depositPendingTraveler(m));
        map.put("depositReverted deposit-failed", NotificationTexts.depositReverted(m, "deposit-failed"));
        map.put("depositReverted deposit-expired", NotificationTexts.depositReverted(m, "deposit-expired"));
        map.put("depositReverted sender-cancelled", NotificationTexts.depositReverted(m, "sender-cancelled"));
        map.put("commissionExpiredForTraveler", NotificationTexts.commissionExpiredForTraveler(m));
        map.put("commissionExpiredForSender", NotificationTexts.commissionExpiredForSender(m));
        map.put("requestAcceptedForTraveler", NotificationTexts.requestAcceptedForTraveler(m, MONTANT, "XOF"));
        map.put("requestAcceptedForSender", NotificationTexts.requestAcceptedForSender(m, MONTANT, "XOF"));
        map.put("requestExpired", NotificationTexts.requestExpired(m));
        map.put("negotiationReminder", NotificationTexts.negotiationReminder(m, NOM));
        map.put("negotiationEnded", NotificationTexts.negotiationEnded(m, NOM));
        map.put("negotiationExpired", NotificationTexts.negotiationExpired(m));
        map.put("packageMatch", NotificationTexts.packageMatch(m, DEPART, ARRIVEE));
        String autreTrajet = DEPART + " → " + ARRIVEE;
        map.put("negotiationStarted autre ville", NotificationTexts.negotiationStarted(m, MONTANT, "EUR", autreTrajet));
        map.put("negotiationAwaitingPayment autre ville",
                NotificationTexts.negotiationAwaitingPayment(m, MONTANT, "EUR", autreTrajet));
        map.put("negotiationTripChanged autre ville", NotificationTexts.negotiationTripChanged(m, autreTrajet));
        map.put("packageMatchNearby", NotificationTexts.packageMatchNearby(m, DEPART, ARRIVEE));
        map.put("travelerInvite", NotificationTexts.travelerInvite(m, NOM, DEPART, ARRIVEE));
        map.put("senderInvite", NotificationTexts.senderInvite(m, NOM, DEPART, ARRIVEE));
        map.put("travelerNewAnnouncement", NotificationTexts.travelerNewAnnouncement(m, NOM, DEPART, ARRIVEE));
        map.put("corridorAlertTrip", NotificationTexts.corridorAlertTrip(m, DEPART, ARRIVEE));
        map.put("corridorAlertDigest trajets 99", NotificationTexts.corridorAlertDigest(m, true, 99, DEPART, ARRIVEE));
        map.put("corridorAlertDigest trajets 999", NotificationTexts.corridorAlertDigest(m, true, 999, DEPART, ARRIVEE));
        map.put("corridorAlertDigest colis 99", NotificationTexts.corridorAlertDigest(m, false, 99, DEPART, ARRIVEE));
        map.put("corridorAlertDigest 1", NotificationTexts.corridorAlertDigest(m, true, 1, DEPART, ARRIVEE));
        for (AnnouncementRemovalReason reason : AnnouncementRemovalReason.values()) {
            map.put("announcementRemoved " + reason, NotificationTexts.announcementRemoved(m, reason.name()));
            map.put("packageRequestRemoved " + reason, NotificationTexts.packageRequestRemoved(m, reason.name()));
        }
        map.put("capacityFree", NotificationTexts.capacityFree(m, POIDS, 48, DEPART, ARRIVEE));
        map.put("lastMinuteOffer", NotificationTexts.lastMinuteOffer(m, 24, DEPART + " → " + ARRIVEE));
        map.put("loyalSender", NotificationTexts.loyalSender(m, NOM, DEPART, ARRIVEE));
        map.put("paymentReleased", NotificationTexts.paymentReleased(m, "12500,00 €"));
        map.put("mobileMoneyPayoutSent", NotificationTexts.mobileMoneyPayoutSent(m, NotificationTexts.amount(MONTANT, "XOF")));
        // Versement au dépôt (colis bateau payé au dépôt) : mêmes caps que le versement à la livraison.
        map.put("paymentReleasedAtDeposit", NotificationTexts.paymentReleasedAtDeposit(m, "12500,00 €"));
        map.put("mobileMoneyPayoutSentAtDeposit", NotificationTexts.mobileMoneyPayoutSentAtDeposit(m,
                NotificationTexts.amount(MONTANT, "XOF")));
        map.put("depositPaidForSender", NotificationTexts.depositPaidForSender(m));
        map.put("mobileMoneyPaymentConfirmed", NotificationTexts.mobileMoneyPaymentConfirmed(m));
        map.put("mobileMoneyPaymentReceived", NotificationTexts.mobileMoneyPaymentReceived(m));
        map.put("mobileMoneyPaymentPending", NotificationTexts.mobileMoneyPaymentPending(m));
        map.put("mobileMoneyPaymentFailed", NotificationTexts.mobileMoneyPaymentFailed(m));
        map.put("mobileMoneyPaymentExpired", NotificationTexts.mobileMoneyPaymentExpired(m));
        map.put("mobileMoneyPaymentExpiredForTraveler", NotificationTexts.mobileMoneyPaymentExpiredForTraveler(m));
        map.put("bidCancelledBeforePaymentForTraveler kg", NotificationTexts.bidCancelledBeforePaymentForTraveler(m, true));
        map.put("bidCancelledBeforePaymentForTraveler", NotificationTexts.bidCancelledBeforePaymentForTraveler(m, false));
        map.put("gpProApproved", NotificationTexts.gpProApproved(m));
        map.put("gpProRejected", NotificationTexts.gpProRejected(m));
        map.put("gpProRevoked", NotificationTexts.gpProRevoked(m));
        map.put("vitrinePosterApproved", NotificationTexts.vitrinePosterApproved(m));
        for (com.yadony.api.vitrine.VitrinePosterRejectReason r
                : com.yadony.api.vitrine.VitrinePosterRejectReason.values()) {
            map.put("vitrinePosterRejected " + r.name(), NotificationTexts.vitrinePosterRejected(m,
                    m.get("vitrine.poster.reject-reason." + r.name())));
        }
        map.put("travelerStatusConfirmation", NotificationTexts.travelerStatusConfirmation(m));
        map.put("taxInfoRequest", NotificationTexts.taxInfoRequest(m));
        map.put("taxInfoReminder", NotificationTexts.taxInfoReminder(m));
        map.put("taxResidenceRequest", NotificationTexts.taxResidenceRequest(m));
        map.put("taxStatement", NotificationTexts.taxStatement(m, 2026));
        map.put("kycVerified", NotificationTexts.kycVerified(m));
        map.put("kycActionRequired", NotificationTexts.kycActionRequired(m));
        map.put("kycReset", NotificationTexts.kycReset(m));
        map.put("kycRevoked", NotificationTexts.kycRevoked(m));
        map.put("stripeOnboardingIncomplete", NotificationTexts.stripeOnboardingIncomplete(m));
        map.put("cardExpiring", NotificationTexts.cardExpiring(m, "American Express", "1234"));
        map.put("cardExpiring sans marque", NotificationTexts.cardExpiring(m, null, null));
        map.put("accountSuspended", NotificationTexts.accountSuspended(m));
        map.put("accountDeletionCancelledByAdmin", NotificationTexts.accountDeletionCancelledByAdmin(m));
        map.put("messagingMuted", NotificationTexts.messagingMuted(m));
        map.put("adminWarning", NotificationTexts.adminWarning(m, null));
        map.put("reportResolved", NotificationTexts.reportResolved(m));
        // Plafond d'un ajustement : 500 € d'équivalent, soit au plus 6 chiffres + symbole.
        String pireMontant = com.yadony.api.payments.wallet.WalletAmountText.format(new BigDecimal("99999.99"), "CAD");
        map.put("walletAdjustedByAdmin crédit", NotificationTexts.walletAdjustedByAdmin(m, true, pireMontant));
        map.put("walletAdjustedByAdmin débit", NotificationTexts.walletAdjustedByAdmin(m, false, pireMontant));
        // Recharge mobile money : montant XOF à huit chiffres (bien au-delà des plafonds
        // opérateurs), chaque libellé d'opérateur connu et un code inconnu rendu tel quel.
        String pireRecharge = com.yadony.api.payments.wallet.WalletAmountText.format(new BigDecimal("10000000"), "XOF");
        for (String provider : new String[] {"ORANGE_SEN", "WAVE_CIV", "MTN_MOMO_CMR", "FREE_SEN", "MOOV_BEN",
                "AIRTEL_COD", "VODACOM_MPESA_COD", null}) {
            map.put("walletTopupConfirmed " + provider, NotificationTexts.walletTopupConfirmed(m, pireRecharge,
                    com.yadony.api.payments.pawapay.PawapayProviders.label(provider)));
        }
        for (String code : TOPUP_FAILURE_CODES) {
            map.put("walletTopupFailed " + code, NotificationTexts.walletTopupFailed(m, pireRecharge, code));
        }
        // Frais d'annulation : brut plafonné à 30 € (19 678 F CFA au plus), remboursé au pire cas des montants.
        String pireFrais = com.yadony.api.payments.wallet.WalletAmountText.format(new BigDecimal("19678"), "XOF");
        String pireRendu = com.yadony.api.payments.wallet.WalletAmountText.format(new BigDecimal("999999"), "XOF");
        map.put("cancellationFeeRetained", NotificationTexts.cancellationFeeRetained(m, false, pireFrais, pireRendu));
        map.put("cancellationFeeRetained absence", NotificationTexts.cancellationFeeRetained(m, true, pireFrais,
                pireRendu));
        map.put("cancellationFeeRetained cad", NotificationTexts.cancellationFeeRetained(m, false, pireMontant,
                pireMontant));
        map.put("cancellationFeeRetained absence cad", NotificationTexts.cancellationFeeRetained(m, true, pireMontant,
                pireMontant));
        map.put("cancellationFeePaidOut", NotificationTexts.cancellationFeePaidOut(m, pireFrais));
        map.put("cancellationFeePaidOut cad", NotificationTexts.cancellationFeePaidOut(m, pireMontant));
        map.put("bankPayoutPaid montant", NotificationTexts.bankPayoutPaid(m, pireMontant));
        map.put("bankPayoutPaid sans-montant", NotificationTexts.bankPayoutPaid(m, ""));
        map.put("bankPayoutFailed", NotificationTexts.bankPayoutFailed(m));
        String pireBrut = com.yadony.api.payments.wallet.WalletAmountText.format(new BigDecimal("196787"), "XOF");
        java.time.ZonedDateTime limite = java.time.ZonedDateTime.of(2026, 10, 19, 23, 59, 0, 0,
                java.time.ZoneId.of("Africa/Dakar"));
        map.put("bidSupplementRequested", NotificationTexts.bidSupplementRequested(m, pireMontant, limite));
        map.put("bidSupplementRequested xof", NotificationTexts.bidSupplementRequested(m, pireBrut, limite));
        map.put("bidSupplementPaid", NotificationTexts.bidSupplementPaid(m, pireMontant, false));
        map.put("bidSupplementPaid espèces", NotificationTexts.bidSupplementPaid(m, pireMontant, true));
        map.put("bidSupplementDeclined", NotificationTexts.bidSupplementDeclined(m));
        map.put("bidSupplementExpiredForTraveler", NotificationTexts.bidSupplementExpiredForTraveler(m));
        map.put("bidSupplementExpiredForSender", NotificationTexts.bidSupplementExpiredForSender(m));
        map.put("bidSupplementWithdrawn", NotificationTexts.bidSupplementWithdrawn(m));
        map.put("bidSupplementRefunded", NotificationTexts.bidSupplementRefunded(m, pireMontant, false));
        map.put("bidSupplementRefunded commission", NotificationTexts.bidSupplementRefunded(m, pireMontant, true));
        map.put("bidSupplementPaidOut", NotificationTexts.bidSupplementPaidOut(m, pireMontant));
        // Mois à l'abréviation la plus longue (« sept. », « févr. ») et heure à deux chiffres : pire cas de la date.
        java.time.ZonedDateTime limiteLongue = java.time.ZonedDateTime.of(2026, 9, 28, 23, 59, 0, 0,
                java.time.ZoneId.of("Africa/Dakar"));
        map.put("bidAmendmentRequested", NotificationTexts.bidAmendmentRequested(m, pireMontant, limiteLongue));
        map.put("bidAmendmentRequested xof", NotificationTexts.bidAmendmentRequested(m, pireBrut, limiteLongue));
        map.put("bidAmendmentReminder", NotificationTexts.bidAmendmentReminder(m));
        map.put("bidAmendmentAcceptedPayNow", NotificationTexts.bidAmendmentAcceptedPayNow(m));
        map.put("bidAmendmentAcceptedCard", NotificationTexts.bidAmendmentAcceptedCard(m));
        map.put("bidAmendmentAcceptedCash", NotificationTexts.bidAmendmentAcceptedCash(m));
        map.put("bidAmendmentAccepted", NotificationTexts.bidAmendmentAccepted(m));
        map.put("bidAmendmentDeclined", NotificationTexts.bidAmendmentDeclined(m, false));
        map.put("bidAmendmentDeclined carte", NotificationTexts.bidAmendmentDeclined(m, true));
        map.put("bidAmendmentExpiredForSender", NotificationTexts.bidAmendmentExpiredForSender(m, false, false));
        map.put("bidAmendmentExpiredForSender carte", NotificationTexts.bidAmendmentExpiredForSender(m, false, true));
        map.put("bidAmendmentExpiredForSender impayée", NotificationTexts.bidAmendmentExpiredForSender(m, true, false));
        map.put("bidAmendmentExpiredForTraveler", NotificationTexts.bidAmendmentExpiredForTraveler(m, false));
        map.put("bidAmendmentExpiredForTraveler impayée", NotificationTexts.bidAmendmentExpiredForTraveler(m, true));
        map.put("bidAmendmentCancelledCaptureForSender", NotificationTexts.bidAmendmentCancelledCaptureForSender(m));
        map.put("bidAmendmentCancelledCommissionForSender",
                NotificationTexts.bidAmendmentCancelledCommissionForSender(m));
        map.put("bidAmendmentCancelledForTraveler", NotificationTexts.bidAmendmentCancelledForTraveler(m));
        map.put("bidAmendmentCancelledBySenderForTraveler",
                NotificationTexts.bidAmendmentCancelledBySenderForTraveler(m));
        map.put("bidAmendmentCancelledCaptureForTraveler",
                NotificationTexts.bidAmendmentCancelledCaptureForTraveler(m));
        map.put("bidAmendmentCancelledCommissionForTraveler",
                NotificationTexts.bidAmendmentCancelledCommissionForTraveler(m));
        map.put("bidAmendmentNotBrought", NotificationTexts.bidAmendmentNotBrought(m, false));
        map.put("bidAmendmentNotBrought remboursé", NotificationTexts.bidAmendmentNotBrought(m, true));
        map.put("bidAmendmentRefunded", NotificationTexts.bidAmendmentRefunded(m, pireMontant, false));
        map.put("bidAmendmentRefunded commission", NotificationTexts.bidAmendmentRefunded(m, pireMontant, true));
        map.put("referralRewardAvailable", NotificationTexts.referralRewardAvailable(m, NOM));
        map.put("referralRewardAvailable sans prénom", NotificationTexts.referralRewardAvailable(m, null));
        map.put("wheelReady", NotificationTexts.wheelReady(m));
        map.put("supportReply", NotificationTexts.supportReply(m));
        map.put("supportStarted", NotificationTexts.supportStarted(m,
                "Votre vérification d'identité doit être refaite avant votre prochain envoi vers Dakar"));
        map.put("supportStarted court", NotificationTexts.supportStarted(m, "Compte"));
        map.put("supportStarted sans sujet", NotificationTexts.supportStarted(m, "  "));
        map.put("recipientParcelIncoming", NotificationTexts.recipientParcelIncoming(m, NOM, DEPART, ARRIVEE));
        map.put("recipientParcelIncoming sans trajet", NotificationTexts.recipientParcelIncoming(m, NOM, null, null));
        map.put("recipientParcelIncoming sans prénom", NotificationTexts.recipientParcelIncoming(m, " ", DEPART, ARRIVEE));
        map.put("recipientParcelDeparted", NotificationTexts.recipientParcelDeparted(m));
        map.put("recipientParcelAtDepartureStore", NotificationTexts.recipientParcelAtDepartureStore(m));
        map.put("recipientParcelArrived", NotificationTexts.recipientParcelArrived(m, ARRIVEE));
        map.put("recipientParcelArrived sans ville", NotificationTexts.recipientParcelArrived(m, null));
        map.put("recipientParcelDelivered", NotificationTexts.recipientParcelDelivered(m));
        map.put("recipientConfirmed", NotificationTexts.recipientConfirmed(m, NOM));
        map.put("recipientConfirmed sans prénom", NotificationTexts.recipientConfirmed(m, null));
        map.put("recipientDeclined", NotificationTexts.recipientDeclined(m));
        map.put("recipientDeclinedToTraveler", NotificationTexts.recipientDeclinedToTraveler(m));
        map.put("recipientReplacementRequested", NotificationTexts.recipientReplacementRequested(m));
        map.put("recipientWithdrawnToSender", NotificationTexts.recipientWithdrawnToSender(m, NOM));
        map.put("recipientWithdrawnToSender sans prénom", NotificationTexts.recipientWithdrawnToSender(m, null));
        map.put("recipientWithdrawnToTraveler", NotificationTexts.recipientWithdrawnToTraveler(m, NOM));
        map.put("recipientParcelCancelled", NotificationTexts.recipientParcelCancelled(m));
        map.put("recipientParcelRescheduled", NotificationTexts.recipientParcelRescheduled(m));
        map.put("recipientParcelReassigned", NotificationTexts.recipientParcelReassigned(m));
        map.put("recipientChanged", NotificationTexts.recipientChanged(m));
        map.put("recipientPickupUpdated", NotificationTexts.recipientPickupUpdated(m));
        map.put("recipientParcelAnnounced", NotificationTexts.recipientParcelAnnounced(m, NOM));
        map.put("recipientParcelAnnounced sans prénom", NotificationTexts.recipientParcelAnnounced(m, null));
        map.put("callMissed", NotificationTexts.callMissed(m, NOM));
        map.put("callMissed sans prénom", NotificationTexts.callMissed(m, null));
        map.put("tripSpaceFreed", NotificationTexts.tripSpaceFreed(m, DEPART, ARRIVEE));
        map.put("recipientInvitation", NotificationTexts.recipientInvitation(m, NOM));
        map.put("recipientInvitation sans prénom", NotificationTexts.recipientInvitation(m, " "));
        map.put("recipientInvitationAccepted", NotificationTexts.recipientInvitationAccepted(m, NOM));
        map.put("recipientInvitationAccepted sans prénom", NotificationTexts.recipientInvitationAccepted(m, null));
        map.put("recipientInvitationRemoved", NotificationTexts.recipientInvitationRemoved(m, NOM));
        map.put("recipientInvitationRemoved sans prénom", NotificationTexts.recipientInvitationRemoved(m, null));
        // Pseudo de 20 caractères au maximum, préfixé de « @ ».
        map.put("recipientInvitationDeclined", NotificationTexts.recipientInvitationDeclined(m, "@awa.diallo.longname1"));
        return map;
    }

    @ParameterizedTest
    @MethodSource("deuxLangues")
    void titlesFitOnOneLineAndBodiesOnTwo(Messages m) {
        List<String> depassements = new ArrayList<>();
        pireCas(m).forEach((nom, t) -> {
            if (t.title() == null || t.title().length() > NotificationCaps.TITLE_MAX)
                depassements.add(nom + " : titre " + (t.title() == null ? "nul" : t.title().length() + " « " + t.title() + " »"));
            if (t.body() == null || t.body().length() > NotificationCaps.BODY_MAX)
                depassements.add(nom + " : corps " + (t.body() == null ? "nul" : t.body().length() + " « " + t.body() + " »"));
        });
        assertThat(depassements).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("deuxLangues")
    void noDashNoArrowNoTutoiement(Messages m) {
        pireCas(m).forEach((nom, t) -> {
            String tout = t.title() + " " + t.body();
            assertThat(tout).as(nom).doesNotContain("—").doesNotContain("→").doesNotContain("...");
            assertThat(tout).as(nom + " (tutoiement)").doesNotContainIgnoringCase("tu as ").doesNotContain("N'oublie");
        });
    }

    @ParameterizedTest
    @MethodSource("deuxLangues")
    void noCityInTitles(Messages m) {
        pireCas(m).forEach((nom, t) ->
                assertThat(t.title()).as(nom).doesNotContain(DEPART).doesNotContain(ARRIVEE));
    }

    @ParameterizedTest
    @MethodSource("deuxLangues")
    void textsRespectCaps(Messages m) {
        for (NotificationText t : List.of(NotificationTexts.tripDeparturePrompt(m),
                NotificationTexts.tripArrivalPrompt(m))) {
            assertThat(t.title()).isNotBlank().hasSizeLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
            assertThat(t.body()).isNotBlank().hasSizeLessThanOrEqualTo(NotificationCaps.BODY_MAX);
            assertThat(t.title() + t.body()).doesNotContain("—").doesNotContain("→");
        }
    }

    @Test
    void packageMatchNearby_namesTheCitiesOfTheRequest() {
        var fr = NotificationTexts.packageMatchNearby(TestMessages.fr(), "Paris", "Thiès");
        assertThat(fr.title()).isEqualTo("Un colis sur votre route");
        assertThat(fr.body()).isEqualTo("Paris vers Thiès : proposez votre trajet.");
        var en = NotificationTexts.packageMatchNearby(TestMessages.en(), "Paris", "Thiès");
        assertThat(en.title()).isEqualTo("A parcel on your way");
        assertThat(en.body()).isEqualTo("Paris to Thiès: offer your trip.");
    }

    @Test
    void namesAreShortenedAndCitiesNeverAre() {
        var fr = TestMessages.fr();
        var en = TestMessages.en();
        var t = NotificationTexts.travelerInvite(fr, "Mohammed Abdoulaye Diallo", DEPART, ARRIVEE);
        assertThat(t.body()).startsWith("Mohammed A. propose ").contains(DEPART).contains(ARRIVEE);
        var tEn = NotificationTexts.travelerInvite(en, "Mohammed Abdoulaye Diallo", DEPART, ARRIVEE);
        assertThat(tEn.body()).startsWith("Mohammed A. offers ").contains(DEPART).contains(ARRIVEE);

        assertThat(NotificationTexts.newBid(fr, "Karim Traoré", new BigDecimal("12.0"), "Paris → Dakar").body())
                .isEqualTo("Karim T., 12 kg, Paris vers Dakar.");
        assertThat(NotificationTexts.newBid(en, "Karim Traoré", new BigDecimal("12.0"), "Paris → Dakar").body())
                .isEqualTo("Karim T., 12 kg, Paris to Dakar.");
    }

    // FLUTTER-G1 : le code bloqué après trop d'essais ne se débloque qu'avec un nouveau
    // code, que seul l'expéditeur génère. Le texte doit le dire, pas inviter à patienter.
    @Test
    void confirmationCodeBlocked_tellsSenderToGenerateANewCode() {
        var fr = NotificationTexts.confirmationCodeBlocked(TestMessages.fr());
        var en = NotificationTexts.confirmationCodeBlocked(TestMessages.en());
        assertThat(fr.title()).isEqualTo("Code de retrait bloqué");
        assertThat(fr.body()).contains("Trop d'essais").contains("nouveau code");
        assertThat(en.title()).isEqualTo("Pickup code blocked");
        assertThat(en.body()).contains("new code");
    }

    // FLUTTER-G2 : le voyageur demande un nouveau code ; l'expéditeur doit comprendre
    // qu'il lui revient de le générer.
    @Test
    void confirmationCodeRequested_asksSenderToGenerateTheCode() {
        var fr = NotificationTexts.confirmationCodeRequested(TestMessages.fr());
        var en = NotificationTexts.confirmationCodeRequested(TestMessages.en());
        assertThat(fr.title()).isEqualTo("Nouveau code demandé");
        assertThat(fr.body()).isEqualTo("Le voyageur demande un nouveau code de retrait. Générez-le maintenant.");
        assertThat(en.title()).isEqualTo("New code requested");
        assertThat(en.body()).contains("new pickup code").contains("Generate");
    }

    @Test
    void senderInvite_namesSenderAndCorridor() {
        var fr = TestMessages.fr();
        var text = NotificationTexts.senderInvite(fr, "Awa Koné", "Divo", "Annemasse");
        assertThat(text.title()).isEqualTo("Un expéditeur vous invite");
        assertThat(text.body()).startsWith("Awa K. : colis Divo vers Annemasse");
        assertThat(text.body()).doesNotContain("—");
        assertThat(text.body()).doesNotContain("→");

        var en = TestMessages.en();
        var textEn = NotificationTexts.senderInvite(en, "Awa Koné", "Divo", "Annemasse");
        assertThat(textEn.title()).isEqualTo("A sender invites you");
        assertThat(textEn.body()).isEqualTo("Awa K.: parcel from Divo to Annemasse.");
    }

    @Test
    void recipientInvitationTexts_bothLanguages() {
        var fr = TestMessages.fr();
        var en = TestMessages.en();
        assertThat(NotificationTexts.recipientInvitation(fr, "Awa")).isEqualTo(new NotificationText(
                "Nouvelle demande", "Awa veut vous ajouter à ses destinataires Yadony."));
        assertThat(NotificationTexts.recipientInvitationAccepted(fr, "Fatou")).isEqualTo(new NotificationText(
                "Destinataire ajouté", "Fatou a accepté : ses colis lui seront rattachés."));
        assertThat(NotificationTexts.recipientParcelAnnounced(fr, "Awa")).isEqualTo(new NotificationText(
                "Un colis arrive", "Awa vous envoie un colis. Suivez-le dans l'app."));
        assertThat(NotificationTexts.recipientInvitation(en, null).body())
                .isEqualTo("A sender wants to add you to their Yadony recipients.");
        assertThat(NotificationTexts.recipientInvitationAccepted(en, null).body()).startsWith("The recipient accepted");
        assertThat(NotificationTexts.recipientParcelAnnounced(en, "Awa").title()).isEqualTo("A parcel is coming");
        assertThat(NotificationTexts.recipientInvitationRemoved(fr, "Awa")).isEqualTo(new NotificationText(
                "Destinataires Yadony", "Awa ne vous compte plus parmi ses destinataires Yadony."));
        assertThat(NotificationTexts.recipientInvitationRemoved(en, null).body())
                .isEqualTo("A sender removed you from their Yadony recipients.");
        assertThat(NotificationTexts.recipientInvitationDeclined(fr, "@awa.diallo")).isEqualTo(new NotificationText(
                "Invitation non acceptée", "@awa.diallo n'a pas accepté votre invitation."));
        assertThat(NotificationTexts.recipientInvitationDeclined(en, "@awa.diallo")).isEqualTo(new NotificationText(
                "Invitation declined", "@awa.diallo didn't accept your invitation."));
    }

    @Test
    void newBid_nullSenderName_fallsBackToGenericSender() {
        var fr = TestMessages.fr();
        var en = TestMessages.en();
        assertThat(NotificationTexts.newBid(fr, null, POIDS, "Paris → Dakar").body())
                .startsWith("Un expéditeur, ");
        assertThat(NotificationTexts.newBid(en, null, POIDS, "Paris → Dakar").body())
                .startsWith("A sender, ");
        assertThat(NotificationTexts.newBid(fr, "  ", POIDS, "Paris → Dakar").body())
                .startsWith("Un expéditeur, ");
    }

    @Test
    void formattingHelpers() {
        var fr = TestMessages.fr();
        var en = TestMessages.en();
        assertThat(NotificationTexts.kg(fr, new BigDecimal("12.0"))).isEqualTo("12 kg");
        assertThat(NotificationTexts.kg(fr, new BigDecimal("12.50"))).isEqualTo("12,5 kg");
        assertThat(NotificationTexts.kg(en, new BigDecimal("12.50"))).isEqualTo("12.5 kg");
        assertThat(NotificationTexts.kg(en, new BigDecimal("12.0"))).isEqualTo("12 kg");
        // Montant dans SA devise, rendu du portefeuille (WalletAmountText) : décimales et
        // symbole du catalogue SupportedCurrency, milliers séparés par une espace insécable.
        // Les francs CFA n'ont pas de décimales. Montants inchangés quelle que soit la langue (D7).
        assertThat(NotificationTexts.amount(new BigDecimal("15000"), "XOF")).isEqualTo("15\u00A0000\u00A0F CFA");
        assertThat(NotificationTexts.amount(new BigDecimal("1250"), "XAF")).isEqualTo("1\u00A0250\u00A0FCFA");
        assertThat(NotificationTexts.amount(new BigDecimal("12.5"), "eur")).isEqualTo("12,50\u00A0€");
        assertThat(NotificationTexts.amount(new BigDecimal("1250.5"), "EUR")).isEqualTo("1\u00A0250,50\u00A0€");
        // Devise absente : euro, jamais le code d'une autre devise.
        assertThat(NotificationTexts.amount(new BigDecimal("45"), null)).isEqualTo("45,00\u00A0€");
        assertThat(NotificationTexts.amount(null, "XOF")).isEmpty();
        assertThat(NotificationTexts.mobileMoneyAmount(new BigDecimal("15000"), "XOF")).isEqualTo("15\u00A0000\u00A0F CFA");
        assertThat(NotificationTexts.corridorFromLabel(fr, "Paris → Dakar")).isEqualTo("Paris vers Dakar");
        assertThat(NotificationTexts.corridor(fr, "Paris", "Dakar")).isEqualTo("Paris vers Dakar");
        assertThat(NotificationTexts.corridorFromLabel(en, "Paris → Dakar")).isEqualTo("Paris to Dakar");
        assertThat(NotificationTexts.corridor(en, "Paris", "Dakar")).isEqualTo("Paris to Dakar");
    }

    @Test
    void bidLostWithRematch_pluralsInBothLanguages() {
        var fr = TestMessages.fr();
        var en = TestMessages.en();
        assertThat(NotificationTexts.bidLostWithRematch(fr, NotificationTexts.BidLoss.REFUSED, 0).body())
                .endsWith("0 voyageur alternatif proposé.");
        assertThat(NotificationTexts.bidLostWithRematch(fr, NotificationTexts.BidLoss.REFUSED, 1).body())
                .endsWith("1 voyageur alternatif proposé.");
        assertThat(NotificationTexts.bidLostWithRematch(fr, NotificationTexts.BidLoss.REFUSED, 2).body())
                .endsWith("2 voyageurs alternatifs proposés.");
        assertThat(NotificationTexts.bidLostWithRematch(en, NotificationTexts.BidLoss.REFUSED, 0).body())
                .endsWith("0 alternative travelers suggested.");
        assertThat(NotificationTexts.bidLostWithRematch(en, NotificationTexts.BidLoss.REFUSED, 1).body())
                .endsWith("1 alternative traveler suggested.");
        assertThat(NotificationTexts.bidLostWithRematch(en, NotificationTexts.BidLoss.REFUSED, 2).body())
                .endsWith("2 alternative travelers suggested.");
    }

    @Test
    void corridorAlertDigest_englishPlurals() {
        var en = TestMessages.en();
        var one = NotificationTexts.corridorAlertDigest(en, true, 1, "Paris", "Dakar");
        assertThat(one.title()).isEqualTo("1 trip for your alert");
        assertThat(one.body()).isEqualTo("Paris to Dakar: 1 trip matches.");

        var two = NotificationTexts.corridorAlertDigest(en, true, 2, "Paris", "Dakar");
        assertThat(two.title()).isEqualTo("2 trips for your alert");
        assertThat(two.body()).isEqualTo("Paris to Dakar: 2 trips match.");
    }

    @Test
    @DisplayName("FLUTTER-EK : report accepté, prénom de l'expéditeur, repli générique")
    void tripRescheduleKept_bothLanguages() {
        var fr = TestMessages.fr();
        var en = TestMessages.en();
        assertThat(NotificationTexts.tripRescheduleKept(fr, "Awa").title()).isEqualTo("Report accepté");
        assertThat(NotificationTexts.tripRescheduleKept(fr, "Awa").body())
                .isEqualTo("Awa garde son colis sur la nouvelle date.");
        assertThat(NotificationTexts.tripRescheduleKept(fr, " ").body())
                .isEqualTo("Un expéditeur garde son colis sur la nouvelle date.");
        assertThat(NotificationTexts.tripRescheduleKept(en, "Awa").title()).isEqualTo("Reschedule accepted");
        assertThat(NotificationTexts.tripRescheduleKept(en, "Awa").body())
                .isEqualTo("Awa is keeping their parcel on the new date.");
        assertThat(NotificationTexts.tripRescheduleKept(en, null).body())
                .isEqualTo("A sender is keeping their parcel on the new date.");
    }

    @Test
    void recipientTexts_bothLanguages() {
        var fr = TestMessages.fr();
        var en = TestMessages.en();
        assertThat(NotificationTexts.recipientParcelIncoming(fr, "Awa", "Paris", "Dakar").body())
                .isEqualTo("Awa : colis Paris vers Dakar.");
        assertThat(NotificationTexts.recipientParcelIncoming(en, "Awa", "Paris", "Dakar").body())
                .isEqualTo("Awa: parcel from Paris to Dakar.");
        assertThat(NotificationTexts.recipientParcelIncoming(fr, null, "Paris", "Dakar").body())
                .startsWith("Un expéditeur");
        assertThat(NotificationTexts.recipientParcelArrived(en, "Dakar").body())
                .isEqualTo("It is in Dakar. Have your pickup code ready.");
        assertThat(NotificationTexts.recipientConfirmed(fr, null).body()).startsWith("Le destinataire suit");
        assertThat(NotificationTexts.recipientConfirmed(en, "Fatou").body()).startsWith("Fatou tracks");
        assertThat(NotificationTexts.recipientDeclined(en).title()).isEqualTo("Check the recipient");
        assertThat(NotificationTexts.recipientParcelCancelled(fr).title()).isEqualTo("Envoi annulé");
        assertThat(NotificationTexts.recipientParcelCancelled(en).body())
                .isEqualTo("The planned transport of your parcel has been cancelled.");
        assertThat(NotificationTexts.recipientParcelRescheduled(fr).title()).isEqualTo("Nouvelles dates");
        assertThat(NotificationTexts.recipientParcelRescheduled(en).body())
                .isEqualTo("Your parcel's trip has new dates. See the details.");
        assertThat(NotificationTexts.recipientParcelReassigned(fr).title()).isEqualTo("Colis réattribué");
        assertThat(NotificationTexts.recipientParcelReassigned(fr).body())
                .isEqualTo("L'expéditeur a changé de destinataire : ce colis n'est plus pour vous.");
        assertThat(NotificationTexts.recipientParcelReassigned(en).title()).isEqualTo("Parcel reassigned");
        assertThat(NotificationTexts.recipientChanged(fr).title()).isEqualTo("Destinataire modifié");
        assertThat(NotificationTexts.recipientChanged(fr).body())
                .isEqualTo("L'expéditeur a changé le destinataire d'un colis. Voyez le détail.");
        assertThat(NotificationTexts.recipientChanged(en).body())
                .isEqualTo("The sender changed the recipient of a parcel. See the details.");
        assertThat(NotificationTexts.recipientPickupUpdated(fr).title()).isEqualTo("Retrait mis à jour");
        assertThat(NotificationTexts.recipientPickupUpdated(fr).body())
                .isEqualTo("Le voyageur a modifié les instructions de retrait de votre colis.");
        assertThat(NotificationTexts.recipientPickupUpdated(en).title()).isEqualTo("Pickup updated");
        assertThat(NotificationTexts.recipientPickupUpdated(en).body())
                .isEqualTo("The traveler has updated the pickup instructions for your parcel.");
    }

    @Test
    void bidRejectedWithReason_unknownReason_returnsNull() {
        assertThat(NotificationTexts.bidRejectedWithReason(TestMessages.fr(), null, false)).isNull();
        assertThat(NotificationTexts.bidRejectedWithReason(TestMessages.fr(), "Trop lourd", true)).isNull();
        assertThat(NotificationTexts.bidRejectedWithReason(TestMessages.en(), "NO_CAPACITY", true).body())
                .isEqualTo("The traveler declined: not enough room. Refund in progress.");
    }

    @Test
    void parcelReturnToSender_bothLanguages() {
        java.time.LocalDate deadline = java.time.LocalDate.of(2026, 10, 11);
        assertThat(NotificationTexts.parcelReturnToSender(TestMessages.fr(), deadline)).isEqualTo(new NotificationText(
                "L'expéditeur a annulé",
                "Rendez-lui le colis avant le 11 oct. et saisissez son code de retour."));
        assertThat(NotificationTexts.parcelReturnToSender(TestMessages.en(), deadline)).isEqualTo(new NotificationText(
                "The sender cancelled",
                "Return the parcel to them by Oct 11 and enter their return code."));
    }

    @Test
    void parcelReturnRequired_bothLanguages() {
        assertThat(NotificationTexts.parcelReturnRequired(TestMessages.fr())).isEqualTo(new NotificationText(
                "Colis à vous restituer",
                "Remboursement en cours. Le code de retour est dans le suivi du colis."));
        assertThat(NotificationTexts.parcelReturnRequired(TestMessages.en())).isEqualTo(new NotificationText(
                "Parcel to be returned",
                "Refund in progress. Your return code is in the parcel tracking."));
    }

    @Test
    void parcelReturnRequiredWithRematch_bothLanguages() {
        assertThat(NotificationTexts.parcelReturnRequiredWithRematch(TestMessages.fr(), 1)).isEqualTo(new NotificationText(
                "Colis à vous restituer", "Une fois votre colis récupéré, 1 trajet correspond à votre envoi."));
        assertThat(NotificationTexts.parcelReturnRequiredWithRematch(TestMessages.fr(), 4).body())
                .isEqualTo("Une fois votre colis récupéré, 4 trajets correspondent à votre envoi.");
        assertThat(NotificationTexts.parcelReturnRequiredWithRematch(TestMessages.en(), 1)).isEqualTo(new NotificationText(
                "Parcel to be returned", "Once you get your parcel back, 1 trip matches your shipment."));
        assertThat(NotificationTexts.parcelReturnRequiredWithRematch(TestMessages.en(), 4).body())
                .isEqualTo("Once you get your parcel back, 4 trips match your shipment.");
    }

    @Test
    void handoverExpired_bothLanguages() {
        assertThat(NotificationTexts.handoverExpired(TestMessages.fr(), false)).isEqualTo(new NotificationText(
                "Remise non effectuée", "Aucune remise confirmée : envoi annulé, sans pénalité."));
        assertThat(NotificationTexts.handoverExpired(TestMessages.fr(), true).body())
                .isEqualTo("Aucune remise confirmée : envoi annulé, commission rendue.");
        assertThat(NotificationTexts.handoverExpired(TestMessages.en(), false)).isEqualTo(new NotificationText(
                "Drop-off not completed", "No drop-off was confirmed: shipment cancelled, no penalty."));
        assertThat(NotificationTexts.handoverExpired(TestMessages.en(), true).body())
                .isEqualTo("No drop-off was confirmed: shipment cancelled, fee refunded.");
    }

    @Test
    void handoverDeadlinePassed_bothLanguages() {
        assertThat(NotificationTexts.handoverDeadlinePassed(TestMessages.fr())).isEqualTo(new NotificationText(
                "Date limite de dépôt passée", "La date limite de dépôt est passée : demande annulée."));
        assertThat(NotificationTexts.handoverDeadlinePassedRefunded(TestMessages.fr()).body())
                .isEqualTo("La date limite de dépôt est passée : demande annulée et remboursée.");
        assertThat(NotificationTexts.handoverDeadlinePassed(TestMessages.en())).isEqualTo(new NotificationText(
                "Drop-off deadline passed", "The drop-off deadline has passed: request cancelled."));
        assertThat(NotificationTexts.handoverDeadlinePassedRefunded(TestMessages.en()).body())
                .isEqualTo("The drop-off deadline has passed: request cancelled and refunded.");
    }

    @Test
    void cardAuthorizationExpired_bothLanguages() {
        assertThat(NotificationTexts.cardAuthorizationExpired(TestMessages.fr())).isEqualTo(new NotificationText(
                "Paiement par carte expiré", "Voyageur sans réponse : vous n'êtes pas débité. Refaites la demande."));
        assertThat(NotificationTexts.cardAuthorizationExpired(TestMessages.en())).isEqualTo(new NotificationText(
                "Card payment expired", "The traveler did not reply: you were not charged. Please resend."));
    }

    // Log prod du 19/10 : « Votre recharge de 2 000 F CFA avec MTN MoMo n'a pas abouti : Le
    // paiement n'a pas été validé sur votre téléphone. », 112 caractères pour un cap de 72.
    @Test
    void walletTopupFailed_shortReasonForEveryCode_bothLanguages() {
        String montant = com.yadony.api.payments.wallet.WalletAmountText.format(new BigDecimal("2000"), "XOF");
        assertThat(NotificationTexts.walletTopupFailed(TestMessages.fr(), montant, "not-approved")).isEqualTo(
                new NotificationText("Recharge non aboutie",
                        "Recharge de " + montant + " : paiement non validé sur le téléphone."));
        assertThat(NotificationTexts.walletTopupFailed(TestMessages.en(), montant, "other")).isEqualTo(
                new NotificationText("Top-up not completed", "Top-up of " + montant + ": payment declined by the operator."));
        assertThat(TOPUP_FAILURE_CODES).contains("insufficient-balance", "not-approved", "payer-limit-reached",
                "invalid-number", "provider-unavailable", "expired", "other");
        for (Messages m : List.of(TestMessages.fr(), TestMessages.en())) {
            for (String code : TOPUP_FAILURE_CODES) {
                String reason = m.get("notification.wallet-topup-failed.reason." + code);
                assertThat(reason).as(code).isNotBlank().doesNotStartWith("notification.").endsWith(".");
            }
        }
    }

    @Test
    void callMissedTexts_bothLanguages() {
        assertThat(NotificationTexts.callMissed(TestMessages.fr(), "Awa")).isEqualTo(new NotificationText(
                "Appel manqué", "Awa a essayé de vous appeler."));
        assertThat(NotificationTexts.callMissed(TestMessages.en(), "Awa")).isEqualTo(new NotificationText(
                "Missed call", "Awa tried to call you."));
    }

    @Test
    void referralWelcome_francais_prenomEtCode() {
        assertThat(NotificationTexts.referralWelcome(TestMessages.fr(), "Amina", "AMINA05", PRICE, 5)).isEqualTo(
                new NotificationText("Bienvenue sur Yadony",
                        "Vous avez été parrainé par Amina. Voici votre code AMINA05 : -5 % de réduction sur votre premier envoi."));
    }

    @Test
    void referralWelcome_anglais_prenomEtCode() {
        assertThat(NotificationTexts.referralWelcome(TestMessages.en(), "Amina", "AMINA05", PRICE, 5)).isEqualTo(
                new NotificationText("Welcome to Yadony",
                        "You were referred by Amina. Here is your code AMINA05: 5% off your first shipment."));
    }

    @Test
    void referralWelcome_blankReferrer_usesAnonymousBody() {
        for (String blank : new String[]{null, "", "  "}) {
            NotificationText fr = NotificationTexts.referralWelcome(TestMessages.fr(), blank, "AMINA05", PRICE, 5);
            assertThat(fr.body()).isEqualTo(
                    "Vous avez été parrainé. Voici votre code AMINA05 : -5 % de réduction sur votre premier envoi.")
                    .doesNotContain("null");
            NotificationText en = NotificationTexts.referralWelcome(TestMessages.en(), blank, "AMINA05", PRICE, 5);
            assertThat(en.body()).isEqualTo("You were referred. Here is your code AMINA05: 5% off your first shipment.")
                    .doesNotContain("null");
        }
    }

    @Test
    void referralWelcome_sansTiretCadratin_etTitreDansLeCap() {
        for (Messages m : new Messages[]{TestMessages.fr(), TestMessages.en()}) {
            for (PromoDiscountKind kind : new PromoDiscountKind[]{PRICE, FEE}) {
                NotificationText t = NotificationTexts.referralWelcome(m, "Kouassi-Konan Ahouansou", "AMINA05", kind, 100);
                assertThat(t.title()).hasSizeLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
                assertThat(t.title() + t.body()).doesNotContain("—").doesNotContain("{");
            }
        }
    }

    @Test
    void referralWelcome_remiseSurLesFrais_disJusquA() {
        assertThat(NotificationTexts.referralWelcome(TestMessages.fr(), "Amina", "AMINA80", FEE, 80)).isEqualTo(
                new NotificationText("Bienvenue sur Yadony", "Vous avez été parrainé par Amina. Voici votre code AMINA80 : "
                        + "jusqu'à -80 % sur les frais Yadony de votre premier envoi."));
        assertThat(NotificationTexts.referralWelcome(TestMessages.en(), "Amina", "AMINA80", FEE, 80)).isEqualTo(
                new NotificationText("Welcome to Yadony", "You were referred by Amina. Here is your code AMINA80: "
                        + "up to 80% off the Yadony fees on your first shipment."));
        assertThat(NotificationTexts.referralWelcome(TestMessages.fr(), null, "AMINA80", FEE, 80).body()).isEqualTo(
                "Vous avez été parrainé. Voici votre code AMINA80 : jusqu'à -80 % sur les frais Yadony de votre premier envoi.");
        assertThat(NotificationTexts.referralWelcome(TestMessages.en(), " ", "AMINA80", FEE, 80).body()).isEqualTo(
                "You were referred. Here is your code AMINA80: up to 80% off the Yadony fees on your first shipment.");
    }

    @Test
    void referralWelcome_pourcentageSuitLeCode() {
        assertThat(NotificationTexts.referralWelcome(TestMessages.fr(), "Amina", "AMINA12", PRICE, 12).body())
                .endsWith("-12 % de réduction sur votre premier envoi.");
        assertThat(NotificationTexts.referralWelcome(TestMessages.en(), "Amina", "AMINA12", PRICE, 12).body())
                .endsWith("12% off your first shipment.");
    }

    @Test
    void everyCatalogueEntryIsCoveredByTheWorstCase() {
        // kycVerificationReminder : textes produit plus longs que les caps push, testés à part (douze clés).
        // referralWelcome : texte produit (code + remise) plus long que le cap du corps, testé à part.
        Set<String> helpers = Set.of("corridor", "corridorFromLabel", "kg", "eur", "amount", "mobileMoneyAmount",
                "kycVerificationReminder", "referralWelcome");
        List<String> declared = new ArrayList<>();
        for (Method m : NotificationTexts.class.getDeclaredMethods()) {
            if (Modifier.isPublic(m.getModifiers()) && Modifier.isStatic(m.getModifiers())
                    && m.getReturnType() == NotificationText.class && !helpers.contains(m.getName())) {
                declared.add(m.getName());
            }
        }
        Set<String> couverts = new java.util.HashSet<>();
        for (String k : pireCas(TestMessages.fr()).keySet()) couverts.add(k.split(" ")[0]);
        assertThat(couverts).containsAll(declared);
    }

    @ParameterizedTest
    @MethodSource("deuxLangues")
    void taxStatementDetail_quatreTrimestresEtTotal_sansTiretNiMenace(Messages m) {
        String detail = NotificationTexts.taxStatementDetail(m, 2026, List.of(new long[]{95, 1, 5},
                new long[]{0, 0, 0}, new long[]{1250, 3, 63}, new long[]{12500, 12, 625}));
        assertThat(detail).contains("2026").contains("1250").contains("12500").contains("13845").contains("16")
                .contains("693").doesNotContain("—").doesNotContain("{");
        assertThat(detail).doesNotContainIgnoringCase("amende").doesNotContainIgnoringCase("penalty")
                .doesNotContainIgnoringCase("bloqu").doesNotContainIgnoringCase("block");
    }

    @Test
    void taxTexts_textesExacts() {
        assertThat(NotificationTexts.taxInfoRequest(TestMessages.fr())).isEqualTo(new NotificationText(
                "Informations fiscales",
                "Complétez vos informations fiscales dans le profil. Obligation légale."));
        // Pays inconnu : seul le pays est demandé, sans parler d'impôt.
        assertThat(NotificationTexts.taxResidenceRequest(TestMessages.fr())).isEqualTo(new NotificationText(
                "Votre pays de résidence", "Indiquez dans votre profil le pays où vous habitez."));
        assertThat(NotificationTexts.taxStatement(TestMessages.en(), 2026).title()).isEqualTo("Tax summary 2026");
        assertThat(NotificationTexts.taxStatement(TestMessages.fr(), 2026).title())
                .isEqualTo("Récapitulatif fiscal 2026");
    }

    @Test
    void firstActionReminder_pluralizesCount() {
        Messages m = TestMessages.fr();
        assertThat(NotificationTexts.firstActionReminder(m, "sender-trips", 1).body()).startsWith("1 trajet part ");
        assertThat(NotificationTexts.firstActionReminder(m, "sender-trips", 3).body()).startsWith("3 trajets partent ");
        assertThat(NotificationTexts.firstActionReminder(m, "traveler-packages", 2).body()).startsWith("2 colis attendent ");
        assertThat(NotificationTexts.firstActionReminder(m, "sender-none", 0).title()).isEqualTo("Soyez prévenu en premier");
    }

    @Test
    void bidNegotiationCommissionDue_namesSender_inBothLanguages() {
        NotificationText fr = NotificationTexts.bidNegotiationCommissionDue(TestMessages.fr(), "Mariama Diallo");
        assertThat(fr.title()).isEqualTo("Réglez la commission Yadony");
        assertThat(fr.body()).isEqualTo("Prix accepté avec Mariama D. : réglez la commission.");
        NotificationText en = NotificationTexts.bidNegotiationCommissionDue(TestMessages.en(), "Mariama");
        assertThat(en.title()).isEqualTo("Pay the Yadony service fee");
        assertThat(en.body()).isEqualTo("Price agreed with Mariama: pay the service fee.");
    }

    /** Écran verrouillé : ni montant, ni nom, ni adresse ; même texte pour un colis ordinaire et un achat en ligne. */
    @Test
    void bidNegotiationPaymentReceived_textesExacts_sansMontantNiNom() {
        assertThat(NotificationTexts.bidNegotiationPaymentReceived(TestMessages.fr())).isEqualTo(new NotificationText(
                "Transport payé", "L'expéditeur a payé le transport. Ouvrez le colis pour la suite."));
        assertThat(NotificationTexts.bidNegotiationPaymentReceived(TestMessages.en())).isEqualTo(new NotificationText(
                "Transport paid", "The sender paid for the transport. Open the parcel to continue."));
    }

    @Test
    void bidNegotiationCommissionDue_unknownSender_staysGeneric() {
        NotificationText sentinel = NotificationTexts.bidNegotiationCommissionDue(
                TestMessages.fr(), com.yadony.api.auth.UserEntity.UNKNOWN_DISPLAY_NAME);
        assertThat(sentinel.body()).isEqualTo("Prix accepté. Réglez la commission pour confirmer ce colis.");
        NotificationText blank = NotificationTexts.bidNegotiationCommissionDue(TestMessages.en(), " ");
        assertThat(blank.body()).isEqualTo("Price agreed. Pay the service fee to confirm this parcel.");
    }

    /** Relances de vérification d'identité : 12 libellés, au contenu défini par le produit (plus longs que les caps push). */
    @ParameterizedTest
    @MethodSource("deuxLangues")
    void kycVerificationReminder_douzeCles_sansTiretCadratinNiReserver(Messages m) {
        for (String reminderCase : new String[] {"incomplete", "rejected"}) {
            for (int attempt = 1; attempt <= 3; attempt++) {
                NotificationText t = NotificationTexts.kycVerificationReminder(m, reminderCase, attempt);
                String label = reminderCase + "." + attempt;
                assertThat(t.title()).as(label).isNotBlank().doesNotStartWith("notification.");
                assertThat(t.body()).as(label).isNotBlank().doesNotStartWith("notification.");
                for (String text : new String[] {t.title(), t.body()}) {
                    assertThat(text).as(label).doesNotContain("\u2014").doesNotContain("{0}");
                    assertThat(text.toLowerCase()).as(label).doesNotContain("réserv").doesNotContain("book");
                }
            }
        }
    }

    @Test
    void kycVerificationReminder_textesExacts() {
        assertThat(NotificationTexts.kycVerificationReminder(TestMessages.fr(), "rejected", 2)).isEqualTo(
                new NotificationText("Réessayez votre vérification",
                        "Une fois vérifié, vous pouvez publier et recevoir vos paiements. Vos documents ne sont "
                                + "jamais montrés aux autres membres."));
        assertThat(NotificationTexts.kycVerificationReminder(TestMessages.en(), "incomplete", 3)).isEqualTo(
                new NotificationText("Last reminder: your verification",
                        "A few minutes are enough to publish your trips or parcels and get paid. Your documents "
                                + "stay confidential."));
    }

    // ── Textes d'étape qui disent quoi faire ─────────────────────────────────

    @Test
    void confirmationCodeReady_withName() {
        assertThat(NotificationTexts.confirmationCodeReady(TestMessages.fr(), "Mamadou", false)).isEqualTo(
                new NotificationText("Envoyez le code de retrait",
                        "Donnez le code à Mamadou. Sans lui, rien n'est remis."));
    }

    @Test
    void confirmationCodeReady_withoutName() {
        var attendu = new NotificationText("Envoyez le code de retrait",
                "Donnez le code à votre destinataire. Sans lui, rien n'est remis.");
        assertThat(NotificationTexts.confirmationCodeReady(TestMessages.fr(), null, false)).isEqualTo(attendu);
        assertThat(NotificationTexts.confirmationCodeReady(TestMessages.fr(), "  ", false)).isEqualTo(attendu);
    }

    @Test
    void confirmationCodeReady_self() {
        assertThat(NotificationTexts.confirmationCodeReady(TestMessages.fr(), "Mamadou", true)).isEqualTo(
                new NotificationText("Colis remis, gardez le code",
                        "C'est vous qui retirez. Le voyageur vous demandera ce code."));
    }

    @Test
    void confirmationCodeReady_atDepartureStore_selfKeepsCodeForTheStore() {
        // Revue finale, point 8 : au magasin de départ, le colis n'est pas « remis » au voyageur.
        assertThat(NotificationTexts.confirmationCodeReadyAtStore(TestMessages.fr(), "Mamadou", true, true))
                .isEqualTo(new NotificationText("Colis reçu au magasin",
                        "Gardez votre code, le magasin d'arrivée vous le demandera."));
        assertThat(NotificationTexts.confirmationCodeReadyAtStore(TestMessages.en(), "Mamadou", true, true))
                .isEqualTo(new NotificationText("Received at the store",
                        "Keep your code, the arrival store will ask you for it."));
        // sans magasin d'arrivée, c'est le voyageur qui demandera le code
        assertThat(NotificationTexts.confirmationCodeReadyAtStore(TestMessages.fr(), "Mamadou", true, false))
                .isEqualTo(new NotificationText("Colis reçu au magasin",
                        "Gardez votre code, le voyageur vous le demandera."));
        // destinataire tiers : texte d'avant (donner le code reste juste)
        assertThat(NotificationTexts.confirmationCodeReadyAtStore(TestMessages.fr(), "Mamadou", false, true))
                .isEqualTo(NotificationTexts.confirmationCodeReady(TestMessages.fr(), "Mamadou", false));
    }

    @Test
    void recipientParcelAtDepartureStore_texts() {
        assertThat(NotificationTexts.recipientParcelAtDepartureStore(TestMessages.fr())).isEqualTo(
                new NotificationText("Colis au magasin de départ",
                        "Votre code de retrait est prêt : gardez-le pour l'arrivée."));
        assertThat(NotificationTexts.recipientParcelAtDepartureStore(TestMessages.en()).title())
                .isEqualTo("Parcel at departure store");
    }

    @Test
    void tripArrived_withNameWithoutNameAndSelf() {
        var fr = TestMessages.fr();
        assertThat(NotificationTexts.tripArrived(fr, "Mamadou", false)).isEqualTo(
                new NotificationText("Votre voyageur est arrivé",
                        "Mamadou peut retirer le colis. Rappelez-lui son code."));
        assertThat(NotificationTexts.tripArrived(fr, null, false).body())
                .isEqualTo("Votre destinataire peut retirer le colis. Rappelez-lui son code.");
        assertThat(NotificationTexts.tripArrived(fr, "Mamadou", true).body())
                .isEqualTo("Retirez votre colis. Ayez votre code prêt.");
    }

    @Test
    void handoverReminder_body() {
        assertThat(NotificationTexts.handoverReminder(TestMessages.fr(), "Gare du Nord")).isEqualTo(
                new NotificationText("Plus que 2 h pour déposer", "Dernier créneau : Gare du Nord. Ayez le QR prêt."));
    }

    @Test
    void tripArrivalPrompt_body() {
        assertThat(NotificationTexts.tripArrivalPrompt(TestMessages.fr())).isEqualTo(
                new NotificationText("Vous êtes arrivé ?",
                        "Prévenez vos expéditeurs. Pas de remise sans le code à 6 chiffres."));
    }

    @Test
    void recipientParcelDeparted_bodyRewritten_frAndEn_underCaps() {
        assertThat(NotificationTexts.recipientParcelDeparted(TestMessages.fr())).isEqualTo(
                new NotificationText("Votre colis est en route",
                        "Votre code de retrait est prêt : gardez-le pour l'arrivée."));
        NotificationText en = NotificationTexts.recipientParcelDeparted(TestMessages.en());
        assertThat(en.body()).isEqualTo("Your pickup code is ready: keep it for arrival.");
        assertThat(en.title().length()).isLessThanOrEqualTo(28);
        assertThat(en.body().length()).isLessThanOrEqualTo(72);
    }

    @Test
    void recipientCodeReady() {
        assertThat(NotificationTexts.recipientCodeReady(TestMessages.fr())).isEqualTo(
                new NotificationText("Code de retrait prêt",
                        "Gardez-le : le voyageur vous le demandera à l'arrivée."));
    }

    @Test
    void shortRecipientName_truncatesAtWord() {
        assertThat(NotificationTexts.shortRecipientName("  Mamadou  ")).isEqualTo("Mamadou");
        String court = NotificationTexts.shortRecipientName("Mamadou Lamine Diallo Senior");
        assertThat(court).hasSizeLessThanOrEqualTo(20).endsWith("…").startsWith("Mamadou Lamine");
    }

    @Test
    void shortRecipientName_null() {
        assertThat(NotificationTexts.shortRecipientName(null)).isNull();
        assertThat(NotificationTexts.shortRecipientName("   ")).isNull();
    }

    @Test
    void shortRecipientName_longEmojiName() {
        String nom = "\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00 "
                .repeat(8).trim();
        String court = NotificationTexts.shortRecipientName(nom);
        assertThat(court).isNotNull().hasSizeLessThanOrEqualTo(20);
    }

    @ParameterizedTest
    @MethodSource("deuxLangues")
    void noPushBodyContainsSixDigitCode(Messages m) {
        var six = java.util.regex.Pattern.compile("\\d{6}");
        for (NotificationText t : List.of(
                NotificationTexts.confirmationCodeReady(m, "Mamadou", false),
                NotificationTexts.confirmationCodeReady(m, null, false),
                NotificationTexts.confirmationCodeReady(m, "Mamadou", true),
                NotificationTexts.tripArrived(m, "Mamadou", false),
                NotificationTexts.tripArrived(m, null, false),
                NotificationTexts.tripArrived(m, "Mamadou", true),
                NotificationTexts.handoverReminder(m, "Gare du Nord"),
                NotificationTexts.tripArrivalPrompt(m),
                NotificationTexts.recipientCodeReady(m))) {
            assertThat(six.matcher(t.body()).find()).as(t.body()).isFalse();
            assertThat(t.title()).hasSizeLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
            assertThat(t.body()).hasSizeLessThanOrEqualTo(NotificationCaps.BODY_MAX);
            assertThat(t.title() + t.body()).doesNotContain("\u2014").doesNotContain("{0}");
        }
    }

    @Test
    void englishKeysExistForEveryNewKey() throws Exception {
        var fr = new java.util.Properties();
        var en = new java.util.Properties();
        try (var r = new java.io.InputStreamReader(new java.io.FileInputStream(
                "src/main/resources/i18n/messages_fr.properties"), java.nio.charset.StandardCharsets.UTF_8)) {
            fr.load(r);
        }
        try (var r = new java.io.InputStreamReader(new java.io.FileInputStream(
                "src/main/resources/i18n/messages_en.properties"), java.nio.charset.StandardCharsets.UTF_8)) {
            en.load(r);
        }
        for (String k : List.of(
                "notification.confirmation-code-ready.title", "notification.confirmation-code-ready.body",
                "notification.confirmation-code-ready.body.no-name",
                "notification.confirmation-code-ready.title.self", "notification.confirmation-code-ready.body.self",
                "notification.trip-arrived.title", "notification.trip-arrived.body",
                "notification.trip-arrived.body.no-name", "notification.trip-arrived.body.self",
                "notification.recipient-code-ready.title", "notification.recipient-code-ready.body")) {
            assertThat(fr.getProperty(k)).as("fr " + k).isNotBlank();
            assertThat(en.getProperty(k)).as("en " + k).isNotBlank();
        }
    }

    // Pire cas exact : nom de 20 caractères pile, lieu de 33 caractères et plus, FR et EN.
    @ParameterizedTest
    @MethodSource("deuxLangues")
    void etapes_pireCasNom20Lieu33_tiennentDansLesPlafonds(Messages m) {
        String nom = NotificationTexts.shortRecipientName("A".repeat(20));
        assertThat(nom).hasSize(20);
        String lieu = "Aéroport Roissy Charles-de-Gaulle, terminal 2E, porte 12";
        List<NotificationText> textes = List.of(
                NotificationTexts.confirmationCodeReady(m, nom, false),
                NotificationTexts.confirmationCodeReady(m, null, false),
                NotificationTexts.confirmationCodeReady(m, nom, true),
                NotificationTexts.tripArrived(m, nom, false),
                NotificationTexts.tripArrived(m, null, false),
                NotificationTexts.tripArrived(m, nom, true),
                NotificationTexts.tripArrivalPrompt(m),
                NotificationTexts.recipientCodeReady(m),
                NotificationTexts.handoverReminder(m, lieu),
                NotificationTexts.handoverReminder(m, "B".repeat(33)),
                NotificationTexts.handoverReminder(m, " "));
        for (NotificationText t : textes) {
            assertThat(t.title()).as(t.title()).hasSizeLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
            assertThat(t.body()).as(t.body()).hasSizeLessThanOrEqualTo(NotificationCaps.BODY_MAX);
        }
    }

    @Test
    void deliveryConfirmed_francais_prenomDuVoyageur() {
        NotificationText t = NotificationTexts.deliveryConfirmed(TestMessages.fr(), "Karim Traoré");
        assertThat(t.title()).isEqualTo("Votre colis est livré");
        assertThat(t.body()).isEqualTo("Comment ça s'est passé avec Karim T. ? Donnez votre avis.");
    }

    @Test
    void deliveryConfirmed_anglais_prenomDuVoyageur() {
        NotificationText t = NotificationTexts.deliveryConfirmed(TestMessages.en(), "Karim Traoré");
        assertThat(t.title()).isEqualTo("Your parcel was delivered");
        assertThat(t.body()).isEqualTo("How did it go with Karim T.? Leave a review.");
    }

    @Test
    void deliveryConfirmed_sansNom_corpsSansPrenom() {
        for (String name : new String[]{null, " "}) {
            assertThat(NotificationTexts.deliveryConfirmed(TestMessages.fr(), name).body())
                    .isEqualTo("Comment ça s'est passé ? Donnez votre avis.");
            assertThat(NotificationTexts.deliveryConfirmed(TestMessages.en(), name).body())
                    .isEqualTo("How did it go? Leave a review.");
        }
    }

    @Test
    void ratingRequested_bothLanguages() {
        NotificationText fr = NotificationTexts.ratingRequested(TestMessages.fr(), "Awa Diallo");
        assertThat(fr.title()).isEqualTo("Colis livré");
        assertThat(fr.body()).isEqualTo("Le colis de Awa D. est livré. Donnez votre avis sur ce trajet.");
        NotificationText en = NotificationTexts.ratingRequested(TestMessages.en(), "Awa Diallo");
        assertThat(en.title()).isEqualTo("Parcel delivered");
        assertThat(en.body()).isEqualTo("Awa D.'s parcel was delivered. Leave a review for this trip.");
    }

    @Test
    void ratingRequested_sansNom_repliGenerique() {
        assertThat(NotificationTexts.ratingRequested(TestMessages.fr(), null).body())
                .isEqualTo("Le colis est livré. Donnez votre avis sur ce trajet.");
        assertThat(NotificationTexts.ratingRequested(TestMessages.en(), " ").body())
                .isEqualTo("The parcel was delivered. Leave a review for this trip.");
    }
}

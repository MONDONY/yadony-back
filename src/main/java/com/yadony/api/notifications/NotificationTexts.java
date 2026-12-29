package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.matching.BidRejectionReason;
import com.yadony.api.payments.wallet.WalletAmountText;
import com.yadony.api.promo.PromoDiscountKind;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

import static com.yadony.api.notifications.NotificationCaps.shortDisplayName;
import static com.yadony.api.notifications.NotificationCaps.truncateAtWord;

/**
 * Catalogue des libellés de notification : une méthode par événement, la seule
 * source des titres et des corps servis dans le sheet et poussés par FCM.
 *
 * <p>Chaque méthode qui rend un {@link NotificationText} prend {@link Messages}
 * en premier paramètre : c'est la langue du <b>destinataire</b> de la notification
 * (jamais celle de l'émetteur, ni celle de la requête HTTP courante), résolue par
 * {@code NotificationDispatcher#messagesFor(UUID)}.
 *
 * <p>Tout ce qui est écrit ici respecte {@link NotificationCaps} au pire cas
 * réaliste, vérifié par {@code NotificationTextsTest} dans les deux langues :
 * titre de 28 caractères sans nom de ville (les villes ne sont pas bornées),
 * corps de 72 caractères. Trois règles, trouvées en mesurant :
 * <ol>
 *   <li>aucune ville dans le titre, elles descendent dans le corps ;</li>
 *   <li>on raccourcit la <em>variable</em> ({@link NotificationCaps#shortDisplayName},
 *       un motif de refus, un lieu de remise), jamais la phrase assemblée ;</li>
 *   <li>les villes ne sont jamais raccourcies : c'est de l'identité, et ce sont
 *       elles qui consomment la marge.</li>
 * </ol>
 * Jamais de tiret cadratin ni de flèche dans un texte affiché : « vers »/« to »
 * entre deux villes, une virgule ou un point entre deux propositions. Vouvoiement
 * partout côté français ; « you » neutre côté anglais.
 */
public final class NotificationTexts {

    private NotificationTexts() {}

    // ── Aides de formatage ───────────────────────────────────────────────────

    /** « Paris vers Dakar » / « Paris to Dakar ». */
    public static String corridor(Messages m, String departure, String arrival) {
        return departure + " " + m.get("notification.corridor.word") + " " + arrival;
    }

    /** Convertit un libellé « Paris → Dakar » (MatchingTextUtil.corridorLabel) selon la langue. */
    public static String corridorFromLabel(Messages m, String label) {
        if (label == null) return "";
        String word = m.get("notification.corridor.word");
        return label.replace(" → ", " " + word + " ").replace("→", word);
    }

    /** « 12 kg » ou « 12,5 kg »/« 12.5 kg » selon la langue, jamais « 12.0 ». */
    public static String kg(Messages m, BigDecimal weight) {
        if (weight == null) return "";
        BigDecimal w = weight.stripTrailingZeros();
        String number = w.scale() <= 0 ? w.toPlainString() : String.format(m.locale(), "%.1f", w);
        return number + " kg";
    }

    /**
     * Montant dans SA devise, tel qu'on le montre : « 15 000 F CFA », « 1 250,00 € »,
     * « 45,00 $ ». Décimales et symbole du catalogue {@code SupportedCurrency} (aucune
     * décimale pour XOF/XAF), milliers séparés par une espace insécable : même rendu que le
     * portefeuille ({@link WalletAmountText}). Devise absente : euro. Montant inchangé
     * quelle que soit la langue (D7).
     *
     * <p>Les champs {@code …Eur} des négociations portent un montant dans la devise du
     * trajet ou du fil, pas en euros : on ne leur colle jamais « € » d'office.
     */
    public static String amount(BigDecimal amount, String currency) {
        return amount == null ? "" : WalletAmountText.format(amount, currency);
    }

    /** Rail mobile money : même rendu que {@link #amount(BigDecimal, String)}. */
    public static String mobileMoneyAmount(BigDecimal amount, String currencyCode) {
        return amount(amount, currencyCode);
    }

    // ── Colis : offres et demandes ───────────────────────────────────────────

    /**
     * Une demande d'envoi arrive sur un trajet. {@code weightKg} peut être nul ;
     * {@code corridorLabel} est celui de l'événement (« Paris → Dakar »).
     * {@code senderName} nul ou vide : l'expéditeur n'a pas de nom public, on
     * reste générique.
     */
    public static NotificationText newBid(Messages m, String senderName, BigDecimal weightKg, String corridorLabel) {
        String corridor = corridorFromLabel(m, corridorLabel);
        String who = senderName == null || senderName.isBlank()
                ? m.get("notification.fallback.sender")
                : shortDisplayName(senderName);
        String body = weightKg != null
                ? who + ", " + kg(m, weightKg) + ", " + corridor + "."
                : who + ", " + corridor + ".";
        return new NotificationText(m.get("notification.new-bid.title"), body);
    }

    /** {@code travelerName} nul ou vide : le voyageur n'a plus de nom public, on reste générique. */
    public static NotificationText bidAccepted(Messages m, String travelerName) {
        String who = travelerName == null || travelerName.isBlank()
                ? m.get("notification.fallback.traveler")
                : shortDisplayName(travelerName);
        return new NotificationText(m.get("notification.bid-accepted.title"),
                m.get("notification.bid-accepted.body", who));
    }

    public static NotificationText bidAcceptedPayNow(Messages m) {
        return new NotificationText(m.get("notification.bid-accepted.title"),
                m.get("notification.bid-accepted-pay-now.body"));
    }

    public static NotificationText bidRejected(Messages m) {
        return new NotificationText(m.get("notification.bid-rejected.title"), m.get("notification.bid-rejected.body"));
    }

    /**
     * Refus avec le motif choisi par le voyageur (FLUTTER-AF), {@code null} quand le motif
     * n'est pas dans la liste fermée (refus automatique, ancienne version de l'app) : le
     * libellé sans motif s'applique alors. {@code refund} ajoute « Remboursement en cours »
     * pour une demande déjà payée.
     */
    public static NotificationText bidRejectedWithReason(Messages m, String reason, boolean refund) {
        BidRejectionReason code = BidRejectionReason.parse(reason);
        if (code == null) return null;
        String body = m.get("notification.bid-rejected.reason", m.get("bid-rejection-reason." + code.name()));
        if (refund) body = body + " " + m.get("notification.refund-in-progress");
        return new NotificationText(m.get("notification.bid-rejected.title"), body);
    }

    /** Colis annulé par l'administration, côté expéditeur. */
    public static NotificationText bidCancelledByAdminForSender(Messages m, boolean refund) {
        return new NotificationText(m.get("notification.bid-cancelled-by-admin.title"),
                m.get(refund ? "notification.bid-cancelled-by-admin.sender.body-refund"
                        : "notification.bid-cancelled-by-admin.sender.body"));
    }

    /** Colis annulé par l'administration, côté voyageur ; {@code parcelWithTraveler} : retour à organiser. */
    public static NotificationText bidCancelledByAdminForTraveler(Messages m, boolean parcelWithTraveler) {
        return new NotificationText(m.get("notification.bid-cancelled-by-admin.title"),
                m.get(parcelWithTraveler ? "notification.bid-cancelled-by-admin.traveler.body-return"
                        : "notification.bid-cancelled-by-admin.traveler.body"));
    }

    public static NotificationText bidRejectedTripWithdrawn(Messages m) {
        return new NotificationText(m.get("notification.bid-rejected-trip-withdrawn.title"),
                m.get("notification.bid-rejected-trip-withdrawn.body"));
    }

    /** Pourquoi une offre est perdue, quand le colis peut être reproposé. */
    public enum BidLoss { TRIP_DELETED, TRANSPORT_CANCELLED, REFUSED }

    private static String bidLossTitle(Messages m, BidLoss loss) {
        return switch (loss) {
            case TRIP_DELETED -> m.get("notification.bid-loss.trip-deleted.title");
            case TRANSPORT_CANCELLED -> m.get("notification.bid-loss.transport-cancelled.title");
            case REFUSED -> m.get("notification.bid-loss.refused.title");
        };
    }

    private static String bidLossPrefix(Messages m, BidLoss loss) {
        return switch (loss) {
            case TRIP_DELETED -> m.get("notification.bid-loss.trip-deleted.prefix");
            case TRANSPORT_CANCELLED -> m.get("notification.bid-loss.transport-cancelled.prefix");
            case REFUSED -> m.get("notification.bid-loss.refused.prefix");
        };
    }

    /** Offre perdue, avec {@code alternatives} voyageurs proposés en remplacement. */
    public static NotificationText bidLostWithRematch(Messages m, BidLoss loss, int alternatives) {
        return new NotificationText(bidLossTitle(m, loss),
                bidLossPrefix(m, loss) + ". "
                        + m.plural("notification.rematch.alternatives", alternatives, String.valueOf(alternatives)));
    }

    public static NotificationText bidLostRefund(Messages m, BidLoss loss) {
        return new NotificationText(bidLossTitle(m, loss),
                bidLossPrefix(m, loss) + ". " + m.get("notification.refund-in-progress"));
    }

    public static NotificationText bidExpired(Messages m) {
        return new NotificationText(m.get("notification.bid-expired.title"), m.get("notification.bid-expired.body"));
    }

    /** Date limite de dépôt passée (FLUTTER-GA), demande annulée sans argent engagé. */
    public static NotificationText handoverDeadlinePassed(Messages m) {
        return new NotificationText(m.get("notification.handover-deadline-passed.title"),
                m.get("notification.handover-deadline-passed.body"));
    }

    /** Autorisation carte expirée avant la réponse du voyageur : demande éteinte, rien de débité. */
    public static NotificationText cardAuthorizationExpired(Messages m) {
        return new NotificationText(m.get("notification.card-authorization-expired.title"),
                m.get("notification.card-authorization-expired.body"));
    }

    /** Variante expéditeur quand un paiement en séquestre lui est rendu intégralement. */
    public static NotificationText handoverDeadlinePassedRefunded(Messages m) {
        return new NotificationText(m.get("notification.handover-deadline-passed.title"),
                m.get("notification.handover-deadline-passed.refunded-body"));
    }

    /**
     * Remise d'un colis espèces ni scannée ni signalée à l'échéance (FLUTTER-QR) : colis
     * annulé sans fautif. Texte neutre, n'accuse aucune des deux parties.
     *
     * @param commissionRefunded variante voyageur dont la commission prélevée est rendue
     */
    public static NotificationText handoverExpired(Messages m, boolean commissionRefunded) {
        return new NotificationText(m.get("notification.handover-expired.title"),
                m.get(commissionRefunded
                        ? "notification.handover-expired.commission-refunded-body"
                        : "notification.handover-expired.body"));
    }

    public static NotificationText parcelRefused(Messages m, String reason) {
        String motif = reason == null || reason.isBlank()
                ? m.get("notification.parcel-refused.default-reason")
                : truncateAtWord(reason.trim(), 39);
        return new NotificationText(m.get("notification.parcel-refused.title"),
                m.get("notification.parcel-refused.body", motif));
    }

    // ── Colis : trajet du voyageur ───────────────────────────────────────────

    public static NotificationText tripCancelledRefund(Messages m) {
        return new NotificationText(m.get("notification.trip-cancelled.title"),
                m.get("notification.trip-cancelled-refund.body"));
    }

    public static NotificationText tripCancelledWithRematch(Messages m, int alternatives) {
        return new NotificationText(m.get("notification.trip-cancelled.title"),
                m.get("notification.refund-in-progress") + " "
                        + m.plural("notification.rematch.alternatives", alternatives, String.valueOf(alternatives)));
    }

    public static NotificationText tripCancelledNoTraveler(Messages m) {
        return new NotificationText(m.get("notification.trip-cancelled.title"),
                m.get("notification.trip-cancelled-no-traveler.body"));
    }

    public static NotificationText travelerNoShow(Messages m) {
        return new NotificationText(m.get("notification.traveler-no-show.title"),
                m.get("notification.traveler-no-show.body"));
    }

    /**
     * Arrivée du voyageur, pour l'expéditeur. {@code recipientIsSender} : c'est lui qui retire le colis.
     * Le nom du destinataire est raccourci ici ; vide ou absent, le texte dit « votre destinataire ».
     */
    public static NotificationText tripArrived(Messages m, String recipientName, boolean recipientIsSender) {
        String title = m.get("notification.trip-arrived.title");
        if (recipientIsSender) return new NotificationText(title, m.get("notification.trip-arrived.body.self"));
        String nom = shortRecipientName(recipientName);
        return new NotificationText(title, nom == null
                ? m.get("notification.trip-arrived.body.no-name")
                : m.get("notification.trip-arrived.body", nom));
    }

    /** Nom du destinataire pour un push : coupé à un mot entier vers 20 caractères ; vide donne {@code null}. */
    public static String shortRecipientName(String name) {
        if (name == null || name.isBlank()) return null;
        return truncateAtWord(name.trim(), 20);
    }

    /** Code de retrait du destinataire prêt (il reçoit le sien, jamais le chiffre dans le push). */
    public static NotificationText recipientCodeReady(Messages m) {
        return new NotificationText(m.get("notification.recipient-code-ready.title"),
                m.get("notification.recipient-code-ready.body"));
    }

    public static NotificationText tripInProgress(Messages m) {
        return new NotificationText(m.get("notification.trip-in-progress.title"),
                m.get("notification.trip-in-progress.body"));
    }

    /** Rappel de départ du suivi voyageur. */
    public static NotificationText tripDeparturePrompt(Messages m) {
        return new NotificationText(m.get("notification.trip-departure-prompt.title"),
                m.get("notification.trip-departure-prompt.body"));
    }

    /** Rappel d'arrivée du suivi voyageur. */
    public static NotificationText tripArrivalPrompt(Messages m) {
        return new NotificationText(m.get("notification.trip-arrival-prompt.title"),
                m.get("notification.trip-arrival-prompt.body"));
    }

    /** Rappel critique H-2 ; le lieu de remise est libre, donc raccourci au mot. */
    /** Au voyageur : l'expéditeur déclare lui avoir donné son colis, à confirmer dans l'app. */
    public static NotificationText handoverDeclared(Messages m, String senderName) {
        String who = senderName == null || senderName.isBlank()
                ? m.get("notification.fallback.sender")
                : shortDisplayName(senderName);
        return new NotificationText(m.get("notification.handover-declared.title"),
                m.get("notification.handover-declared.body", who));
    }

    /** À l'expéditeur, relance de la tâche : a-t-il remis son colis au voyageur ? */
    public static NotificationText handoverQuestion(Messages m, String travelerName) {
        String who = travelerName == null || travelerName.isBlank()
                ? m.get("notification.fallback.traveler")
                : shortDisplayName(travelerName);
        return new NotificationText(m.get("notification.handover-question.title"),
                m.get("notification.handover-question.body", who));
    }

    /** Au voyageur, relance de la tâche : a-t-il livré le colis une fois le jour d'arrivée passé ? */
    public static NotificationText deliveryQuestion(Messages m, String senderName) {
        String who = senderName == null || senderName.isBlank()
                ? m.get("notification.fallback.sender")
                : shortDisplayName(senderName);
        return new NotificationText(m.get("notification.delivery-question.title"),
                m.get("notification.delivery-question.body", who));
    }

    /**
     * Au créateur du trajet et au porteur : {@code count} colis hors Yadony arrivés depuis plus de 24 h attendent la
     * réponse « livré ? » sur ce trajet. Un seul push par trajet, ni nom ni numéro de suivi. Sans ville d'arrivée
     * connue, le trajet n'est pas nommé.
     */
    public static NotificationText externalDeliveryQuestion(Messages m, int count, String arrivalCity) {
        String title = m.get("notification.external-delivery-question.title");
        if (arrivalCity == null || arrivalCity.isBlank()) {
            return new NotificationText(title,
                    m.plural("notification.external-delivery-question.body-no-city", count, String.valueOf(count)));
        }
        return new NotificationText(title, m.plural("notification.external-delivery-question.body", count,
                String.valueOf(count), arrivalCity.trim()));
    }

    /** À l'expéditeur : le voyageur dit ne pas avoir reçu le colis déclaré donné, un litige est ouvert. */
    public static NotificationText handoverDenied(Messages m, String travelerName) {
        String who = travelerName == null || travelerName.isBlank()
                ? m.get("notification.fallback.traveler")
                : shortDisplayName(travelerName);
        return new NotificationText(m.get("notification.handover-denied.title"),
                m.get("notification.handover-denied.body", who));
    }

    /** À l'expéditeur : le voyageur déclare avoir livré le colis, à confirmer dans l'app. */
    public static NotificationText deliveryDeclared(Messages m, String travelerName) {
        String who = travelerName == null || travelerName.isBlank()
                ? m.get("notification.fallback.traveler")
                : shortDisplayName(travelerName);
        return new NotificationText(m.get("notification.delivery-declared.title"),
                m.get("notification.delivery-declared.body", who));
    }

    /** Au voyageur : l'expéditeur dit ne pas avoir reçu le colis déclaré livré, à contester ou retirer. */
    public static NotificationText deliveryDenied(Messages m, String senderName) {
        String who = senderName == null || senderName.isBlank()
                ? m.get("notification.fallback.sender")
                : shortDisplayName(senderName);
        return new NotificationText(m.get("notification.delivery-denied.title"),
                m.get("notification.delivery-denied.body", who));
    }

    public static NotificationText handoverReminder(Messages m, String location) {
        String lieu = location == null || location.isBlank()
                ? m.get("notification.handover-reminder.default-location")
                : truncateAtWord(location.trim(), 33);
        return new NotificationText(m.get("notification.handover-reminder.title"),
                m.get("notification.handover-reminder.body", lieu));
    }

    /**
     * Colis remis au voyageur, pour l'expéditeur : dit à qui donner le code de retrait. Jamais le code
     * lui-même. {@code recipientIsSender} : l'expéditeur retire lui-même, il garde son code.
     */
    public static NotificationText confirmationCodeReady(Messages m, String recipientName, boolean recipientIsSender) {
        if (recipientIsSender) {
            return new NotificationText(m.get("notification.confirmation-code-ready.title.self"),
                    m.get("notification.confirmation-code-ready.body.self"));
        }
        String nom = shortRecipientName(recipientName);
        return new NotificationText(m.get("notification.confirmation-code-ready.title"), nom == null
                ? m.get("notification.confirmation-code-ready.body.no-name")
                : m.get("notification.confirmation-code-ready.body", nom));
    }

    /**
     * Comme {@link #confirmationCodeReady}, quand le DEPART est la réception au magasin de départ (revue finale,
     * point 8) : le colis n'est pas « remis » au voyageur. L'expéditeur qui retire lui-même garde son code pour le
     * magasin d'arrivée ({@code arrivalStore}) ou pour le voyageur ; un destinataire tiers garde le texte d'avant.
     */
    public static NotificationText confirmationCodeReadyAtStore(Messages m, String recipientName,
                                                                boolean recipientIsSender, boolean arrivalStore) {
        if (!recipientIsSender) {
            return confirmationCodeReady(m, recipientName, false);
        }
        return new NotificationText(m.get("notification.confirmation-code-ready.title.self.store"),
                m.get(arrivalStore ? "notification.confirmation-code-ready.body.self.store"
                        : "notification.confirmation-code-ready.body.self.store-traveler"));
    }

    public static NotificationText confirmationCodeBlocked(Messages m) {
        return new NotificationText(m.get("notification.confirmation-code-blocked.title"),
                m.get("notification.confirmation-code-blocked.body"));
    }

    public static NotificationText confirmationCodeRequested(Messages m) {
        return new NotificationText(m.get("notification.confirmation-code-requested.title"),
                m.get("notification.confirmation-code-requested.body"));
    }

    /**
     * Colis livré, côté expéditeur : invitation à noter le voyageur. {@code travelerName} nul ou vide : le corps
     * reste sans prénom (« avec Le voyageur » sonnerait faux), jamais de numéro ni d'e-mail à la place.
     */
    public static NotificationText deliveryConfirmed(Messages m, String travelerName) {
        String body = travelerName == null || travelerName.isBlank()
                ? m.get("notification.delivery-confirmed.body-anonymous")
                : m.get("notification.delivery-confirmed.body", shortDisplayName(travelerName));
        return new NotificationText(m.get("notification.delivery-confirmed.title"), body);
    }

    /**
     * Colis livré sans que le voyageur l'ait confirmé lui-même : invitation à noter l'expéditeur. Le colis est celui
     * de l'expéditeur (« Le colis de Awa D. est livré »), jamais « Awa a reçu son colis » qui laisse croire que
     * c'est lui qui reçoit. Sans prénom, le corps reste générique plutôt que « Le colis de Un expéditeur ».
     */
    public static NotificationText ratingRequested(Messages m, String senderName) {
        String body = senderName == null || senderName.isBlank()
                ? m.get("notification.rating-requested.body-anonymous")
                : m.get("notification.rating-requested.body", shortDisplayName(senderName));
        return new NotificationText(m.get("notification.rating-requested.title"), body);
    }

    /** Rappel d'un seul avis à donner, avec les jours restants. Le nom précède « : » (il peut finir par un point). */
    public static NotificationText ratingReminder(Messages m, String name, long daysLeft) {
        return new NotificationText(m.get("notification.rating-reminder.title"),
                m.plural("notification.rating-reminder.body", daysLeft, shortDisplayName(name), daysLeft));
    }

    /**
     * Rappel groupé de plusieurs avis. {@code names} : les personnes à noter, sans doublon, la plus pressée d'abord.
     * Le trajet n'est pas cité : deux villes ne tiennent pas avec les noms, et les demandes peuvent en couvrir
     * plusieurs.
     */
    public static NotificationText ratingReminderGrouped(Messages m, int count, java.util.List<String> names) {
        String first = shortDisplayName(names.get(0));
        String body = switch (names.size()) {
            case 1 -> m.get("notification.rating-reminder.grouped.body-same-person", first, count);
            case 2 -> m.get("notification.rating-reminder.grouped.body-two", first, shortDisplayName(names.get(1)));
            default -> m.get("notification.rating-reminder.grouped.body-many", first, names.size() - 1);
        };
        return new NotificationText(m.get("notification.rating-reminder.grouped.title", count), body);
    }

    public static NotificationText deliveryNoShowForSender(Messages m) {
        return new NotificationText(m.get("notification.delivery-no-show.title"),
                m.get("notification.delivery-no-show.sender.body"));
    }

    public static NotificationText deliveryNoShowForTraveler(Messages m) {
        return new NotificationText(m.get("notification.delivery-no-show.title"),
                m.get("notification.delivery-no-show.traveler.body"));
    }

    /** FLUTTER-E2 : l'expéditeur a fixé un nouveau rendez-vous pendant la garde. */
    public static NotificationText deliveryRetryAppointmentForTraveler(Messages m) {
        return new NotificationText(m.get("notification.delivery-retry-appointment.title"),
                m.get("notification.delivery-retry-appointment.traveler.body"));
    }

    /** FLUTTER-E2 : garde échue, colis « non réclamé » (vu de l'expéditeur). */
    public static NotificationText parcelUnclaimedForSender(Messages m) {
        return parcelUnclaimedForSender(m, false);
    }

    /**
     * {@code cashOnDelivery} : commande en ligne payée en espèces à la livraison (shopping lot 4). Personne n'a payé le
     * voyageur : jamais « voyageur payé ».
     */
    public static NotificationText parcelUnclaimedForSender(Messages m, boolean cashOnDelivery) {
        return new NotificationText(m.get("notification.parcel-unclaimed.title"),
                m.get(cashOnDelivery ? "notification.parcel-unclaimed.sender.cash-body"
                        : "notification.parcel-unclaimed.sender.body"));
    }

    /** FLUTTER-E2 : garde échue, colis « non réclamé » (vu du voyageur). */
    public static NotificationText parcelUnclaimedForTraveler(Messages m) {
        return parcelUnclaimedForTraveler(m, false);
    }

    /**
     * {@code cashOnDelivery} : commande en ligne payée en espèces à la livraison (shopping lot 4). Rien n'est versé :
     * jamais « paiement libéré ». Le texte n'annonce pas le remboursement des frais de service : il part après commit,
     * peut échouer puis être rattrapé ({@code CommissionRefundRecoveryJob}) ; le voyageur le voit dans son solde.
     */
    public static NotificationText parcelUnclaimedForTraveler(Messages m, boolean cashOnDelivery) {
        return new NotificationText(m.get("notification.parcel-unclaimed.title"),
                m.get(cashOnDelivery ? "notification.parcel-unclaimed.traveler.cash-body"
                        : "notification.parcel-unclaimed.traveler.body"));
    }

    // ── Colis : déclaration d'absence (no-show) et décision de l'administration ──

    /** L'expéditeur déclaré absent à la remise par le voyageur : il peut contester. */
    public static NotificationText senderNoShowReported(Messages m, int contestationHours) {
        return new NotificationText(m.get("notification.sender-no-show-reported.title"),
                m.get("notification.sender-no-show-reported.body", contestationHours));
    }

    public static NotificationText senderNoShowWithdrawn(Messages m) {
        return new NotificationText(m.get("notification.sender-no-show-withdrawn.title"),
                m.get("notification.sender-no-show-withdrawn.body"));
    }

    public static NotificationText noShowConfirmedHandover(Messages m) {
        return new NotificationText(m.get("notification.no-show-confirmed.title"),
                m.get("notification.no-show-confirmed.handover.body"));
    }

    public static NotificationText noShowConfirmedDelivery(Messages m) {
        return new NotificationText(m.get("notification.no-show-confirmed.title"),
                m.get("notification.no-show-confirmed.delivery.body"));
    }

    public static NotificationText noShowRejected(Messages m) {
        return new NotificationText(m.get("notification.no-show-rejected.title"),
                m.get("notification.no-show-rejected.body"));
    }

    // ── Colis : retours ──────────────────────────────────────────────────────

    public static NotificationText parcelReturnedForSender(Messages m) {
        return new NotificationText(m.get("notification.parcel-returned.sender.title"),
                m.get("notification.parcel-returned.sender.body"));
    }

    public static NotificationText parcelReturnedForTraveler(Messages m) {
        return new NotificationText(m.get("notification.parcel-returned.traveler.title"),
                m.get("notification.parcel-returned.traveler.body"));
    }

    public static NotificationText returnDeadlineWarningForSender(Messages m) {
        return new NotificationText(m.get("notification.return-deadline-warning.sender.title"),
                m.get("notification.return-deadline-warning.sender.body"));
    }

    public static NotificationText returnDeadlineWarningForTraveler(Messages m) {
        return new NotificationText(m.get("notification.return-deadline-warning.traveler.title"),
                m.get("notification.return-deadline-warning.traveler.body"));
    }

    /** Trajet annulé alors que le voyageur avait déjà le colis : il doit être restitué (FLUTTER-FK). */
    public static NotificationText parcelReturnRequired(Messages m) {
        return new NotificationText(m.get("notification.parcel-return-required.title"),
                m.get("notification.parcel-return-required.body"));
    }

    /**
     * Colis à restituer pour lequel des trajets du même corridor existent : l'expéditeur
     * pourra le renvoyer une fois récupéré. Le code de retour reste dans le suivi du colis,
     * que le tap ouvre.
     */
    public static NotificationText parcelReturnRequiredWithRematch(Messages m, int alternatives) {
        return new NotificationText(m.get("notification.parcel-return-required.title"),
                m.plural("notification.parcel-return-required.rematch", alternatives,
                        String.valueOf(alternatives)));
    }

    /**
     * L'expéditeur a annulé un colis déjà remis, vu par le voyageur : il le lui rend avant le
     * délai et saisit le code de retour que l'expéditeur détient (PR #447).
     */
    public static NotificationText parcelReturnToSender(Messages m, java.time.LocalDate deadline) {
        String date = deadline.format(java.time.format.DateTimeFormatter.ofPattern(
                m.get("notification.parcel-return-to-sender.date-pattern"), m.locale()));
        return new NotificationText(m.get("notification.parcel-return-to-sender.title"),
                m.get("notification.parcel-return-to-sender.body", date));
    }

    public static NotificationText returnDeadlineExpired(Messages m) {
        return new NotificationText(m.get("notification.return-deadline-expired.title"),
                m.get("notification.return-deadline-expired.body"));
    }

    // ── Colis : litiges ──────────────────────────────────────────────────────

    public static NotificationText disputeOpenedForSender(Messages m) {
        return new NotificationText(m.get("notification.dispute-opened.title"),
                m.get("notification.dispute-opened.sender.body"));
    }

    public static NotificationText disputeOpenedForTraveler(Messages m) {
        return new NotificationText(m.get("notification.dispute-opened.title"),
                m.get("notification.dispute-opened.traveler.body"));
    }


    public static NotificationText disputeResolved(Messages m) {
        return new NotificationText(m.get("notification.dispute-resolved.title"),
                m.get("notification.dispute-resolved.body"));
    }

    // ── Colis : négociation de prix sur une offre ────────────────────────────

    public static NotificationText bidNegotiationProposal(Messages m, String grossEur) {
        return bidNegotiationProposal(m, grossEur, false);
    }

    /**
     * {@code cash} : commande en ligne payée en espèces à la livraison (shopping lot 4). Le moyen vient juste après
     * le montant, en tête du corps : un push est coupé à {@link NotificationCaps#BODY_MAX} caractères, et le voyageur
     * doit le lire avant de répondre.
     */
    public static NotificationText bidNegotiationProposal(Messages m, String grossEur, boolean cash) {
        return new NotificationText(m.get("notification.bid-negotiation-proposal.title"),
                m.get(cash ? "notification.bid-negotiation-proposal.cash-body"
                        : "notification.bid-negotiation-proposal.body", grossEur));
    }

    public static NotificationText bidNegotiationCounter(Messages m, String grossEur, int round) {
        return bidNegotiationCounter(m, grossEur, round, false);
    }

    /** {@code cash} : voir {@link #bidNegotiationProposal(Messages, String, boolean)}. */
    public static NotificationText bidNegotiationCounter(Messages m, String grossEur, int round, boolean cash) {
        return new NotificationText(m.get("notification.counter-offer.title"),
                m.get(cash ? "notification.bid-negotiation-counter.cash-body"
                        : "notification.bid-negotiation-counter.body", grossEur, round));
    }

    public static NotificationText bidNegotiationAccepted(Messages m, String grossEur) {
        return bidNegotiationAccepted(m, grossEur, false);
    }

    /** {@code cash} : voir {@link #bidNegotiationProposal(Messages, String, boolean)}. */
    public static NotificationText bidNegotiationAccepted(Messages m, String grossEur, boolean cash) {
        return new NotificationText(m.get("notification.bid-negotiation-accepted.title"),
                m.get(cash ? "notification.bid-negotiation-accepted.cash-body"
                        : "notification.bid-negotiation-accepted.body", grossEur));
    }

    /**
     * Accord en espèces conclu dans le fil d'un trajet (FLUTTER-H7) : le voyageur doit
     * régler la commission Yadony pour confirmer le colis (aucun délai : l'accord ne se ferme qu'au départ du trajet).
     * {@code senderName} nul, vide ou sentinelle « Utilisateur » : texte sans nom.
     */
    public static NotificationText bidNegotiationCommissionDue(Messages m, String senderName) {
        boolean anonymous = senderName == null || senderName.isBlank()
                || com.yadony.api.auth.UserEntity.UNKNOWN_DISPLAY_NAME.equals(senderName);
        String body = anonymous
                ? m.get("notification.bid-negotiation-commission-due.anonymous-body")
                : m.get("notification.bid-negotiation-commission-due.body", shortDisplayName(senderName));
        return new NotificationText(m.get("notification.bid-negotiation-commission-due.title"), body);
    }

    /**
     * Push voyageur : l'expéditeur a payé par carte le prix convenu dans le fil du trajet. Ni montant, ni nom, ni
     * adresse : le texte s'affiche sur un écran verrouillé.
     */
    public static NotificationText bidNegotiationPaymentReceived(Messages m) {
        return new NotificationText(m.get("notification.bid-negotiation-payment-received.title"),
                m.get("notification.bid-negotiation-payment-received.body"));
    }

    public static NotificationText bidNegotiationClosed(Messages m) {
        return new NotificationText(m.get("notification.bid-negotiation-closed.title"),
                m.get("notification.bid-negotiation-closed.body"));
    }

    public static NotificationText bidNegotiationExpired(Messages m) {
        return new NotificationText(m.get("notification.bid-negotiation-expired.title"),
                m.get("notification.bid-negotiation-expired.body"));
    }

    // ── Trajets : demandes de colis et négociation ───────────────────────────

    /** @param otherCityTrip trajet lié (« Paris → Dakar ») si une de ses villes n'est pas celle de la demande, sinon null */
    public static NotificationText negotiationStarted(Messages m, BigDecimal proposed, String currency,
                                                      String otherCityTrip) {
        if (otherCityTrip != null) {
            return new NotificationText(m.get("notification.negotiation-started.title"),
                    m.get("notification.negotiation-started.body-other-city", amount(proposed, currency),
                            corridorFromLabel(m, otherCityTrip)));
        }
        return negotiationStarted(m, proposed, currency);
    }

    public static NotificationText negotiationStarted(Messages m, BigDecimal proposed, String currency) {
        return new NotificationText(m.get("notification.negotiation-started.title"),
                m.get("notification.negotiation-started.body", amount(proposed, currency)));
    }

    public static NotificationText negotiationCounter(Messages m, BigDecimal newPrice, String currency, int round) {
        return new NotificationText(m.get("notification.counter-offer.title"),
                m.get("notification.negotiation-counter.body", amount(newPrice, currency), round));
    }

    public static NotificationText negotiationAwaitingTrip(Messages m, BigDecimal agreed, String currency) {
        return new NotificationText(m.get("notification.negotiation-awaiting-trip.title"),
                m.get("notification.negotiation-awaiting-trip.body", amount(agreed, currency)));
    }

    /** {@code grossToPay} : ce que l'expéditeur va payer, commission comprise. */
    /** @param otherCityTrip voir {@link #negotiationStarted(Messages, BigDecimal, String, String)} */
    public static NotificationText negotiationAwaitingPayment(Messages m, BigDecimal grossToPay, String currency,
                                                              String otherCityTrip) {
        if (otherCityTrip != null) {
            return new NotificationText(m.get("notification.negotiation-awaiting-payment.title"),
                    m.get("notification.negotiation-awaiting-payment.body-other-city", amount(grossToPay, currency),
                            corridorFromLabel(m, otherCityTrip)));
        }
        return negotiationAwaitingPayment(m, grossToPay, currency);
    }

    public static NotificationText negotiationAwaitingPayment(Messages m, BigDecimal grossToPay, String currency) {
        return new NotificationText(m.get("notification.negotiation-awaiting-payment.title"),
                m.get("notification.negotiation-awaiting-payment.body", amount(grossToPay, currency)));
    }

    /** @param otherCityTrip voir {@link #negotiationStarted(Messages, BigDecimal, String, String)} */
    public static NotificationText negotiationTripChanged(Messages m, String otherCityTrip) {
        if (otherCityTrip != null) {
            return new NotificationText(m.get("notification.negotiation-trip-changed.title"),
                    m.get("notification.negotiation-trip-changed.body-other-city", corridorFromLabel(m, otherCityTrip)));
        }
        return negotiationTripChanged(m);
    }

    public static NotificationText negotiationTripChanged(Messages m) {
        return new NotificationText(m.get("notification.negotiation-trip-changed.title"),
                m.get("notification.negotiation-trip-changed.body"));
    }

    public static NotificationText commissionPending(Messages m, BigDecimal commission, String currency) {
        return new NotificationText(m.get("notification.commission-pending.title"),
                m.get("notification.commission-pending.body", amount(commission, currency)));
    }

    public static NotificationText commissionDeclined(Messages m) {
        return new NotificationText(m.get("notification.commission-declined.title"),
                m.get("notification.commission-declined.body"));
    }

    /** Dépôt mobile money lancé sur un fil : à l'expéditeur de régler. */
    public static NotificationText depositPendingSender(Messages m, BigDecimal gross, String currency) {
        return new NotificationText(m.get("notification.pay-your-shipment.title"),
                m.get("notification.deposit-pending.sender.body", amount(gross, currency)));
    }

    /** Même dépôt, côté voyageur : simple information, rien à faire de son côté. */
    public static NotificationText depositPendingTraveler(Messages m) {
        return new NotificationText(m.get("notification.deposit-pending.traveler.title"),
                m.get("notification.deposit-pending.traveler.body"));
    }

    /**
     * Le fil revient à « à payer » : dépôt échoué, échéance passée ou renoncement de
     * l'expéditeur. {@code reason} vient de {@code NegotiationDepositRevertedEvent}
     * (deposit-failed, deposit-expired, sender-cancelled) ; un motif technique pawaPay
     * n'y apparaît jamais.
     */
    public static NotificationText depositReverted(Messages m, String reason) {
        String body = switch (reason) {
            case "deposit-expired" -> m.get("notification.deposit-reverted.expired.body");
            case "sender-cancelled" -> m.get("notification.deposit-reverted.sender-cancelled.body");
            default -> m.get("notification.deposit-reverted.failed.body");
        };
        return new NotificationText(m.get("notification.deposit-reverted.title"), body);
    }

    public static NotificationText commissionExpiredForTraveler(Messages m) {
        return new NotificationText(m.get("notification.commission-expired.traveler.title"),
                m.get("notification.commission-expired.traveler.body"));
    }

    public static NotificationText commissionExpiredForSender(Messages m) {
        return new NotificationText(m.get("notification.commission-expired.sender.title"),
                m.get("notification.commission-expired.sender.body"));
    }

    /** {@code net} : ce que touche le voyageur. */
    public static NotificationText requestAcceptedForTraveler(Messages m, BigDecimal net, String currency) {
        return new NotificationText(m.get("notification.request-accepted.traveler.title"),
                m.get("notification.request-accepted.traveler.body", amount(net, currency)));
    }

    /** {@code grossPaid} : ce que l'expéditeur a payé, commission comprise. */
    public static NotificationText requestAcceptedForSender(Messages m, BigDecimal grossPaid, String currency) {
        return new NotificationText(m.get("notification.request-accepted.sender.title"),
                m.get("notification.request-accepted.sender.body", amount(grossPaid, currency)));
    }

    public static NotificationText requestExpired(Messages m) {
        return new NotificationText(m.get("notification.request-expired.title"),
                m.get("notification.request-expired.body"));
    }

    /** Un expéditeur invite un voyageur à répondre à sa demande (sens inverse de travelerInvite). */
    public static NotificationText senderInvite(Messages m, String senderName, String departureCity, String arrivalCity) {
        return new NotificationText(m.get("notification.sender-invite.title"),
                m.get("notification.sender-invite.body", shortDisplayName(senderName), departureCity, arrivalCity));
    }

    public static NotificationText negotiationReminder(Messages m, String fromName) {
        return new NotificationText(m.get("notification.negotiation-reminder.title"),
                m.get("notification.negotiation-reminder.body", shortDisplayName(fromName)));
    }

    public static NotificationText negotiationEnded(Messages m, String byName) {
        return new NotificationText(m.get("notification.negotiation-ended.title"),
                m.get("notification.negotiation-ended.body", shortDisplayName(byName)));
    }

    public static NotificationText negotiationExpired(Messages m) {
        return new NotificationText(m.get("notification.negotiation-expired.title"),
                m.get("notification.negotiation-expired.body"));
    }

    // ── Trajets : alertes, matches, abonnements ──────────────────────────────

    public static NotificationText packageMatch(Messages m, String departure, String arrival) {
        return new NotificationText(m.get("notification.package-match.title"),
                m.get("notification.package-match.body", corridor(m, departure, arrival)));
    }

    /** Une seule ville du trajet correspond : le corps nomme les deux villes de la demande. */
    public static NotificationText packageMatchNearby(Messages m, String departure, String arrival) {
        return new NotificationText(m.get("notification.package-match-nearby.title"),
                m.get("notification.package-match-nearby.body", corridor(m, departure, arrival)));
    }

    public static NotificationText travelerInvite(Messages m, String travelerName, String departure, String arrival) {
        return new NotificationText(m.get("notification.traveler-invite.title"),
                m.get("notification.traveler-invite.body", shortDisplayName(travelerName), corridor(m, departure, arrival)));
    }

    public static NotificationText travelerNewAnnouncement(Messages m, String travelerName, String departure, String arrival) {
        return new NotificationText(m.get("notification.traveler-new-announcement.title"),
                m.get("notification.trip-posted.body", shortDisplayName(travelerName), corridor(m, departure, arrival)));
    }

    public static NotificationText corridorAlertTrip(Messages m, String departure, String arrival) {
        return new NotificationText(m.get("notification.corridor-alert-trip.title"),
                m.get("notification.corridor-alert-trip.body", corridor(m, departure, arrival)));
    }

    /**
     * Suggestion selon les recherches : un trajet vient d'être publié sur un corridor que
     * l'utilisateur a cherché sans rien trouver. Date de départ courte (« 14 nov. »).
     */
    public static NotificationText searchSuggestion(Messages m, String departure, String arrival,
                                                    java.time.LocalDate departureDate) {
        String date = departureDate == null ? "" : departureDate.format(java.time.format.DateTimeFormatter.ofPattern(
                m.get("notification.trip-rescheduled.date-pattern"), m.locale()));
        String body = departureDate == null
                ? m.get("notification.search-suggestion.body-no-date", corridor(m, departure, arrival))
                : m.get("notification.search-suggestion.body", corridor(m, departure, arrival), date);
        return new NotificationText(m.get("notification.search-suggestion.title"), body);
    }

    /** FLUTTER-JH : un trajet complet auquel on s'était abonné a de nouveau de la place. */
    public static NotificationText tripSpaceFreed(Messages m, String departure, String arrival) {
        return new NotificationText(m.get("notification.trip-space-freed.title"),
                m.get("notification.trip-space-freed.body", corridor(m, departure, arrival)));
    }

    /** Récapitulatif d'alerte ; au-delà de 99 le titre renonce au nombre pour rester sur une ligne. */
    public static NotificationText corridorAlertDigest(Messages m, boolean trips, int count, String departure, String arrival) {
        String kind = trips ? "trips" : "parcels";
        String title = count < 100
                ? m.plural("notification.alert-digest." + kind + ".title", count, String.valueOf(count))
                : m.get("notification.alert-digest." + kind + ".title.many");
        String body = m.plural("notification.alert-digest." + kind + ".body", count,
                corridor(m, departure, arrival), String.valueOf(count));
        return new NotificationText(title, body);
    }

    public static NotificationText announcementRemoved(Messages m, String reasonCode) {
        String reason = m.get("notification.removal-reason." + reasonCode);
        return new NotificationText(m.get("notification.announcement-removed.title"),
                m.get("notification.announcement-removed.body", reason));
    }

    /**
     * Demande d'envoi retirée par la modération. {@code reasonCode} est le motif PUBLIC
     * catalogué ({@code AnnouncementRemovalReason}) ; la note interne du modérateur n'entre
     * jamais ici.
     */
    public static NotificationText packageRequestRemoved(Messages m, String reasonCode) {
        String reason = m.get("notification.request-removal-reason." + reasonCode);
        return new NotificationText(m.get("notification.package-request-removed.title"),
                m.get("notification.package-request-removed.body", reason));
    }

    // ── Trajets : automatisations voyageur ───────────────────────────────────

    public static NotificationText capacityFree(Messages m, BigDecimal availableKg, int hours, String departure, String arrival) {
        return new NotificationText(m.get("notification.capacity-free.title"),
                m.get("notification.capacity-free.body", kg(m, availableKg), hours, corridor(m, departure, arrival)));
    }

    public static NotificationText lastMinuteOffer(Messages m, int hoursBeforeDeparture, String corridorLabel) {
        return new NotificationText(m.get("notification.last-minute-offer.title"),
                m.get("notification.last-minute-offer.body", hoursBeforeDeparture, corridorFromLabel(m, corridorLabel)));
    }

    public static NotificationText loyalSender(Messages m, String travelerName, String departure, String arrival) {
        return new NotificationText(m.get("notification.loyal-sender.title"),
                m.get("notification.trip-posted.body", shortDisplayName(travelerName), corridor(m, departure, arrival)));
    }

    // ── Paiements et identité ────────────────────────────────────────────────

    /** {@code amount} déjà formaté par l'appelant (« 45,00 € »). */
    public static NotificationText paymentReleased(Messages m, String formattedAmount) {
        return new NotificationText(m.get("notification.payment-released.title"),
                m.get("notification.payment-released.body", formattedAmount));
    }

    /**
     * Rail pawaPay : jumeau mobile money de {@link #paymentReleased(Messages, String)},
     * poussé à la confirmation {@code COMPLETED} du payout (pas à la simple soumission).
     * {@code formattedAmount} déjà formaté par l'appelant (« 13200 F CFA », voir
     * {@link #mobileMoneyAmount(BigDecimal, String)}). Toujours envoyé en {@code notifyUser},
     * jamais {@code notifyCritical} (voir {@code NotificationDispatcher#onPaymentReleased}) :
     * un versement déjà confirmé par pawaPay n'a rien d'urgent à faire dans la minute qui
     * suit, contrairement au virement carte (délai J+1, d'où le suivi ACK historique).
     */
    public static NotificationText mobileMoneyPayoutSent(Messages m, String formattedAmount) {
        return new NotificationText(m.get("notification.mobile-money-payout-sent.title"),
                m.get("notification.mobile-money-payout-sent.body", formattedAmount));
    }

    /** Transporteur d'un colis payé au dépôt, rail carte : « Colis déposé : {montant} versé ». */
    public static NotificationText paymentReleasedAtDeposit(Messages m, String formattedAmount) {
        return new NotificationText(m.get("notification.payment-released.title"),
                m.get("notification.payment-released.deposit.body", formattedAmount));
    }

    /** Transporteur d'un colis payé au dépôt, rail mobile money (payout confirmé par l'opérateur). */
    public static NotificationText mobileMoneyPayoutSentAtDeposit(Messages m, String formattedAmount) {
        return new NotificationText(m.get("notification.mobile-money-payout-sent.title"),
                m.get("notification.mobile-money-payout-sent.deposit.body", formattedAmount));
    }

    /** Expéditeur d'un colis payé au dépôt : son colis est déposé, le transporteur a été payé. Envoyé une fois. */
    public static NotificationText depositPaidForSender(Messages m) {
        return new NotificationText(m.get("notification.deposit-paid.sender.title"),
                m.get("notification.deposit-paid.sender.body"));
    }

    public static NotificationText mobileMoneyPaymentConfirmed(Messages m) {
        return new NotificationText(m.get("notification.mobile-money-payment-confirmed.title"),
                m.get("notification.mobile-money-payment-confirmed.body"));
    }

    /** Push voyageur au deposit COMPLETED (séquestre acquis) : la préparation de la remise peut commencer. */
    public static NotificationText mobileMoneyPaymentReceived(Messages m) {
        return new NotificationText(m.get("notification.mobile-money-payment-received.title"),
                m.get("notification.mobile-money-payment-received.body"));
    }

    /**
     * Push à l'acceptation d'un bid mobile money, à la place de « Demande acceptée ! ».
     * Aucun délai annoncé : le paiement n'a pas d'échéance, le colis ne se ferme qu'à la date
     * limite de remise du trajet.
     */
    public static NotificationText mobileMoneyPaymentPending(Messages m) {
        return new NotificationText(m.get("notification.pay-your-shipment.title"),
                m.get("notification.mobile-money-payment-pending.body"));
    }

    /**
     * Deposit FAILED (PIN refusé, solde insuffisant, opérateur indisponible…) : le motif
     * technique pawaPay n'est jamais exposé, l'expéditeur est seulement invité à réessayer.
     */
    public static NotificationText mobileMoneyPaymentFailed(Messages m) {
        return new NotificationText(m.get("notification.mobile-money-payment-failed.title"),
                m.get("notification.mobile-money-payment-failed.body"));
    }

    /**
     * Colis resté impayé à la date limite de remise du trajet, côté expéditeur :
     * le bid est annulé, la capacité rendue au voyageur.
     */
    public static NotificationText mobileMoneyPaymentExpired(Messages m) {
        return new NotificationText(m.get("notification.mobile-money-payment-expired.title"),
                m.get("notification.mobile-money-payment-expired.body"));
    }

    /** Même événement, côté voyageur : la capacité qu'il avait cédée lui est rendue. */
    public static NotificationText mobileMoneyPaymentExpiredForTraveler(Messages m) {
        return new NotificationText(m.get("notification.mobile-money-payment-expired.traveler.title"),
                m.get("notification.mobile-money-payment-expired.traveler.body"));
    }

    /** Au voyageur : l'expéditeur a annulé sa demande avant de payer. */
    public static NotificationText bidCancelledBeforePaymentForTraveler(Messages m, boolean kgReleased) {
        return new NotificationText(m.get("notification.bid-cancelled-before-payment.traveler.title"),
                m.get(kgReleased ? "notification.bid-cancelled-before-payment.traveler.body-kg"
                        : "notification.bid-cancelled-before-payment.traveler.body"));
    }

    public static NotificationText gpProApproved(Messages m) {
        return new NotificationText(m.get("notification.gp-pro-approved.title"), m.get("notification.gp-pro-approved.body"));
    }

    /** Au GP Pro : l'équipe a validé son affiche, elle est en ligne. */
    public static NotificationText vitrinePosterApproved(Messages m) {
        return new NotificationText(m.get("notification.vitrine-poster-approved.title"),
                m.get("notification.vitrine-poster-approved.body"));
    }

    /** Au GP Pro : l'équipe a refusé son affiche ; {@code reason} est le motif déjà traduit. */
    public static NotificationText vitrinePosterRejected(Messages m, String reason) {
        return new NotificationText(m.get("notification.vitrine-poster-rejected.title"),
                m.get("notification.vitrine-poster-rejected.body", reason));
    }

    public static NotificationText gpProRejected(Messages m) {
        return new NotificationText(m.get("notification.gp-pro-rejected.title"), m.get("notification.gp-pro-rejected.body"));
    }

    public static NotificationText travelerStatusConfirmation(Messages m) {
        return new NotificationText(m.get("notification.traveler-status-confirmation.title"),
                m.get("notification.traveler-status-confirmation.body"));
    }

    /** DAC7 : première demande du numéro fiscal (neutre, sans menace, jamais bloquante). */
    public static NotificationText taxInfoRequest(Messages m) {
        return new NotificationText(m.get("notification.tax-info-request.title"),
                m.get("notification.tax-info-request.body"));
    }

    /** DAC7, collecte ciblée : pays de résidence inconnu, on ne demande QUE le pays (sans parler d'impôt). */
    public static NotificationText taxResidenceRequest(Messages m) {
        return new NotificationText(m.get("notification.tax-residence-request.title"),
                m.get("notification.tax-residence-request.body"));
    }

    /** DAC7 : rappel 1 ou 2 du numéro fiscal (jamais de troisième). */
    public static NotificationText taxInfoReminder(Messages m) {
        return new NotificationText(m.get("notification.tax-info-reminder.title"),
                m.get("notification.tax-info-reminder.body"));
    }

    /**
     * DAC7 : récapitulatif annuel, titre et phrase courte SANS montant (push, écran verrouillé) ; le détail par
     * trimestre ({@link #taxStatementDetail}) ne part que par e-mail.
     */
    public static NotificationText taxStatement(Messages m, int year) {
        return new NotificationText(m.get("notification.tax-statement.title", year),
                m.get("notification.tax-statement.body", year));
    }

    /**
     * Détail du récapitulatif annuel DAC7 (corps complet, gardé en entier dans la boîte Annonces et repris par
     * l'e-mail) : une phrase par trimestre, puis le total, en montants entiers tels que transmis.
     *
     * @param quarters pour chaque trimestre, dans l'ordre : {net, opérations, frais}
     */
    public static String taxStatementDetail(Messages m, int year, java.util.List<long[]> quarters) {
        return taxStatementDetail(m, year, quarters, "EUR");
    }

    /** Idem, dans la devise transmise à l'administration (code ISO : EUR, XOF...). */
    public static String taxStatementDetail(Messages m, int year, java.util.List<long[]> quarters, String currency) {
        String unit = "EUR".equals(currency) ? "€" : currency;
        StringBuilder text = new StringBuilder(m.get("notification.tax-statement.detail.intro", year));
        long net = 0;
        long operations = 0;
        long fees = 0;
        for (int i = 0; i < quarters.size(); i++) {
            long[] q = quarters.get(i);
            text.append(' ').append(m.get("notification.tax-statement.detail.quarter", i + 1, q[0], q[1], q[2],
                    unit));
            net += q[0];
            operations += q[1];
            fees += q[2];
        }
        text.append(' ').append(m.get("notification.tax-statement.detail.total", year, net, operations, fees,
                unit));
        text.append(' ').append(m.get("notification.tax-statement.detail.outro"));
        return text.toString();
    }

    public static NotificationText gpProRevoked(Messages m) {
        return new NotificationText(m.get("notification.gp-pro-revoked.title"), m.get("notification.gp-pro-revoked.body"));
    }

    public static NotificationText kycVerified(Messages m) {
        return new NotificationText(m.get("notification.kyc-verified.title"), m.get("notification.kyc-verified.body"));
    }

    public static NotificationText kycActionRequired(Messages m) {
        return new NotificationText(m.get("notification.kyc-action-required.title"),
                m.get("notification.kyc-action-required.body"));
    }

    /** Revocation par un administrateur : jamais son motif interne, seulement l'action attendue. */
    public static NotificationText kycRevoked(Messages m) {
        return new NotificationText(m.get("notification.kyc-revoked.title"), m.get("notification.kyc-revoked.body"));
    }

    public static NotificationText kycReset(Messages m) {
        return new NotificationText(m.get("notification.kyc-reset.title"), m.get("notification.kyc-reset.body"));
    }

    /**
     * Relance « première action » après KYC. variant : sender-trips, sender-none, traveler-packages,
     * traveler-none, unknown. Les variantes avec offres comptent les trajets ou colis (pluriel .one/.other).
     */
    public static NotificationText firstActionReminder(Messages m, String variant, long count) {
        String prefix = "notification.first-action." + variant;
        boolean counted = "sender-trips".equals(variant) || "traveler-packages".equals(variant);
        String body = counted
                ? m.plural(prefix + ".body", count, String.valueOf(count))
                : m.get(prefix + ".body");
        return new NotificationText(m.get(prefix + ".title"), body);
    }

    /**
     * Relance de vérification d'identité. reminderCase : incomplete ou rejected ; attempt : 1 à 3.
     * Textes plus longs que les caps push : le contenu est celui validé par le produit.
     */
    public static NotificationText kycVerificationReminder(Messages m, String reminderCase, int attempt) {
        String prefix = "notification.kyc-reminder." + reminderCase + "." + attempt;
        return new NotificationText(m.get(prefix + ".title"), m.get(prefix + ".body"));
    }

    public static NotificationText stripeOnboardingIncomplete(Messages m) {
        return new NotificationText(m.get("notification.stripe-onboarding-incomplete.title"),
                m.get("notification.stripe-onboarding-incomplete.body"));
    }

    public static NotificationText cardExpiring(Messages m, String brand, String last4) {
        String b = brand == null || brand.isBlank() ? m.get("notification.card-expiring.default-brand") : truncateAtWord(brand.trim(), 16);
        String l = last4 == null || last4.isBlank() ? "****" : last4;
        return new NotificationText(m.get("notification.card-expiring.title"),
                m.get("notification.card-expiring.body", b, l));
    }

    /** Récapitulatif du matin : push retenus pendant les heures calmes. */
    public static NotificationText nightDigest(Messages m, int count) {
        return new NotificationText(m.get("notification.night-digest.title"),
                m.plural("notification.night-digest.body", count, String.valueOf(count)));
    }

    public static NotificationText cardExpired(Messages m, String brand, String last4) {
        String b = brand == null || brand.isBlank() ? m.get("notification.card-expiring.default-brand") : truncateAtWord(brand.trim(), 16);
        String l = last4 == null || last4.isBlank() ? "****" : last4;
        return new NotificationText(m.get("notification.card-expired.title"),
                m.get("notification.card-expired.body", b, l));
    }

    // ── Annonces et compte ───────────────────────────────────────────────────

    /** Demande de suppression de compte annulée par l'équipe (compte encore en délai de grâce). */
    public static NotificationText accountDeletionCancelledByAdmin(Messages m) {
        return new NotificationText(m.get("notification.account-deletion-cancelled.title"),
                m.get("notification.account-deletion-cancelled.body"));
    }

    public static NotificationText accountSuspended(Messages m) {
        return new NotificationText(m.get("notification.account-suspended.title"),
                m.get("notification.account-suspended.body"));
    }

    public static NotificationText messagingMuted(Messages m) {
        return new NotificationText(m.get("notification.messaging-muted.title"),
                m.get("notification.messaging-muted.body"));
    }

    /**
     * Avertissement de modération. La note est libre : c'est une annonce, donc
     * le service garde le texte complet dans {@code fullBody} et résume le corps.
     */
    public static NotificationText adminWarning(Messages m, String note) {
        String body = note == null || note.isBlank() ? m.get("notification.admin-warning.default-body") : note.trim();
        return new NotificationText(m.get("notification.admin-warning.title"), body);
    }

    /** Signalement traité : un remerciement, jamais la décision ni la sanction. */
    public static NotificationText reportResolved(Messages m) {
        return reportResolved(m, null);
    }

    /** Idem, avec le mot du modérateur à la suite du remerciement (jamais la décision elle-même). */
    public static NotificationText reportResolved(Messages m, String reporterMessage) {
        String body = m.get("notification.report-resolved.body");
        if (reporterMessage != null && !reporterMessage.isBlank()) {
            body = body + " " + reporterMessage.trim();
        }
        return new NotificationText(m.get("notification.report-resolved.title"), body);
    }

    /**
     * Solde corrigé à la main par l'équipe. {@code amountText} est déjà formaté
     * ({@code WalletAmountText#format}) ; le motif interne de la correction n'apparaît
     * jamais ici.
     */
    /** Virement Stripe arrivé sur la banque du voyageur ({@code formattedAmount} déjà formaté, peut être vide). */
    public static NotificationText bankPayoutPaid(Messages m, String formattedAmount) {
        boolean noAmount = formattedAmount == null || formattedAmount.isBlank();
        return new NotificationText(m.get("notification.bank-payout-paid.title"),
                noAmount ? m.get("notification.bank-payout-paid.body-no-amount")
                        : m.get("notification.bank-payout-paid.body", formattedAmount));
    }

    // ── Frais d'annulation de l'expéditeur ─────────────────────────────────────────────────────────────

    /**
     * Retenue réglée : l'expéditeur apprend le montant retenu et le montant rendu, montants déjà formatés dans la devise
     * du paiement. Après une absence confirmée ({@code noShow}), le texte le dit : il n'a vu aucun aperçu.
     */
    public static NotificationText cancellationFeeRetained(Messages m, boolean noShow, String retained, String refunded) {
        return new NotificationText(m.get("notification.cancellation-fee.retained.title"),
                m.get(noShow ? "notification.cancellation-fee.retained.no-show.body"
                        : "notification.cancellation-fee.retained.body", retained, refunded));
    }

    /** Dédommagement versé au voyageur après l'annulation fautive de l'expéditeur, net déjà formaté. */
    public static NotificationText cancellationFeePaidOut(Messages m, String amount) {
        return new NotificationText(m.get("notification.cancellation-fee.paid-out.title"),
                m.get("notification.cancellation-fee.paid-out.body", amount));
    }

    /** Virement Stripe vers la banque du voyageur refusé : il doit mettre à jour son compte bancaire. */
    public static NotificationText bankPayoutFailed(Messages m) {
        return new NotificationText(m.get("notification.bank-payout-failed.title"),
                m.get("notification.bank-payout-failed.body"));
    }

    // ── Supplément de prix à la remise ───────────────────────────────────────

    /**
     * Le voyageur demande un supplément : l'expéditeur voit le BRUT et l'heure limite, lue dans le
     * fuseau du trajet (là où se fait la remise).
     */
    public static NotificationText bidSupplementRequested(Messages m, String grossText,
                                                          java.time.ZonedDateTime deadline) {
        String time = deadline.format(java.time.format.DateTimeFormatter.ofPattern(
                m.get("notification.bid-supplement-requested.time-pattern"), m.locale()));
        return new NotificationText(m.get("notification.bid-supplement-requested.title"),
                m.get("notification.bid-supplement-requested.body", grossText, time));
    }

    /** Supplément payé (carte, mobile money) ou accepté en espèces, vu par le voyageur. */
    public static NotificationText bidSupplementPaid(Messages m, String grossText, boolean cash) {
        return new NotificationText(m.get("notification.bid-supplement-paid.title"),
                m.get(cash ? "notification.bid-supplement-paid.cash-body" : "notification.bid-supplement-paid.body",
                        grossText));
    }

    /** Refusé par l'expéditeur : le voyageur transporte au prix prévu ou refuse le colis. */
    public static NotificationText bidSupplementDeclined(Messages m) {
        return new NotificationText(m.get("notification.bid-supplement-declined.title"),
                m.get("notification.bid-supplement-declined.body"));
    }

    public static NotificationText bidSupplementExpiredForTraveler(Messages m) {
        return new NotificationText(m.get("notification.bid-supplement-expired.title"),
                m.get("notification.bid-supplement-declined.body"));
    }

    public static NotificationText bidSupplementExpiredForSender(Messages m) {
        return new NotificationText(m.get("notification.bid-supplement-expired.title"),
                m.get("notification.bid-supplement-expired.sender-body"));
    }

    public static NotificationText bidSupplementWithdrawn(Messages m) {
        return new NotificationText(m.get("notification.bid-supplement-withdrawn.title"),
                m.get("notification.bid-supplement-withdrawn.body"));
    }

    /** Argent du supplément rendu : le brut à l'expéditeur, ou la commission espèces au voyageur. */
    public static NotificationText bidSupplementRefunded(Messages m, String amountText, boolean commissionOnly) {
        return new NotificationText(m.get("notification.bid-supplement-refunded.title"),
                m.get(commissionOnly ? "notification.bid-supplement-refunded.commission-body"
                        : "notification.bid-supplement-refunded.body", amountText));
    }

    public static NotificationText bidSupplementPaidOut(Messages m, String netText) {
        return new NotificationText(m.get("notification.bid-supplement-paid-out.title"),
                m.get("notification.bid-supplement-paid-out.body", netText));
    }

    // ── Modification d'un colis accepté ──────────────────────────────────────

    /**
     * L'expéditeur veut agrandir son colis : le voyageur voit son NET (jamais le brut) et l'heure limite de
     * sa réponse, lue dans le fuseau du trajet.
     */
    public static NotificationText bidAmendmentRequested(Messages m, String netText,
                                                         java.time.ZonedDateTime deadline) {
        String time = deadline.format(java.time.format.DateTimeFormatter.ofPattern(
                m.get("notification.bid-amendment-requested.time-pattern"), m.locale()));
        return new NotificationText(m.get("notification.bid-amendment-requested.title"),
                m.get("notification.bid-amendment-requested.body", netText, time));
    }

    public static NotificationText bidAmendmentReminder(Messages m) {
        return amendmentText(m, "reminder", "body");
    }

    /** Le voyageur doit encore être payé : l'expéditeur règle maintenant (mobile money). */
    public static NotificationText bidAmendmentAcceptedPayNow(Messages m) {
        return amendmentText(m, "accepted", "pay-body");
    }

    /** Acceptée avec une carte : le montant bloqué est débité. */
    public static NotificationText bidAmendmentAcceptedCard(Messages m) {
        return amendmentText(m, "accepted", "card-body");
    }

    /** Acceptée en espèces : le complément se remet en main propre. */
    public static NotificationText bidAmendmentAcceptedCash(Messages m) {
        return amendmentText(m, "accepted", "cash-body");
    }

    /** Acceptée et déjà payée (mobile money confirmé). */
    public static NotificationText bidAmendmentAccepted(Messages m) {
        return amendmentText(m, "accepted", "body");
    }

    /** Refusée par le voyageur. Avec une carte, le montant bloqué est libéré. */
    public static NotificationText bidAmendmentDeclined(Messages m, boolean cardHold) {
        return amendmentText(m, "declined", cardHold ? "card-body" : "body");
    }

    /** Échue pour l'expéditeur : sans réponse du voyageur (carte : montant libéré), ou sans paiement de sa part. */
    public static NotificationText bidAmendmentExpiredForSender(Messages m, boolean unpaid, boolean cardHold) {
        return amendmentText(m, "expired", unpaid ? "sender-unpaid-body"
                : cardHold ? "sender-card-body" : "sender-body");
    }

    /** Échue pour le voyageur : il n'a pas répondu, ou l'expéditeur n'a pas payé après son acceptation. */
    public static NotificationText bidAmendmentExpiredForTraveler(Messages m, boolean unpaid) {
        return amendmentText(m, "expired", unpaid ? "traveler-unpaid-body" : "traveler-body");
    }

    /** Capture de la carte échouée à l'acceptation : l'expéditeur n'a pas été débité. */
    public static NotificationText bidAmendmentCancelledCaptureForSender(Messages m) {
        return amendmentText(m, "cancelled", "sender-capture-body");
    }

    /** Commission du voyageur jamais confirmée : l'expéditeur, qui attendait une réponse, apprend la fin de sa demande. */
    public static NotificationText bidAmendmentCancelledCommissionForSender(Messages m) {
        return amendmentText(m, "cancelled", "sender-commission-body");
    }

    public static NotificationText bidAmendmentCancelledForTraveler(Messages m) {
        return amendmentText(m, "cancelled", "traveler-body");
    }

    public static NotificationText bidAmendmentCancelledBySenderForTraveler(Messages m) {
        return amendmentText(m, "cancelled", "traveler-sender-body");
    }

    public static NotificationText bidAmendmentCancelledCaptureForTraveler(Messages m) {
        return amendmentText(m, "cancelled", "traveler-capture-body");
    }

    public static NotificationText bidAmendmentCancelledCommissionForTraveler(Messages m) {
        return amendmentText(m, "cancelled", "traveler-commission-body");
    }

    /** Le voyageur dit que l'ajout n'a pas été apporté ; payé en ligne, il est remboursé. */
    public static NotificationText bidAmendmentNotBrought(Messages m, boolean refund) {
        return amendmentText(m, "not-brought", refund ? "refund-body" : "body");
    }

    /** Argent de la modification rendu : le brut à l'expéditeur, ou la commission espèces au voyageur. */
    public static NotificationText bidAmendmentRefunded(Messages m, String amountText, boolean commissionOnly) {
        return new NotificationText(m.get("notification.bid-amendment-refunded.title"),
                m.get(commissionOnly ? "notification.bid-amendment-refunded.commission-body"
                        : "notification.bid-amendment-refunded.body", amountText));
    }

    private static NotificationText amendmentText(Messages m, String name, String bodyKey) {
        return new NotificationText(m.get("notification.bid-amendment-" + name + ".title"),
                m.get("notification.bid-amendment-" + name + "." + bodyKey));
    }

    /** Recharge mobile money créditée sur le portefeuille, avec le montant et l'opérateur. */
    public static NotificationText walletTopupConfirmed(Messages m, String amountText, String providerLabel) {
        return new NotificationText(m.get("notification.wallet-topup-confirmed.title"),
                m.get("notification.wallet-topup-confirmed.body", amountText, providerLabel));
    }

    /**
     * Recharge mobile money non aboutie. Le motif est la forme COURTE du code Yadony
     * ({@code notification.wallet-topup-failed.reason.<code>}), pas la phrase de l'écran
     * ({@code topup.failure.<code>}) : celle-ci, avec l'opérateur, faisait 112 caractères pour
     * un cap de 72. L'écran de la recharge garde le texte complet. {@code failureCode} est le
     * code Yadony déjà normalisé ({@code PawapayFailureCodes.toYadony}).
     */
    public static NotificationText walletTopupFailed(Messages m, String amountText, String failureCode) {
        return new NotificationText(m.get("notification.wallet-topup-failed.title"),
                m.get("notification.wallet-topup-failed.body", amountText,
                        m.get("notification.wallet-topup-failed.reason." + failureCode)));
    }

    public static NotificationText walletAdjustedByAdmin(Messages m, boolean credit, String amountText) {
        String key = credit ? "notification.wallet-admin-credit" : "notification.wallet-admin-debit";
        return new NotificationText(m.get(key + ".title"), m.get(key + ".body", amountText));
    }

    // ── Parrainage ───────────────────────────────────────────────────────────

    /**
     * Premier envoi du filleul livré : le parrain choisit sa récompense. Sans prénom connu,
     * le texte ne nomme pas le filleul.
     */
    public static NotificationText referralRewardAvailable(Messages m, String refereeName) {
        String body = refereeName == null || refereeName.isBlank()
                ? m.get("notification.referral-reward-available.body-anonymous")
                : m.get("notification.referral-reward-available.body", NotificationCaps.shortDisplayName(refereeName));
        return new NotificationText(m.get("notification.referral-reward-available.title"), body);
    }

    /** Rappel choisi par la personne : l'attente de la roue est finie. */
    public static NotificationText wheelReady(Messages m) {
        return new NotificationText(m.get("notification.wheel-ready.title"), m.get("notification.wheel-ready.body"));
    }

    /**
     * Bienvenue du filleul parrainé : son code promo de bienvenue. Le texte suit le code réel : remise
     * sur le prix (« -5 % de réduction ») ou sur les frais Yadony (« jusqu'à -80 % sur les frais »,
     * le minimum de la grille pouvant limiter le gain). Sans prénom de parrain connu, le texte ne le
     * nomme pas. Texte produit plus long que le cap du corps push. La catégorie PAIEMENTS n'est pas
     * raccourcie : le corps complet est enregistré et envoyé tel quel (seul un avertissement est
     * journalisé par {@code NotificationCapsPolicy}).
     */
    public static NotificationText referralWelcome(Messages m, String referrerName, String code,
                                                   PromoDiscountKind kind, int percent) {
        String key = "notification.referral-welcome.body"
                + (kind == PromoDiscountKind.COMMISSION_PERCENT ? "-fee" : "");
        String pct = String.valueOf(percent);
        String body = referrerName == null || referrerName.isBlank()
                ? m.get(key + "-anonymous", code, pct)
                : m.get(key, NotificationCaps.shortDisplayName(referrerName), code, pct);
        return new NotificationText(m.get("notification.referral-welcome.title"), body);
    }

    // ── Support ──────────────────────────────────────────────────────────────

    /** Réponse du support dans un fil que l'utilisateur connaît déjà. */
    public static NotificationText supportReply(Messages m) {
        return new NotificationText(m.get("notification.support-reply.title"),
                m.get("notification.support-reply.body"));
    }

    /**
     * Premier message d'une conversation ouverte par le support : l'utilisateur
     * n'a rien demandé, le corps cite donc le sujet. On raccourcit le sujet (la
     * variable) au mot pour que la phrase assemblée tienne dans le cap, jamais
     * la phrase elle-même. Sujet vide : phrase sans sujet.
     */
    public static NotificationText supportStarted(Messages m, String subject) {
        String title = m.get("notification.support-started.title");
        if (subject == null || subject.isBlank()) {
            return new NotificationText(title, m.get("notification.support-started.default-body"));
        }
        int room = NotificationCaps.BODY_MAX - m.get("notification.support-started.body", "").length();
        String flat = subject.trim().replaceAll("\\s+", " ");
        return new NotificationText(title, m.get("notification.support-started.body", truncateAtWord(flat, room)));
    }

    /** Report du trajet, vu par l'expéditeur : nouvelle date et motif, puis ce qu'il peut faire. */
    // Le motif n'entre pas dans les 72 caractères du corps : il est dans la conversation et l'app.
    public static NotificationText tripRescheduled(Messages m, java.time.LocalDate newDate,
                                                   boolean decisionRequired) {
        String date = newDate.format(java.time.format.DateTimeFormatter.ofPattern(
                m.get("notification.trip-rescheduled.date-pattern"), m.locale()));
        return new NotificationText(m.get("notification.trip-rescheduled.title"),
                m.get(decisionRequired
                        ? "notification.trip-rescheduled-decision.body"
                        : "notification.trip-rescheduled-info.body", date));
    }

    /**
     * Retard annoncé par le voyageur, vu par l'expéditeur d'un colis en route : la nouvelle fourchette
     * d'arrivée estimée. Une fourchette d'un seul jour se dit « le {0} ». Le motif et le message du voyageur
     * n'entrent pas dans le corps : ils sont dans la conversation et l'app.
     */
    public static NotificationText tripDelayed(Messages m, java.time.LocalDate arrivalDate,
                                               java.time.LocalDate arrivalDateMax) {
        var pattern = java.time.format.DateTimeFormatter.ofPattern(
                m.get("notification.trip-delayed.date-pattern"), m.locale());
        String from = arrivalDate.format(pattern);
        String body = arrivalDate.equals(arrivalDateMax)
                ? m.get("notification.trip-delayed-single.body", from)
                : m.get("notification.trip-delayed.body", from, arrivalDateMax.format(pattern));
        return new NotificationText(m.get("notification.trip-delayed.title"), body);
    }

    /** Report accepté par l'expéditeur, vu par le voyageur. Prénom seul, générique s'il manque. */
    public static NotificationText tripRescheduleKept(Messages m, String senderFirstName) {
        String who = senderFirstName == null || senderFirstName.isBlank()
                ? m.get("notification.fallback.sender")
                : shortDisplayName(senderFirstName);
        return new NotificationText(m.get("notification.trip-reschedule-kept.title"),
                m.get("notification.trip-reschedule-kept.body", who));
    }

    public static NotificationText tripRescheduleWithdrawn(Messages m) {
        return new NotificationText(m.get("notification.trip-reschedule-withdrawn.title"),
                m.get("notification.trip-reschedule-withdrawn.body"));
    }

    // ── Destinataire qui suit son colis dans l'app (lot 2) ───────────────────

    /** Colis rattaché au compte du destinataire. Prénom de l'expéditeur seulement. */
    public static NotificationText recipientParcelIncoming(Messages m, String senderFirstName,
                                                           String departureCity, String arrivalCity) {
        String who = senderFirstName == null || senderFirstName.isBlank()
                ? m.get("notification.fallback.sender")
                : shortDisplayName(senderFirstName);
        String body = departureCity == null || arrivalCity == null
                ? m.get("notification.recipient-incoming.no-route.body", who)
                : m.get("notification.recipient-incoming.body", who, departureCity, arrivalCity);
        return new NotificationText(m.get("notification.recipient-incoming.title"), body);
    }

    /** Au destinataire de confiance (invitation acceptée) : colis rattaché d'emblée, simple annonce. */
    public static NotificationText recipientParcelAnnounced(Messages m, String senderFirstName) {
        return new NotificationText(m.get("notification.recipient-announced.title"),
                m.get("notification.recipient-announced.body", who(m, senderFirstName, "notification.fallback.sender")));
    }

    // ── Invitations au carnet de destinataires (lot 4) ───────────────────────

    /** À l'invité : un expéditeur veut l'ajouter à ses destinataires. */
    public static NotificationText callMissed(Messages m, String callerFirstName) {
        return new NotificationText(m.get("notification.call-missed.title"),
                m.get("notification.call-missed.body", who(m, callerFirstName, "notification.fallback.sender")));
    }

    public static NotificationText recipientInvitation(Messages m, String inviterFirstName) {
        return new NotificationText(m.get("notification.recipient-invitation.title"),
                m.get("notification.recipient-invitation.body", who(m, inviterFirstName, "notification.fallback.sender")));
    }

    /** À l'inviteur : l'invité a accepté, ses colis lui seront rattachés directement. */
    public static NotificationText recipientInvitationAccepted(Messages m, String inviteeFirstName) {
        return new NotificationText(m.get("notification.recipient-invitation-accepted.title"),
                m.get("notification.recipient-invitation-accepted.body",
                        who(m, inviteeFirstName, "notification.fallback.recipient")));
    }

    /** À l'inviteur : l'invité a refusé ; {@code target} est la cible masquée, jamais un numéro ou un e-mail complet. */
    public static NotificationText recipientInvitationDeclined(Messages m, String target) {
        return new NotificationText(m.get("notification.recipient-invitation-declined.title"),
                m.get("notification.recipient-invitation-declined.body", target));
    }

    /** À l'invité : l'inviteur l'a retiré de ses destinataires, ses colis ne lui sont plus rattachés. */
    public static NotificationText recipientInvitationRemoved(Messages m, String inviterFirstName) {
        return new NotificationText(m.get("notification.recipient-invitation-removed.title"),
                m.get("notification.recipient-invitation-removed.body",
                        who(m, inviterFirstName, "notification.fallback.sender")));
    }

    private static String who(Messages m, String firstName, String fallbackKey) {
        return firstName == null || firstName.isBlank() ? m.get(fallbackKey) : shortDisplayName(firstName);
    }

    public static NotificationText recipientParcelDeparted(Messages m) {
        return new NotificationText(m.get("notification.recipient-departed.title"),
                m.get("notification.recipient-departed.body"));
    }

    /** Destinataire, DEPART d'un trajet avec magasin de départ : le colis est au magasin, pas encore en route. */
    public static NotificationText recipientParcelAtDepartureStore(Messages m) {
        return new NotificationText(m.get("notification.recipient-departed.title.store"),
                m.get("notification.recipient-departed.body"));
    }

    /** La ville descend dans le corps : jamais de ville dans un titre. */
    public static NotificationText recipientParcelArrived(Messages m, String arrivalCity) {
        String body = arrivalCity == null || arrivalCity.isBlank()
                ? m.get("notification.recipient-arrived.no-city.body")
                : m.get("notification.recipient-arrived.body", arrivalCity);
        return new NotificationText(m.get("notification.recipient-arrived.title"), body);
    }

    public static NotificationText recipientParcelDelivered(Messages m) {
        return new NotificationText(m.get("notification.recipient-delivered.title"),
                m.get("notification.recipient-delivered.body"));
    }

    /** Au destinataire : le transport de son colis est annulé (trajet, expéditeur, absence…). */
    public static NotificationText recipientParcelCancelled(Messages m) {
        return new NotificationText(m.get("notification.recipient-cancelled.title"),
                m.get("notification.recipient-cancelled.body"));
    }

    /** À l'ancien destinataire : l'expéditeur a changé de destinataire, le colis n'est plus pour lui. */
    public static NotificationText recipientParcelReassigned(Messages m) {
        return new NotificationText(m.get("notification.recipient-reassigned.title"),
                m.get("notification.recipient-reassigned.body"));
    }

    /** Au voyageur : l'expéditeur a changé le destinataire d'un colis. */
    public static NotificationText recipientChanged(Messages m) {
        return new NotificationText(m.get("notification.recipient-changed.title"),
                m.get("notification.recipient-changed.body"));
    }

    /** Au destinataire : le voyageur a reporté le trajet de son colis. */
    public static NotificationText recipientParcelRescheduled(Messages m) {
        return new NotificationText(m.get("notification.recipient-rescheduled.title"),
                m.get("notification.recipient-rescheduled.body"));
    }

    /** Au destinataire : le voyageur a modifié les instructions de retrait après l'arrivée. */
    public static NotificationText recipientPickupUpdated(Messages m) {
        return new NotificationText(m.get("notification.recipient-pickup-updated.title"),
                m.get("notification.recipient-pickup-updated.body"));
    }

    /** À l'expéditeur : le destinataire a confirmé, il suit le colis dans l'app. */
    public static NotificationText recipientConfirmed(Messages m, String recipientFirstName) {
        String who = recipientFirstName == null || recipientFirstName.isBlank()
                ? m.get("notification.fallback.recipient")
                : shortDisplayName(recipientFirstName);
        return new NotificationText(m.get("notification.recipient-confirmed.title"),
                m.get("notification.recipient-confirmed.body", who));
    }

    /** À l'expéditeur : le titulaire du numéro dit que le colis n'est pas pour lui. */
    public static NotificationText recipientDeclined(Messages m) {
        return new NotificationText(m.get("notification.recipient-declined.title"),
                m.get("notification.recipient-declined.body"));
    }

    /** Au voyageur : le titulaire du numéro a refusé le colis avant de le confirmer. */
    public static NotificationText recipientDeclinedToTraveler(Messages m) {
        return new NotificationText(m.get("notification.recipient-declined.traveler-title"),
                m.get("notification.recipient-declined.traveler-body"));
    }

    /** À l'expéditeur : le destinataire a refusé, le voyageur demande d'en désigner un autre. */
    public static NotificationText recipientReplacementRequested(Messages m) {
        return new NotificationText(m.get("notification.recipient-replacement-requested.title"),
                m.get("notification.recipient-replacement-requested.body"));
    }

    /** À l'expéditeur : le destinataire confirmé s'est retiré du colis (FLUTTER-9F). */
    public static NotificationText recipientWithdrawnToSender(Messages m, String recipientFirstName) {
        return new NotificationText(m.get("notification.recipient-withdrawn.title"),
                m.get("notification.recipient-withdrawn.sender-body",
                        who(m, recipientFirstName, "notification.fallback.recipient")));
    }

    /** Au voyageur : le destinataire confirmé s'est retiré du colis (FLUTTER-9F). */
    public static NotificationText recipientWithdrawnToTraveler(Messages m, String recipientFirstName) {
        return new NotificationText(m.get("notification.recipient-withdrawn.title"),
                m.get("notification.recipient-withdrawn.traveler-body",
                        who(m, recipientFirstName, "notification.fallback.recipient")));
    }
}

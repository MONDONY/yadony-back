package com.yadony.api.notifications;

import com.yadony.api.matching.events.BidCreatedEvent;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;

/**
 * « Transport payé » au voyageur quand l'expéditeur a payé par carte le prix convenu dans le fil d'un trajet
 * (recette staging du 15/12 : le fil du voyageur restait sur « Paiement » faute de push), colis ordinaire ou achat
 * en ligne.
 *
 * <p><b>Déclencheur.</b> {@link BidCreatedEvent} marqué {@link BidCreatedEvent#isNegotiated() négocié}, et non
 * {@code PaymentEscrowReadyEvent} : ce dernier n'est publié que par le webhook Stripe, alors que l'app confirme le
 * paiement elle-même juste après la feuille Stripe ({@code POST /bids/{id}/confirm-payment}), qui fait passer le
 * paiement en séquestre sans le publier ; le webhook qui arrive ensuite trouve le paiement déjà en séquestre et ne
 * publie plus rien. {@code BidCreatedEvent} est publié par la promotion du colis
 * ({@code AWAITING_PAYMENT → PAYMENT_ESCROWED}), quel que soit le chemin qui la gagne.
 *
 * <p><b>Une seule push par paiement.</b> L'unicité est tenue en amont, comme pour le dépôt mobile money
 * ({@code markEscrowIfPending}) : la promotion est une écriture conditionnelle
 * ({@code promoteToEscrowedIfAwaitingPayment}), seul son gagnant publie l'événement ; une confirmation rejouée, un
 * webhook rejoué ou arrivé après la confirmation ne publient rien.
 *
 * <p><b>Contrat avec l'app.</b> Type {@code bid_negotiation_message} (le tap ouvre le fil, et le fil ouvert se relit à
 * toute push portant son {@code bidId}), {@code event=PAYMENT_RECEIVED}. Le serveur applique ses règles d'envoi au
 * type effectif {@link NotificationTypes#BID_NEGOTIATION_PAYMENT_RECEIVED} : toujours actif, jamais retenu par le
 * délai de calme des messages du fil. Pour un prix négocié, {@link NotificationDispatcher#onBidCreated} n'envoie plus
 * « Nouvelle demande d'envoi » : une seule push.
 *
 * <p>Destinataire : le voyageur seul, par {@link NotificationDispatcher#notifyUser} (pas de règle de blocage sur un
 * paiement engagé). Ni montant, ni nom, ni adresse dans le texte. Les accords en espèces ({@code CashBidCreatedEvent})
 * et mobile money ({@code MOBILE_MONEY_PAYMENT_CONFIRMED}) ont leurs propres notifications.
 */
@Component
public class BidNegotiationPaymentNotificationListener {

    private final NotificationDispatcher dispatcher;

    public BidNegotiationPaymentNotificationListener(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onBidCreated(BidCreatedEvent event) {
        if (!event.isNegotiated() || event.getTravelerId() == null || event.getBidId() == null) {
            return;
        }
        NotificationText text = NotificationTexts.bidNegotiationPaymentReceived(
                dispatcher.messagesFor(event.getTravelerId()));
        dispatcher.notifyUser(event.getTravelerId(), text.title(), text.body(), Map.of(
                "type", NotificationTypes.BID_NEGOTIATION_MESSAGE,
                "bidId", event.getBidId().toString(),
                NotificationTypes.EVENT_KEY, NotificationTypes.PAYMENT_RECEIVED_EVENT));
    }
}

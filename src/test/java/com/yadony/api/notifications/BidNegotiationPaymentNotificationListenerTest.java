package com.yadony.api.notifications;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.events.BidCreatedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * « Transport payé » au voyageur après le paiement carte d'un prix convenu dans le fil du trajet (recette staging du
 * 15/12). Vrai {@link NotificationDispatcher}, push et feed en bouchons : on éprouve ce qui part vraiment.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Paiement carte d'un accord négocié : une push « Transport payé » au voyageur")
class BidNegotiationPaymentNotificationListenerTest {

    @Mock FcmService fcmService;
    @Mock SmsService smsService;
    @Mock UserRepository userRepository;
    @Mock NotificationService notificationService;
    @Mock BlockVisibility blockVisibility;

    private final UUID bidId = UUID.randomUUID();
    private final UUID announcementId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();

    private final com.yadony.api.payments.pawapay.PawapayProperties pawapay =
            new com.yadony.api.payments.pawapay.PawapayProperties(true, "https://x", "t", false, 30,
                    "https://api.test", "yadony://bids/%s/mobile-money/awaiting",
                    "yadony://negotiations/%s/mobile-money/awaiting", "yadony://payments/wallet",
                    new com.yadony.api.payments.pawapay.PawapayProperties.BalanceMin(BigDecimal.ZERO, BigDecimal.ZERO));

    private NotificationDispatcher dispatcher;
    private BidNegotiationPaymentNotificationListener listener;

    @BeforeEach
    void setUp() throws Exception {
        dispatcher = dispatcher(TestMessages.resolver());
        listener = new BidNegotiationPaymentNotificationListener(dispatcher);
        NotificationEntity saved = new NotificationEntity(UUID.randomUUID(), "STUB", "stub", "stub", Map.of(), false);
        var id = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
        id.setAccessible(true);
        id.set(saved, UUID.randomUUID());
        lenient().when(notificationService.persist(any(), any(), any(), any(), any(), anyBoolean())).thenReturn(saved);
    }

    private NotificationDispatcher dispatcher(MessagesResolver resolver) {
        return new NotificationDispatcher(fcmService, smsService, userRepository, notificationService,
                blockVisibility, pawapay, resolver);
    }

    private BidCreatedEvent paid(boolean negotiated) {
        return new BidCreatedEvent(bidId, announcementId, travelerId, senderId, "Mariama",
                new BigDecimal("5"), "Paris → Dakar", negotiated);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Map<String, String> pushedData() {
        ArgumentCaptor<Map> data = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(travelerId), any(), any(), data.capture());
        return data.getValue();
    }

    @Test
    @DisplayName("après commit, sur un fil à part, dans sa propre transaction")
    void runsAfterCommit_async_inItsOwnTransaction() throws NoSuchMethodException {
        Method m = BidNegotiationPaymentNotificationListener.class.getMethod("onBidCreated", BidCreatedEvent.class);

        assertThat(m.getAnnotation(TransactionalEventListener.class).phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
        assertThat(m.getAnnotation(Async.class)).isNotNull();
        assertThat(m.getAnnotation(Transactional.class).propagation()).isEqualTo(Propagation.REQUIRES_NEW);
    }

    @Test
    @DisplayName("prix négocié : une push au voyageur, jamais à l'expéditeur, données exactes, texte en français")
    void negotiated_onePushToTheTraveler_exactData_french() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        listener.onBidCreated(paid(true));

        verify(fcmService, times(1)).sendToUser(eq(travelerId), eq("Transport payé"),
                eq("L'expéditeur a payé le transport. Ouvrez le colis pour la suite."), any());
        verify(fcmService, never()).sendToUser(eq(senderId), any(), any(), any());
        assertThat(pushedData())
                .containsEntry("type", "bid_negotiation_message")
                .containsEntry("bidId", bidId.toString())
                .containsEntry("event", "PAYMENT_RECEIVED")
                .containsKey("notificationId")
                .hasSize(4);
        // Le feed garde le type que l'app sait ouvrir (le fil), pas de repli SMS : ce n'est pas un type critique.
        verify(notificationService).persist(eq(travelerId), eq("bid_negotiation_message"), eq("Transport payé"),
                any(), eq(Map.of("type", "bid_negotiation_message", "bidId", bidId.toString(),
                        "event", "PAYMENT_RECEIVED")), eq(false));
        verifyNoInteractions(smsService, blockVisibility);
    }

    @Test
    @DisplayName("voyageur anglophone : texte en anglais, mêmes données")
    void negotiated_englishTraveler_englishText() {
        listener = new BidNegotiationPaymentNotificationListener(dispatcher(TestMessages.resolver(AppLanguage.EN)));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        listener.onBidCreated(paid(true));

        verify(fcmService).sendToUser(eq(travelerId), eq("Transport paid"),
                eq("The sender paid for the transport. Open the parcel to continue."), any());
        assertThat(pushedData()).containsEntry("type", "bid_negotiation_message")
                .containsEntry("event", "PAYMENT_RECEIVED");
    }

    @Test
    @DisplayName("ni montant, ni nom, ni corridor dans le texte (écran verrouillé)")
    void negotiated_textCarriesNoAmountNameOrCorridor() {
        listener.onBidCreated(paid(true));

        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(fcmService).sendToUser(eq(travelerId), title.capture(), body.capture(), any());
        assertThat(title.getValue() + " " + body.getValue())
                .doesNotContain("Mariama").doesNotContain("Paris").doesNotContain("Dakar")
                .doesNotContain("€").doesNotContainPattern("\\d");
    }

    @Test
    @DisplayName("demande à prix ferme (pas de négociation) : rien, la « Nouvelle demande d'envoi » reste au dispatcher")
    void notNegotiated_nothing() {
        listener.onBidCreated(paid(false));

        verifyNoInteractions(fcmService, notificationService);
    }

    @Test
    @DisplayName("voyageur sans jeton FCM : aucune erreur, la ligne reste dans son feed")
    void travelerWithoutToken_noError_stillInFeed() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(false);

        assertThatCode(() -> listener.onBidCreated(paid(true))).doesNotThrowAnyException();

        verify(notificationService).persist(eq(travelerId), eq("bid_negotiation_message"), any(), any(), any(),
                eq(false));
    }

    @Test
    @DisplayName("une seule push pour le paiement : le dispatcher n'envoie plus « Nouvelle demande d'envoi »")
    void negotiated_dispatcherAndListenerTogether_sendExactlyOnePush() {
        BidCreatedEvent event = paid(true);

        dispatcher.onBidCreated(event);
        listener.onBidCreated(event);

        verify(fcmService, times(1)).sendToUser(any(), any(), any(), any());
        assertThat(pushedData()).containsEntry("event", "PAYMENT_RECEIVED");
        verify(notificationService, never()).persist(any(), eq("BID_CREATED"), any(), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("événement incomplet (voyageur ou colis absent) : rien, jamais d'erreur")
    void incompleteEvent_nothing() {
        listener.onBidCreated(new BidCreatedEvent(bidId, announcementId, null, senderId, null, null, null, true));
        listener.onBidCreated(new BidCreatedEvent(null, announcementId, travelerId, senderId, null, null, null, true));

        verifyNoInteractions(fcmService, notificationService);
    }
}

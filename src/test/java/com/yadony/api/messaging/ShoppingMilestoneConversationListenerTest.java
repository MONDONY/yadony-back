package com.yadony.api.messaging;

import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.events.BidAcceptedEvent;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.events.MobileMoneyPaymentConfirmedEvent;
import com.yadony.api.shopping.events.ShoppingFirstOrderRecordedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static com.yadony.api.messaging.SystemTextMatchers.text;
import static org.mockito.ArgumentMatchers.eq;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Étapes d'un achat en ligne écrites dans la conversation du colis (refonte R3) : transport réglé, commande passée. */
@ExtendWith(MockitoExtension.class)
class ShoppingMilestoneConversationListenerTest {

    private static final String PAID = "Le transport est payé. Les messages vocaux et les appels sont ouverts.";
    private static final String CASH = "Le colis est confirmé. Les messages vocaux et les appels sont ouverts.";

    @Mock BidRepository bidRepository;
    @Mock ConversationService conversationService;
    @Mock FirestoreService firestoreService;

    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();

    private ShoppingMilestoneConversationListener listener(AppLanguage language) {
        return new ShoppingMilestoneConversationListener(bidRepository, conversationService, firestoreService,
                TestMessages.resolver(language));
    }

    private void bid(BidStatus status, PaymentMethod method, ParcelKind kind) {
        BidEntity bid = new BidEntity();
        bid.setSenderId(senderId);
        bid.setStatus(status);
        bid.setPaymentMethod(method);
        bid.setParcelKind(kind);
        lenient().when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        lenient().when(conversationService.openShoppingConversation(bidId, senderId, travelerId))
                .thenReturn(new ConversationEntity(bidId, senderId, travelerId, "conv-1"));
    }

    private BidAcceptedEvent accepted(boolean mobileMoney, boolean shopping) {
        return new BidAcceptedEvent(bidId, senderId, travelerId, UUID.randomUUID(), mobileMoney, shopping);
    }

    @Test
    void cardPaid_oneMessageUnderAFixedId() {
        bid(BidStatus.ACCEPTED, PaymentMethod.STRIPE, ParcelKind.SHOPPING);
        listener(AppLanguage.FR).onBidAccepted(accepted(false, true));
        verify(firestoreService).addSystemMessageOnce(eq("conv-1"), eq("shopping-settled"), text(PAID));
    }

    @Test
    void cashConfirmed_saysConfirmed_neverPaid() {
        bid(BidStatus.ACCEPTED, PaymentMethod.CASH, ParcelKind.SHOPPING);
        listener(AppLanguage.FR).onBidAccepted(accepted(false, true));
        verify(firestoreService).addSystemMessageOnce(eq("conv-1"), eq("shopping-settled"), text(CASH));
    }

    /** Mobile money : l'accord publie BidAcceptedEvent AVANT le dépôt. La conversation s'ouvre, rien n'est annoncé. */
    @Test
    void mobileMoney_announcedOnlyOncePaid() {
        bid(BidStatus.AWAITING_PAYMENT, PaymentMethod.MOBILE_MONEY, ParcelKind.SHOPPING);
        ShoppingMilestoneConversationListener listener = listener(AppLanguage.FR);
        listener.onBidAccepted(accepted(true, true));
        verify(conversationService).openShoppingConversation(bidId, senderId, travelerId);
        verifyNoInteractions(firestoreService);

        bid(BidStatus.ACCEPTED, PaymentMethod.MOBILE_MONEY, ParcelKind.SHOPPING);
        listener.onMobileMoneyConfirmed(new MobileMoneyPaymentConfirmedEvent(bidId, senderId, travelerId,
                new BigDecimal("40.00"), "XOF", true));
        verify(firestoreService).addSystemMessageOnce(eq("conv-1"), eq("shopping-settled"), text(PAID));
    }

    @Test
    void firstOrder_isAnnounced_inTheSendersLanguage() {
        bid(BidStatus.ACCEPTED, PaymentMethod.STRIPE, ParcelKind.SHOPPING);
        listener(AppLanguage.EN).onFirstOrder(new ShoppingFirstOrderRecordedEvent(bidId, senderId, travelerId));
        verify(firestoreService).addSystemMessageOnce(eq("conv-1"), eq("shopping-ordered"),
                text("The order has been placed with the shop."));
    }

    @Test
    void ordinaryParcel_nothing() {
        bid(BidStatus.ACCEPTED, PaymentMethod.STRIPE, ParcelKind.STANDARD);
        ShoppingMilestoneConversationListener listener = listener(AppLanguage.FR);
        listener.onBidAccepted(accepted(false, false));
        listener.onMobileMoneyConfirmed(new MobileMoneyPaymentConfirmedEvent(bidId, senderId, travelerId,
                new BigDecimal("40.00"), "XOF"));
        verify(conversationService, never()).openShoppingConversation(any(), any(), any());
        verifyNoInteractions(firestoreService);
    }

    @Test
    void messagingDown_neverBreaksThePayment() {
        bid(BidStatus.ACCEPTED, PaymentMethod.STRIPE, ParcelKind.SHOPPING);
        doThrow(new RuntimeException("firestore")).when(firestoreService).addSystemMessageOnce(any(), any(), any());
        assertThatCode(() -> listener(AppLanguage.FR).onBidAccepted(accepted(false, true)))
                .doesNotThrowAnyException();
    }
}

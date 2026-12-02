package com.yadony.api.gppro;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.gppro.dto.CompanyProofRequest;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Petites classes du justificatif de société : entité, contrôleur, relance planifiée, rappel après livraison. */
class CompanyProofSmallClassesTest {

    private final CompanyProofService service = mock(CompanyProofService.class);

    @Test
    void entity_exposesItsFieldsButToStringNeverShowsTheNumber() {
        UUID userId = UUID.randomUUID();
        CompanyProofEntity proof = new CompanyProofEntity(userId, "SIREN 123 456 789");

        assertThat(proof.getUserId()).isEqualTo(userId);
        assertThat(proof.getBusinessRegistrationNumber()).isEqualTo("SIREN 123 456 789");
        assertThat(proof.getStatus()).isEqualTo(CompanyProofStatus.PENDING);
        assertThat(proof.getDecidedBy()).isNull();
        assertThat(proof.getDecidedAt()).isNull();
        assertThat(proof.getDecisionReason()).isNull();
        assertThat(proof.toString()).contains("PENDING").doesNotContain("SIREN");
    }

    @Test
    void controller_withoutPrincipal_throws401() {
        CompanyProofController controller = new CompanyProofController(service);
        CompanyProofRequest request = new CompanyProofRequest("SIREN 123 456 789", List.of());

        assertThatThrownBy(() -> controller.submit(null, request))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus().value()).isEqualTo(401));
        assertThatThrownBy(() -> controller.submit(" ", request))
                .isInstanceOf(YadonyBusinessException.class);
        verify(service, never()).submit(any(), any());
    }

    @Test
    void scheduler_keepsGoingWhenOneCompanyFails() {
        UUID failing = UUID.randomUUID();
        UUID fine = UUID.randomUUID();
        when(service.companiesDueForReminder()).thenReturn(List.of(failing, fine));
        when(service.remindIfDue(failing)).thenThrow(new IllegalStateException("boom"));
        when(service.remindIfDue(fine)).thenReturn(true);

        new CompanyProofReminderScheduler(service).run();

        verify(service).remindIfDue(fine);
    }

    @Test
    void cashListener_swallowsFailuresAndIgnoresMissingTraveler() {
        BidRepository bids = mock(BidRepository.class);
        CompanyProofCashReminderListener listener = new CompanyProofCashReminderListener(bids, service);
        UUID bidId = UUID.randomUUID();
        UUID traveler = UUID.randomUUID();
        BidEntity bid = new BidEntity();
        bid.setPaymentMethod(PaymentMethod.CASH);
        when(bids.findById(bidId)).thenReturn(Optional.of(bid));
        doThrow(new IllegalStateException("boom")).when(service).remindAfterCashDelivery(traveler);

        // Le rappel échoue : l'écouteur avale l'erreur (la livraison n'en dépend pas).
        listener.onDeliveryConfirmed(new DeliveryConfirmedEvent(bidId, UUID.randomUUID(), traveler));
        verify(service).remindAfterCashDelivery(traveler);
        verify(bids).findById(bidId);

        // Sans voyageur : ni recherche du colis ni rappel.
        org.mockito.Mockito.clearInvocations(bids, service);
        listener.onDeliveryConfirmed(new DeliveryConfirmedEvent(bidId, UUID.randomUUID(), null));
        org.mockito.Mockito.verifyNoInteractions(bids, service);

        // Colis payé autrement qu'en espèces : aucun rappel.
        BidEntity card = new BidEntity();
        card.setPaymentMethod(PaymentMethod.STRIPE);
        UUID cardBid = UUID.randomUUID();
        when(bids.findById(cardBid)).thenReturn(Optional.of(card));
        listener.onDeliveryConfirmed(new DeliveryConfirmedEvent(cardBid, UUID.randomUUID(), traveler));
        verify(service, never()).remindAfterCashDelivery(any());
    }
}

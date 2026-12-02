package com.yadony.api.cancellation;

import com.yadony.api.tracking.declaration.DeclarationStage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CancellationAbsenceReportLookupTest {

    private static final UUID BID_ID = UUID.randomUUID();

    @Mock private CancellationRepository cancellationRepository;
    private CancellationAbsenceReportLookup lookup;

    @BeforeEach
    void setUp() {
        lookup = new CancellationAbsenceReportLookup(cancellationRepository);
    }

    @Test
    void lookup_handover_trueWhenSenderNoShowPending_falseWhenResolved() {
        when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.HANDOVER))
                .thenReturn(Optional.of(row("SENDER_NO_SHOW", CancellationScope.HANDOVER,
                        CancellationStatus.PENDING_CONFIRMATION)));
        assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.HANDOVER)).isTrue();

        when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.HANDOVER))
                .thenReturn(Optional.of(row("SENDER_NO_SHOW", CancellationScope.HANDOVER,
                        CancellationStatus.RESOLVED)));
        assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.HANDOVER)).isFalse();
    }

    @Test
    void lookup_handover_trueWhenSenderNoShowContested() {
        when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.HANDOVER))
                .thenReturn(Optional.of(row("SENDER_NO_SHOW", CancellationScope.HANDOVER,
                        CancellationStatus.CONTESTED)));
        assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.HANDOVER)).isTrue();
    }

    @Test
    void lookup_handover_falseWhenConfirmedOrOtherReason() {
        when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.HANDOVER))
                .thenReturn(Optional.of(row("SENDER_NO_SHOW", CancellationScope.HANDOVER,
                        CancellationStatus.CONFIRMED)));
        assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.HANDOVER)).isFalse();

        // Une annulation ordinaire (autre motif) n'est pas un signalement d'absence.
        when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.HANDOVER))
                .thenReturn(Optional.of(row("CHANGE_OF_PLANS", CancellationScope.HANDOVER,
                        CancellationStatus.PENDING_CONFIRMATION)));
        assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.HANDOVER)).isFalse();
    }

    @Test
    void lookup_handover_falseWhenNoRow() {
        when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.HANDOVER))
                .thenReturn(Optional.empty());
        assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.HANDOVER)).isFalse();
    }

    @Test
    void lookup_delivery_trueWhenRecipientNoShowOpen() {
        for (CancellationStatus open : new CancellationStatus[]{
                CancellationStatus.PENDING_CONFIRMATION, CancellationStatus.CONTESTED,
                CancellationStatus.CONFIRMED}) {
            when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.DELIVERY))
                    .thenReturn(Optional.of(row("RECIPIENT_NO_SHOW", CancellationScope.DELIVERY, open)));
            assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.DELIVERY))
                    .as("RECIPIENT_NO_SHOW " + open).isTrue();
        }
    }

    @Test
    void lookup_delivery_trueForTravelerDeliveryNoShow_falseWhenResolved() {
        when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.DELIVERY))
                .thenReturn(Optional.of(row("TRAVELER_DELIVERY_NO_SHOW", CancellationScope.DELIVERY,
                        CancellationStatus.CONTESTED)));
        assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.DELIVERY)).isTrue();

        when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.DELIVERY))
                .thenReturn(Optional.of(row("TRAVELER_DELIVERY_NO_SHOW", CancellationScope.DELIVERY,
                        CancellationStatus.RESOLVED)));
        assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.DELIVERY)).isFalse();
    }

    @Test
    void lookup_delivery_falseWhenNoRowOrNotAnAbsenceReason() {
        when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.DELIVERY))
                .thenReturn(Optional.empty());
        assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.DELIVERY)).isFalse();

        when(cancellationRepository.findByBidIdAndScope(BID_ID, CancellationScope.DELIVERY))
                .thenReturn(Optional.of(row("SENDER_NO_SHOW", CancellationScope.DELIVERY,
                        CancellationStatus.PENDING_CONFIRMATION)));
        assertThat(lookup.hasOpenAbsenceReport(BID_ID, DeclarationStage.DELIVERY)).isFalse();
    }

    private static CancellationEntity row(String reason, CancellationScope scope, CancellationStatus status) {
        CancellationEntity c = new CancellationEntity();
        c.setBidId(BID_ID);
        c.setCancelledBy(UUID.randomUUID());
        c.setReason(reason);
        c.setScope(scope);
        c.setNoShowStatus(status);
        return c;
    }
}

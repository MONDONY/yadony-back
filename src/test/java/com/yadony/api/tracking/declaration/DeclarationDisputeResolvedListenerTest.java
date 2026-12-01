package com.yadony.api.tracking.declaration;

import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Revue finale, Mineur 3 : un litige de déclaration résolu par l'admin hors décision sur le colis clôt ses
 * déclarations ; les résolutions dont le chemin les a déjà closes sont ignorées.
 */
@ExtendWith(MockitoExtension.class)
class DeclarationDisputeResolvedListenerTest {

    @Mock HandoverDeclarationService declarations;

    private final UUID disputeId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();

    private DeclarationDisputeResolvedListener listener() {
        return new DeclarationDisputeResolvedListener(declarations);
    }

    private DisputeResolvedEvent resolved(String resolution, String type) {
        return new DisputeResolvedEvent(disputeId, bidId, UUID.randomUUID(), UUID.randomUUID(), resolution, type);
    }

    @Test
    void resolveOrGuaranteeFund_onDeclarationDispute_closesItsDeclarations() {
        listener().onResolved(resolved("DISMISSED", DisputeTypes.DELIVERY_DENIED_CONTESTED));
        listener().onResolved(resolved("GUARANTEE_PAID", DisputeTypes.HANDOVER_DENIED));
        listener().onResolved(resolved(null, DisputeTypes.HANDOVER_UNCONFIRMED));

        verify(declarations).closeAfterDisputeResolved(bidId, DisputeTypes.DELIVERY_DENIED_CONTESTED, disputeId);
        verify(declarations).closeAfterDisputeResolved(bidId, DisputeTypes.HANDOVER_DENIED, disputeId);
        verify(declarations).closeAfterDisputeResolved(bidId, DisputeTypes.HANDOVER_UNCONFIRMED, disputeId);
    }

    @Test
    void parcelDecisionOrWithdrawal_isIgnored_theirPathAlreadyClosedTheDeclarations() {
        for (String resolution : new String[]{"PARCEL_HANDED_OVER", "PARCEL_DELIVERED", "PARCEL_NOT_HANDED_OVER",
                "WITHDRAWN_BY_PARTY"}) {
            listener().onResolved(resolved(resolution, DisputeTypes.DELIVERY_UNCONFIRMED));
        }

        verifyNoInteractions(declarations);
    }

    @Test
    void otherDisputeTypesOrNoParcel_areIgnored() {
        listener().onResolved(resolved("DISMISSED", "RECIPIENT_NO_SHOW_CONTESTED"));
        listener().onResolved(resolved("DISMISSED", null));
        listener().onResolved(new DisputeResolvedEvent(disputeId, null, null, null, "DISMISSED",
                DisputeTypes.HANDOVER_DENIED));

        verifyNoInteractions(declarations);
    }
}

package com.yadony.api.payments.hold;

import com.yadony.api.auth.events.UserBannedEvent;
import com.yadony.api.auth.events.UserReinstatedEvent;
import com.yadony.api.gppro.events.CompanyProofAcceptedEvent;
import com.yadony.api.gppro.events.CompanyStatusGrantedEvent;
import com.yadony.api.gppro.events.GpProStatusChangedEvent;
import com.yadony.api.kyc.events.UserKycRevokedEvent;
import com.yadony.api.kyc.events.UserKycVerifiedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class PayoutHoldEventListenerTest {

    @Mock PayoutHoldService holds;
    @InjectMocks PayoutHoldEventListener listener;

    private final UUID userId = UUID.randomUUID();
    private final UUID adminId = UUID.randomUUID();

    @Test
    void bannissement_geleLesVersements() {
        listener.onUserBanned(new UserBannedEvent(userId, "fraude", adminId));
        verify(holds).hold(userId, PayoutHoldReason.BANNED, adminId);
    }

    @Test
    void revocationKyc_geleLesVersements() {
        listener.onKycRevoked(new UserKycRevokedEvent(userId, "document_fraud", adminId));
        verify(holds).hold(userId, PayoutHoldReason.KYC_REVOKED, adminId);
    }

    @Test
    void leveeDuBannissement_leveLeGelBanned() {
        listener.onUserReinstated(new UserReinstatedEvent(userId, adminId));
        verify(holds).release(userId, PayoutHoldReason.BANNED, adminId);
    }

    @Test
    void nouvelleVerificationKyc_leveLeGelKycRevoked() {
        listener.onKycVerified(new UserKycVerifiedEvent(userId));
        verify(holds).release(userId, PayoutHoldReason.KYC_REVOKED, null);
    }

    @Test
    void societeSansJustificatif_geleLesVersements() {
        listener.onCompanyStatusGranted(new CompanyStatusGrantedEvent(userId));
        verify(holds).hold(userId, PayoutHoldReason.COMPANY_PROOF_MISSING, null);
    }

    @Test
    void justificatifAccepte_leveLeGelCompanyProofMissing() {
        listener.onCompanyProofAccepted(new CompanyProofAcceptedEvent(userId, adminId));
        verify(holds).release(userId, PayoutHoldReason.COMPANY_PROOF_MISSING, adminId);
    }

    @Test
    void badgeRetire_leveLeGelCompanyProofMissing_badgeAttribue_neLeveRien() {
        listener.onGpProStatusChanged(new GpProStatusChangedEvent(userId, false));
        verify(holds).release(userId, PayoutHoldReason.COMPANY_PROOF_MISSING, null);

        listener.onGpProStatusChanged(new GpProStatusChangedEvent(UUID.randomUUID(), true));
        verify(holds, never()).release(org.mockito.ArgumentMatchers.argThat(id -> !userId.equals(id)), any(), any());
    }
}

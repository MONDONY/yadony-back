package com.yadony.api.payments.hold;

import com.yadony.api.auth.events.UserBannedEvent;
import com.yadony.api.auth.events.UserReinstatedEvent;
import com.yadony.api.company.events.CompanyStatusLostEvent;
import com.yadony.api.gppro.events.CompanyProofAcceptedEvent;
import com.yadony.api.gppro.events.CompanyStatusGrantedEvent;
import com.yadony.api.kyc.events.UserKycRevokedEvent;
import com.yadony.api.kyc.events.UserKycVerifiedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Traduit les decisions de compte ({@code auth/}), d'identite ({@code kyc/}), de justificatif de
 * societe ({@code gppro/}) et de statut de societe ({@code company/}) en gel ou degel des versements.
 *
 * <p>{@code @EventListener} SYNCHRONE, volontairement, et non {@code AFTER_COMMIT} + {@code @Async}
 * comme les ecouteurs de paiement : le gel doit etre commite dans la meme transaction que le
 * bannissement ou la revocation. Un ecouteur differe laisserait une fenetre ou une livraison
 * confirmee juste apres le bannissement paierait encore le voyageur, et un echec du gel serait
 * perdu en silence. Un echec du gel fait ici echouer le geste de l'administrateur, qui le voit.
 *
 * <p>La finalisation d'un compte (suppression RGPD) ne gele rien : elle ne publie pas
 * {@link UserBannedEvent} et a son propre traitement ({@code UserFinalizedPaymentsListener}).
 */
@Component
public class PayoutHoldEventListener {

    private final PayoutHoldService holds;

    public PayoutHoldEventListener(PayoutHoldService holds) {
        this.holds = holds;
    }

    @EventListener
    public void onUserBanned(UserBannedEvent event) {
        holds.hold(event.userId(), PayoutHoldReason.BANNED, event.adminId());
    }

    @EventListener
    public void onKycRevoked(UserKycRevokedEvent event) {
        holds.hold(event.userId(), PayoutHoldReason.KYC_REVOKED, event.adminId());
    }

    @EventListener
    public void onUserReinstated(UserReinstatedEvent event) {
        holds.release(event.userId(), PayoutHoldReason.BANNED, event.adminId());
    }

    /** Toute nouvelle verification, par le fournisseur ou par un administrateur. */
    @EventListener
    public void onKycVerified(UserKycVerifiedEvent event) {
        holds.release(event.getUserId(), PayoutHoldReason.KYC_REVOKED, null);
    }

    /** GP Pro valide devenu societe sans justificatif : gele dans la transaction de la validation. */
    @EventListener
    public void onCompanyStatusGranted(CompanyStatusGrantedEvent event) {
        holds.hold(event.userId(), PayoutHoldReason.COMPANY_PROOF_MISSING, null);
    }

    @EventListener
    public void onCompanyProofAccepted(CompanyProofAcceptedEvent event) {
        holds.release(event.userId(), PayoutHoldReason.COMPANY_PROOF_MISSING, event.adminId());
    }

    /**
     * Identite de societe effacee. Retrait decide par l'admin ({@code releaseHold}) : plus de justificatif a
     * fournir, seul ce motif est leve (sinon l'ancien GP Pro resterait gele sans issue, le depot lui etant refuse).
     * Sortie volontaire : le gel est conserve, seul un admin peut le lever, pour qu'un clic ne debloque pas les
     * versements d'une societe qui n'a jamais prouve son existence. Une demande de suppression du compte ne publie pas cet evenement : le
     * gel tient, et une reactivation le retrouve. Les versements deja retenus attendent toujours l'admin.
     */
    @EventListener
    public void onCompanyStatusLost(CompanyStatusLostEvent event) {
        if (event.releaseHold()) {
            holds.release(event.companyId(), PayoutHoldReason.COMPANY_PROOF_MISSING, null);
        }
    }
}

package com.yadony.api.referral;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.rewards.ReferralTerms;
import com.yadony.api.common.rewards.ReferralTermsProvider;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.referral.events.ReferralRewardAvailableEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Listens for {@link DeliveryConfirmedEvent} after the tracking transaction commits,
 * then makes the referrer's reward available if this is the referee's first completed
 * delivery.
 *
 * <p>Uses {@code @TransactionalEventListener(phase = AFTER_COMMIT)} + a new transaction
 * so we read data that is guaranteed to be committed (CLAUDE.md rule #18).
 *
 * <p>Depuis V321, rien n'est octroyé d'office : l'invitation passe en
 * {@code FIRST_DELIVERY} / {@link ReferralRewardStatus#AVAILABLE} et le parrain choisit
 * ensuite sa récompense ({@link ReferralService#chooseReward}). Les bons -50 % déjà
 * octroyés avant restent consommables. Un {@link ReferralRewardAvailableEvent} prévient
 * le parrain (paquet {@code notifications}).
 *
 * <p>Les conditions en vigueur sont figées sur l'invitation à ce moment ; le plafond de filleuls
 * récompensés ({@code maxRewardedReferees}) porte sur les récompenses, jamais sur les inscriptions.
 * Au-delà, l'invitation passe en {@link ReferralRewardStatus#CAPPED}, sans notification.
 */
@Component
public class DeliveryConfirmedReferralListener {

    private static final Logger log = LoggerFactory.getLogger(DeliveryConfirmedReferralListener.class);

    private final ReferralInvitationRepository referralInvitationRepository;
    private final BidRepository bidRepository;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final ReferralTermsProvider termsProvider;

    public DeliveryConfirmedReferralListener(ReferralInvitationRepository referralInvitationRepository,
                                              BidRepository bidRepository,
                                              UserRepository userRepository,
                                              AuditService auditService,
                                              ApplicationEventPublisher eventPublisher,
                                              ReferralTermsProvider termsProvider) {
        this.referralInvitationRepository = referralInvitationRepository;
        this.bidRepository = bidRepository;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.termsProvider = termsProvider;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onDeliveryConfirmed(DeliveryConfirmedEvent event) {
        try {
            makeRewardAvailable(event);
        } catch (Exception ex) {
            // REQUIRES_NEW rolls back silently; log explicitly so ops can investigate
            log.error("Referral reward failed for bid={} sender={}: {}",
                    event.getBidId(), event.getSenderId(), ex.getMessage(), ex);
            throw ex;
        }
    }

    private void makeRewardAvailable(DeliveryConfirmedEvent event) {
        UUID senderId = event.getSenderId();

        Optional<ReferralInvitationEntity> invOpt =
                referralInvitationRepository.findByRefereeUserIdAndStatus(senderId, "SIGNED_UP");

        if (invOpt.isEmpty()) {
            log.debug("No SIGNED_UP referral invitation for sender {}, skipping reward", senderId);
            return;
        }

        long completedCount = bidRepository.countByStatusAndSenderId(BidStatus.COMPLETED, senderId);

        if (completedCount == 0) {
            // Should not happen — bid was just committed as COMPLETED. Log a warning so
            // this edge case is visible in monitoring rather than silently skipped.
            log.warn("Referral reward: completed-bid count is 0 for sender {} bid {} — " +
                     "possible Hibernate timing issue; skipping to avoid duplicate reward on retry",
                    senderId, event.getBidId());
            return;
        }

        if (completedCount > 1) {
            log.debug("Sender {} has {} completed bids — not the first, skipping referral reward",
                    senderId, completedCount);
            return;
        }

        // completedCount == 1 → this IS the first completed delivery
        ReferralInvitationEntity inv = invOpt.get();
        UUID referrerId = inv.getReferrerUserId();

        // Le compte du parrain est verrouillé AVANT le comptage : deux filleuls livrés en même temps
        // se mettent en file, le second compte la récompense du premier et voit le plafond atteint.
        // Sans ce verrou, les deux comptages voient la même place libre et le plafond saute.
        userRepository.lockForUpdate(referrerId);

        ReferralTerms terms = termsProvider.current();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        boolean capped = referralInvitationRepository.countByReferrerUserIdAndRewardStatusIn(
                referrerId, Set.of(ReferralRewardStatus.AVAILABLE, ReferralRewardStatus.CHOSEN))
                >= terms.maxRewardedReferees();

        // Mise à jour conditionnelle : deux confirmations concurrentes (ou un événement
        // rejoué) ne rendent la récompense disponible, et ne notifient, qu'une fois.
        int updated = capped
                ? referralInvitationRepository.markRewardCappedIfSignedUp(inv.getId(), now)
                : referralInvitationRepository.markRewardAvailableIfSignedUp(inv.getId(), now,
                        terms.walletAmount(), terms.discountKind(), terms.discountPercent(), terms.codeValidityMonths());
        if (updated == 0) {
            log.info("Referral reward already handled for invitation {} (idempotent skip)", inv.getId());
            return;
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("referrerId", inv.getReferrerUserId().toString());
        details.put("refereeId", senderId.toString());
        details.put("bidId", event.getBidId().toString());
        if (capped) {
            // Plafond atteint : le filleul est bien parrainé et garde son code de bienvenue, mais ce
            // parrain n'a plus de récompense à gagner. Ni événement ni notification.
            details.put("maxRewardedReferees", terms.maxRewardedReferees());
            auditService.log("REFERRAL_INVITATION", inv.getId(), "REFERRAL_REWARD_CAPPED", referrerId, details);
            log.info("Referral reward capped: referrer={} referee={} invitation={} cap={}",
                    referrerId, senderId, inv.getId(), terms.maxRewardedReferees());
            return;
        }
        auditService.log("REFERRAL_INVITATION", inv.getId(), "REFERRAL_REWARD_AVAILABLE",
                inv.getReferrerUserId(), details);

        String refereeName = userRepository.findById(senderId).map(UserEntity::publicDisplayName).orElse(null);
        eventPublisher.publishEvent(
                new ReferralRewardAvailableEvent(inv.getId(), inv.getReferrerUserId(), refereeName, event.getBidId()));

        log.info("Referral reward available: referrer={} referee={} invitation={}",
                inv.getReferrerUserId(), senderId, inv.getId());
    }
}

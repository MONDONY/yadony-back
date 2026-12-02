package com.yadony.api.disputes;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Preuve DB-level (pas de mock) que le filtre implicite type='SENDER_NO_SHOW_CONTESTED'
 * de {@link DisputeRepository#findByBidId} exclut bien les litiges d'un autre type sur
 * le même bid, et que la contrainte d'unicité (bid_id, type) laisse cohabiter les deux.
 *
 * Fait suite au finding du reviewer sur la task A1 sœur (cancellation) : une suite verte
 * basée uniquement sur des mocks Mockito prouve la validité syntaxique du @Query mais pas
 * l'exclusion logique réelle au niveau SQL.
 */
@DataJpaTest
@ActiveProfiles("test")
class DisputeRepositoryScopeTest {

    @Autowired DisputeRepository disputeRepository;

    @Test
    void findByBidId_ignoresOtherTypeDisputeOnSameBid() {
        UUID bidId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();

        // Litige d'arrivée sur le même bid : matcherait findByBidId() si le filtre
        // implicite type='SENDER_NO_SHOW_CONTESTED' du @Query n'était pas appliqué.
        DisputeEntity deliveryDispute = new DisputeEntity();
        deliveryDispute.setBidId(bidId);
        deliveryDispute.setSenderId(senderId);
        deliveryDispute.setTravelerId(travelerId);
        deliveryDispute.setType("RECIPIENT_NO_SHOW_CONTESTED");
        deliveryDispute.setStatus("OPEN");
        deliveryDispute.setRefundFrozen(true);
        disputeRepository.save(deliveryDispute);

        assertThat(disputeRepository.findByBidId(bidId)).isEmpty();

        // Preuve positive : la méthode fonctionne bien quand un litige de départ existe.
        DisputeEntity senderDispute = new DisputeEntity();
        senderDispute.setBidId(bidId);
        senderDispute.setSenderId(senderId);
        senderDispute.setTravelerId(travelerId);
        senderDispute.setType("SENDER_NO_SHOW_CONTESTED");
        senderDispute.setStatus("OPEN");
        senderDispute.setRefundFrozen(true);
        disputeRepository.save(senderDispute);

        assertThat(disputeRepository.findByBidId(bidId)).isPresent();
        assertThat(disputeRepository.findByBidId(bidId).get().getType())
                .isEqualTo("SENDER_NO_SHOW_CONTESTED");
    }

    /**
     * Revue finale, Important 4 : seul un litige résolu sans décision d'argent ({@code WITHDRAWN_BY_PARTY},
     * {@code PARCEL_HANDED_OVER}) laisse passer le versement « colis non réclamé ». Un litige ouvert, ou résolu par
     * toute autre résolution (livré, jamais remis, classique, vide), le bloque.
     */
    @Test
    void existsHoldingParcelMoney_ignoresOnlyResolutionsWithoutMoneyDecision() {
        UUID free = UUID.randomUUID();
        assertThat(holdsMoney(free)).isFalse();
        save(free, "HANDOVER_DENIED", "RESOLVED", "WITHDRAWN_BY_PARTY");
        save(free, "HANDOVER_UNCONFIRMED", "RESOLVED", "PARCEL_HANDED_OVER");
        assertThat(holdsMoney(free)).isFalse();

        String[][] blocking = {{"OPEN", null}, {"RESOLVED", "PARCEL_DELIVERED"},
                {"RESOLVED", "PARCEL_NOT_HANDED_OVER"}, {"RESOLVED", "DISMISSED"}, {"RESOLVED", "GUARANTEE_PAID"},
                {"RESOLVED", null}};
        for (String[] dispute : blocking) {
            UUID bidId = UUID.randomUUID();
            save(bidId, "HANDOVER_DENIED", "RESOLVED", "WITHDRAWN_BY_PARTY");
            save(bidId, "DELIVERY_UNCONFIRMED", dispute[0], dispute[1]);
            assertThat(holdsMoney(bidId)).as("%s / %s", dispute[0], dispute[1]).isTrue();
        }
    }

    /**
     * Verrou du litige par colis et type (retrait d'un litige de déclaration) : UPDATE neutre exécutable sous H2, qui
     * ne touche que la ligne de ce type et n'en change rien.
     */
    @Test
    void lockByBidIdAndType_locksOnlyThatDispute_andChangesNothing() {
        UUID bidId = UUID.randomUUID();
        save(bidId, "HANDOVER_DENIED", "OPEN", null);

        assertThat(disputeRepository.lockByBidIdAndType(bidId, "HANDOVER_DENIED")).isEqualTo(1);
        assertThat(disputeRepository.lockByBidIdAndType(bidId, "DELIVERY_UNCONFIRMED")).isZero();
        assertThat(disputeRepository.findByBidIdAndType(bidId, "HANDOVER_DENIED")).get()
                .extracting(DisputeEntity::getStatus).isEqualTo("OPEN");
    }

    /** Types renouvelables (V408) : seul le litige non résolu du type est rendu, jamais un litige déjà clos. */
    @Test
    void findOpenByBidIdAndType_ignoresResolvedDisputesOfTheSameType() {
        UUID bidId = UUID.randomUUID();
        save(bidId, "HANDOVER_DENIED", "RESOLVED", "WITHDRAWN_BY_PARTY");
        save(bidId, "HANDOVER_DENIED", "RESOLVED", "DISMISSED");
        assertThat(disputeRepository.findOpenByBidIdAndType(bidId, "HANDOVER_DENIED")).isEmpty();

        DisputeEntity open = save(bidId, "HANDOVER_DENIED", "OPEN", null);

        assertThat(disputeRepository.findOpenByBidIdAndType(bidId, "HANDOVER_DENIED")).get()
                .extracting(DisputeEntity::getId).isEqualTo(open.getId());
        assertThat(disputeRepository.findOpenByBidIdAndType(bidId, "DELIVERY_UNCONFIRMED")).isEmpty();
        assertThat(disputeRepository.findOpenByBidIdAndType(UUID.randomUUID(), "HANDOVER_DENIED")).isEmpty();
    }

    /**
     * Recette du 01/12 (M-1) : un litige de livraison compte comme tranché par l'admin dès qu'il est résolu par une
     * décision (classé, tranché pour une partie, fonds de garantie, décision sur le colis, résolution vide), jamais
     * quand une partie l'a retiré, ni quand il est encore ouvert, ni pour un autre type.
     */
    @Test
    void existsDecidedByAdmin_countsAdminDecisionsOnly() {
        UUID bidId = UUID.randomUUID();
        assertThat(decided(bidId)).isFalse();
        save(bidId, "DELIVERY_DENIED_CONTESTED", "OPEN", null);
        save(bidId, "DELIVERY_UNCONFIRMED", "RESOLVED", "WITHDRAWN_BY_PARTY");
        save(bidId, "HANDOVER_DENIED", "RESOLVED", "DISMISSED");
        assertThat(decided(bidId)).isFalse();

        for (String resolution : new String[]{"DISMISSED", "RESOLVED_FOR_SENDER", "RESOLVED_FOR_TRAVELER",
                "GUARANTEE_PAID", "PARCEL_DELIVERED", null}) {
            UUID other = UUID.randomUUID();
            save(other, "DELIVERY_DENIED_CONTESTED", "RESOLVED", resolution);
            assertThat(decided(other)).as(String.valueOf(resolution)).isTrue();
        }
    }

    private boolean decided(UUID bidId) {
        return disputeRepository.existsDecidedByAdmin(bidId, DisputeTypes.DELIVERY_DECLARATION_TYPES,
                DisputeTypes.RESOLUTION_WITHDRAWN_BY_PARTY);
    }

    private boolean holdsMoney(UUID bidId) {
        return disputeRepository.existsHoldingParcelMoney(bidId, DisputeTypes.RESOLUTIONS_WITHOUT_MONEY_DECISION);
    }

    private DisputeEntity save(UUID bidId, String type, String status, String resolutionType) {
        DisputeEntity d = new DisputeEntity();
        d.setBidId(bidId);
        d.setSenderId(UUID.randomUUID());
        d.setTravelerId(UUID.randomUUID());
        d.setType(type);
        d.setStatus(status);
        d.setResolutionType(resolutionType);
        d.setRefundFrozen(true);
        return disputeRepository.saveAndFlush(d);
    }

    @Test
    void twoDisputesOfDifferentTypesCanCoexistOnSameBid() {
        UUID bidId = UUID.randomUUID();

        DisputeEntity senderDispute = new DisputeEntity();
        senderDispute.setBidId(bidId);
        senderDispute.setSenderId(UUID.randomUUID());
        senderDispute.setTravelerId(UUID.randomUUID());
        senderDispute.setType("SENDER_NO_SHOW_CONTESTED");
        senderDispute.setStatus("OPEN");
        senderDispute.setRefundFrozen(true);
        disputeRepository.save(senderDispute);

        DisputeEntity deliveryDispute = new DisputeEntity();
        deliveryDispute.setBidId(bidId);
        deliveryDispute.setSenderId(UUID.randomUUID());
        deliveryDispute.setTravelerId(UUID.randomUUID());
        deliveryDispute.setType("RECIPIENT_NO_SHOW_CONTESTED");
        deliveryDispute.setStatus("OPEN");
        deliveryDispute.setRefundFrozen(true);

        // Ne doit pas lever de violation de contrainte d'unicité (bid_id, type) —
        // même bid_id, type différent.
        disputeRepository.save(deliveryDispute);
        disputeRepository.flush();

        assertThat(disputeRepository.findByBidIdAndType(bidId, "SENDER_NO_SHOW_CONTESTED")).isPresent();
        assertThat(disputeRepository.findByBidIdAndType(bidId, "RECIPIENT_NO_SHOW_CONTESTED")).isPresent();
    }
}

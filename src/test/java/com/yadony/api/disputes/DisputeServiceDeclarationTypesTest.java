package com.yadony.api.disputes;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.tracking.declaration.events.DeclarationDisputeWithdrawnEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DisputeServiceDeclarationTypesTest {

    @Mock private DisputeRepository disputeRepository;
    @Mock private AuditService auditService;
    @Mock private BidRepository bidRepository;
    @Mock private AnnouncementRepository announcementRepository;
    @Mock private UserRepository userRepository;
    @Mock private DisputeService disputeService;
    @Mock private ApplicationEventPublisher eventPublisher;

    private DisputeService service;

    private static final UUID BID_ID = UUID.randomUUID();
    private static final UUID SENDER_ID = UUID.randomUUID();
    private static final UUID TRAVELER_ID = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new DisputeService(disputeRepository, auditService,
                bidRepository, announcementRepository, userRepository);
    }

    @Test
    void openTypedDispute_createsOpenFrozenDispute_idempotentPerType() {
        when(disputeRepository.findOpenByBidIdAndType(BID_ID, DisputeTypes.HANDOVER_DENIED))
                .thenReturn(Optional.empty());
        when(disputeRepository.save(any())).thenAnswer(inv -> {
            DisputeEntity d = inv.getArgument(0);
            ReflectionTestUtils.setField(d, "id", UUID.randomUUID());
            return d;
        });

        DisputeEntity created = service.openTypedDispute(
                BID_ID, SENDER_ID, TRAVELER_ID, DisputeTypes.HANDOVER_DENIED);

        assertThat(created.getBidId()).isEqualTo(BID_ID);
        assertThat(created.getSenderId()).isEqualTo(SENDER_ID);
        assertThat(created.getTravelerId()).isEqualTo(TRAVELER_ID);
        assertThat(created.getType()).isEqualTo("HANDOVER_DENIED");
        assertThat(created.getStatus()).isEqualTo("OPEN");
        assertThat(created.isRefundFrozen()).isTrue();
        verify(auditService).log(eq("DISPUTE"), eq(created.getId()), eq("DECLARATION_DISPUTE_OPENED"),
                eq(SENDER_ID), eq(Map.of("bidId", BID_ID.toString(),
                        "travelerId", TRAVELER_ID.toString(), "type", "HANDOVER_DENIED")));

        // Deuxième appel du même type, litige encore ouvert : renvoie l'existant, ni sauvegarde ni audit en plus.
        when(disputeRepository.findOpenByBidIdAndType(BID_ID, DisputeTypes.HANDOVER_DENIED))
                .thenReturn(Optional.of(created));
        DisputeEntity again = service.openTypedDispute(
                BID_ID, SENDER_ID, TRAVELER_ID, DisputeTypes.HANDOVER_DENIED);

        assertThat(again).isSameAs(created);
        verify(disputeRepository, org.mockito.Mockito.times(1)).save(any());
        verify(auditService, org.mockito.Mockito.times(1)).log(any(), any(), any(), any(), any());
    }

    /**
     * Recette du 01/12 (R9, M-1) : second démenti après un retrait. Le litige retiré n'est plus rouvert (sa date de
     * résolution était effacée) : un litige neuf est ouvert, l'ancien reste tel quel.
     */
    @Test
    void openTypedDispute_afterWithdrawal_opensANewDispute_leavingTheOldOneIntact() {
        DisputeEntity withdrawn = dispute("HANDOVER_DENIED", "RESOLVED");
        withdrawn.setResolutionType("WITHDRAWN_BY_PARTY");
        java.time.OffsetDateTime resolvedAt = java.time.OffsetDateTime.now();
        withdrawn.setResolvedAt(resolvedAt);
        when(disputeRepository.findOpenByBidIdAndType(BID_ID, "HANDOVER_DENIED")).thenReturn(Optional.empty());
        when(disputeRepository.save(any())).thenAnswer(inv -> {
            DisputeEntity d = inv.getArgument(0);
            ReflectionTestUtils.setField(d, "id", UUID.randomUUID());
            return d;
        });

        DisputeEntity result = service.openTypedDispute(
                BID_ID, SENDER_ID, TRAVELER_ID, DisputeTypes.HANDOVER_DENIED);

        assertThat(result).isNotSameAs(withdrawn);
        assertThat(result.getId()).isNotEqualTo(withdrawn.getId());
        assertThat(result.getStatus()).isEqualTo("OPEN");
        assertThat(result.isRefundFrozen()).isTrue();
        assertThat(withdrawn.getStatus()).isEqualTo("RESOLVED");
        assertThat(withdrawn.getResolutionType()).isEqualTo("WITHDRAWN_BY_PARTY");
        assertThat(withdrawn.getResolvedAt()).isEqualTo(resolvedAt);
        verify(disputeRepository, never()).findByBidIdAndType(any(), any());
        verify(auditService).log(eq("DISPUTE"), eq(result.getId()), eq("DECLARATION_DISPUTE_OPENED"),
                eq(SENDER_ID), eq(Map.of("bidId", BID_ID.toString(),
                        "travelerId", TRAVELER_ID.toString(), "type", "HANDOVER_DENIED")));
    }

    /**
     * Recette du 01/12 (M-1) : un litige de ce type déjà tranché par l'admin ne bloque plus une nouvelle escalade. Avant,
     * l'ouverture rendait le litige résolu et rien n'arrivait dans la file de l'admin.
     */
    @Test
    void openTypedDispute_afterAdminResolution_opensANewDispute_decisionUntouched() {
        DisputeEntity resolved = dispute("DELIVERY_UNCONFIRMED", "RESOLVED");
        resolved.setResolutionType("DISMISSED");
        resolved.setResolutionNote("classé");
        resolved.setRefundFrozen(false);
        when(disputeRepository.findOpenByBidIdAndType(BID_ID, "DELIVERY_UNCONFIRMED")).thenReturn(Optional.empty());
        when(disputeRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        DisputeEntity result = service.openTypedDispute(
                BID_ID, SENDER_ID, TRAVELER_ID, DisputeTypes.DELIVERY_UNCONFIRMED);

        assertThat(result).isNotSameAs(resolved);
        assertThat(result.getStatus()).isEqualTo("OPEN");
        assertThat(result.getType()).isEqualTo("DELIVERY_UNCONFIRMED");
        assertThat(resolved.getStatus()).isEqualTo("RESOLVED");
        assertThat(resolved.getResolutionType()).isEqualTo("DISMISSED");
        assertThat(resolved.getResolutionNote()).isEqualTo("classé");
        verify(disputeRepository, never()).save(resolved);
    }

    /** {@code SENDER_NO_SHOW_UNCONTESTED} n'est pas renouvelable : le litige existant est rendu, quel que soit son statut. */
    @Test
    void openTypedDispute_senderNoShowUncontested_staysIdempotentPerType() {
        DisputeEntity resolved = dispute("SENDER_NO_SHOW_UNCONTESTED", "RESOLVED");
        resolved.setResolutionType("SPLIT");
        when(disputeRepository.findByBidIdAndType(BID_ID, "SENDER_NO_SHOW_UNCONTESTED"))
                .thenReturn(Optional.of(resolved));

        DisputeEntity result = service.openTypedDispute(
                BID_ID, SENDER_ID, TRAVELER_ID, DisputeTypes.SENDER_NO_SHOW_UNCONTESTED);

        assertThat(result).isSameAs(resolved);
        assertThat(result.getStatus()).isEqualTo("RESOLVED");
        verify(disputeRepository, never()).save(any());
        verify(disputeRepository, never()).findOpenByBidIdAndType(any(), any());
        verifyNoInteractions(auditService);
    }

    @Test
    void renewableTypes_areTheFourHandoverAndDeliveryDeclarationTypes() {
        for (String type : new String[]{"HANDOVER_DENIED", "DELIVERY_DENIED_CONTESTED",
                "HANDOVER_UNCONFIRMED", "DELIVERY_UNCONFIRMED"}) {
            assertThat(DisputeTypes.isRenewable(type)).as(type).isTrue();
        }
        for (String type : new String[]{"SENDER_NO_SHOW_UNCONTESTED", "SENDER_NO_SHOW_CONTESTED",
                "RECIPIENT_NO_SHOW_CONTESTED", "ADMIN_OTHER", "", null}) {
            assertThat(DisputeTypes.isRenewable(type)).as(String.valueOf(type)).isFalse();
        }
        assertThat(DisputeTypes.DELIVERY_DECLARATION_TYPES)
                .containsExactlyInAnyOrder("DELIVERY_DENIED_CONTESTED", "DELIVERY_UNCONFIRMED");
    }

    @Test
    void openTypedDispute_otherTypeOnSameBid_isNotBlockedByExistingOne() {
        when(disputeRepository.findOpenByBidIdAndType(BID_ID, DisputeTypes.DELIVERY_UNCONFIRMED))
                .thenReturn(Optional.empty());
        when(disputeRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        DisputeEntity created = service.openTypedDispute(
                BID_ID, SENDER_ID, TRAVELER_ID, DisputeTypes.DELIVERY_UNCONFIRMED);

        assertThat(created.getType()).isEqualTo("DELIVERY_UNCONFIRMED");
        verify(disputeRepository).findOpenByBidIdAndType(BID_ID, DisputeTypes.DELIVERY_UNCONFIRMED);
        verify(disputeRepository, never()).findByBidId(any());
    }

    @Test
    void declarationTypes_areRecognised_andAllowParcelDecision() {
        for (String type : new String[]{"HANDOVER_DENIED", "DELIVERY_DENIED_CONTESTED",
                "HANDOVER_UNCONFIRMED", "DELIVERY_UNCONFIRMED", "SENDER_NO_SHOW_UNCONTESTED"}) {
            assertThat(DisputeTypes.isDeclarationType(type)).as(type).isTrue();
            assertThat(DisputeTypes.allowsParcelDecision(type)).as(type).isTrue();
        }
        for (String type : new String[]{"SENDER_NO_SHOW_CONTESTED", "RECIPIENT_NO_SHOW_CONTESTED",
                "RECIPIENT_NO_SHOW", "ADMIN_OTHER", "", null}) {
            assertThat(DisputeTypes.isDeclarationType(type)).as(String.valueOf(type)).isFalse();
            assertThat(DisputeTypes.allowsParcelDecision(type)).as(String.valueOf(type)).isFalse();
        }
    }

    @Test
    void listener_declarationType_routesToOpenTypedDispute() {
        DisputeOpenedEventListener listener = new DisputeOpenedEventListener(disputeService);

        listener.handleDisputeOpened(new DisputeOpenedEvent(
                BID_ID, SENDER_ID, TRAVELER_ID, DisputeTypes.DELIVERY_DENIED_CONTESTED));

        verify(disputeService).openTypedDispute(
                BID_ID, SENDER_ID, TRAVELER_ID, DisputeTypes.DELIVERY_DENIED_CONTESTED);
        verify(disputeService, never()).openSenderNoShowDispute(any(), any(), any());
        verify(disputeService, never()).openDeliveryNoShowDispute(any(), any(), any(), any());
    }

    @Test
    void listener_senderNoShowContested_stillRoutesToOpenSenderNoShowDispute() {
        DisputeOpenedEventListener listener = new DisputeOpenedEventListener(disputeService);

        listener.handleDisputeOpened(new DisputeOpenedEvent(BID_ID, SENDER_ID, TRAVELER_ID));

        verify(disputeService).openSenderNoShowDispute(BID_ID, SENDER_ID, TRAVELER_ID);
        verify(disputeService, never()).openTypedDispute(any(), any(), any(), any());
    }

    @Test
    void withdrawnEvent_resolvesOnlyOpenDisputeOfThatType() {
        DeclarationDisputeWithdrawnListener listener = new DeclarationDisputeWithdrawnListener(
                disputeRepository, auditService, eventPublisher);
        UUID actorId = SENDER_ID;
        DisputeEntity open = dispute("HANDOVER_DENIED", "OPEN");
        when(disputeRepository.lockByBidIdAndType(BID_ID, "HANDOVER_DENIED")).thenReturn(1);
        when(disputeRepository.findOpenByBidIdAndType(BID_ID, "HANDOVER_DENIED"))
                .thenReturn(Optional.of(open));

        listener.onWithdrawn(new DeclarationDisputeWithdrawnEvent(BID_ID, "HANDOVER_DENIED", actorId));

        assertThat(open.getStatus()).isEqualTo("RESOLVED");
        assertThat(open.getResolutionType()).isEqualTo("WITHDRAWN_BY_PARTY");
        assertThat(open.getResolvedAt()).isNotNull();
        verify(disputeRepository).save(open);
        verify(auditService).log(eq("DISPUTE"), eq(open.getId()), eq("DECLARATION_DISPUTE_WITHDRAWN"),
                eq(actorId), any(Map.class));
        ArgumentCaptor<DisputeResolvedEvent> published = ArgumentCaptor.forClass(DisputeResolvedEvent.class);
        verify(eventPublisher).publishEvent(published.capture());
        assertThat(published.getValue()).isEqualTo(new DisputeResolvedEvent(
                open.getId(), BID_ID, SENDER_ID, TRAVELER_ID, "WITHDRAWN_BY_PARTY", "HANDOVER_DENIED"));
    }

    /**
     * Revue finale, Mineur 1 : la ligne du litige est verrouillée AVANT d'être lue (même verrou que les décisions
     * admin), puis son statut revérifié. Une décision admin commitée juste avant n'est jamais écrasée par le retrait.
     */
    @Test
    void withdrawnEvent_locksTheDisputeRowBeforeReading_andRechecksOpen() {
        DeclarationDisputeWithdrawnListener listener = new DeclarationDisputeWithdrawnListener(
                disputeRepository, auditService, eventPublisher);
        DisputeEntity decidedMeanwhile = dispute("DELIVERY_UNCONFIRMED", "RESOLVED");
        decidedMeanwhile.setResolutionType("PARCEL_DELIVERED");
        when(disputeRepository.lockByBidIdAndType(BID_ID, "DELIVERY_UNCONFIRMED")).thenReturn(1);
        when(disputeRepository.findOpenByBidIdAndType(BID_ID, "DELIVERY_UNCONFIRMED"))
                .thenReturn(Optional.of(decidedMeanwhile));

        listener.onWithdrawn(new DeclarationDisputeWithdrawnEvent(BID_ID, "DELIVERY_UNCONFIRMED", TRAVELER_ID));

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(disputeRepository);
        order.verify(disputeRepository).lockByBidIdAndType(BID_ID, "DELIVERY_UNCONFIRMED");
        order.verify(disputeRepository).findOpenByBidIdAndType(BID_ID, "DELIVERY_UNCONFIRMED");
        assertThat(decidedMeanwhile.getResolutionType()).isEqualTo("PARCEL_DELIVERED");
        verify(disputeRepository, never()).save(any());
        verifyNoInteractions(auditService, eventPublisher);
    }

    @Test
    void withdrawnEvent_alreadyResolvedDispute_isLeftUntouched() {
        DeclarationDisputeWithdrawnListener listener = new DeclarationDisputeWithdrawnListener(
                disputeRepository, auditService, eventPublisher);
        DisputeEntity resolved = dispute("HANDOVER_DENIED", "RESOLVED");
        resolved.setResolutionType("SPLIT");
        when(disputeRepository.lockByBidIdAndType(BID_ID, "HANDOVER_DENIED")).thenReturn(1);
        when(disputeRepository.findOpenByBidIdAndType(BID_ID, "HANDOVER_DENIED"))
                .thenReturn(Optional.of(resolved));

        listener.onWithdrawn(new DeclarationDisputeWithdrawnEvent(BID_ID, "HANDOVER_DENIED", SENDER_ID));

        assertThat(resolved.getResolutionType()).isEqualTo("SPLIT");
        verify(disputeRepository, never()).save(any());
        verifyNoInteractions(auditService, eventPublisher);
    }

    @Test
    void withdrawnEvent_noDisputeOfThatType_doesNothing() {
        DeclarationDisputeWithdrawnListener listener = new DeclarationDisputeWithdrawnListener(
                disputeRepository, auditService, eventPublisher);
        when(disputeRepository.lockByBidIdAndType(BID_ID, "DELIVERY_DENIED_CONTESTED")).thenReturn(0);

        listener.onWithdrawn(new DeclarationDisputeWithdrawnEvent(
                BID_ID, "DELIVERY_DENIED_CONTESTED", SENDER_ID));

        verify(disputeRepository, never()).findOpenByBidIdAndType(any(), any());

        verify(disputeRepository, never()).save(any());
        verifyNoInteractions(auditService, eventPublisher);
    }

    private static DisputeEntity dispute(String type, String status) {
        DisputeEntity d = new DisputeEntity();
        ReflectionTestUtils.setField(d, "id", UUID.randomUUID());
        d.setBidId(BID_ID);
        d.setSenderId(SENDER_ID);
        d.setTravelerId(TRAVELER_ID);
        d.setType(type);
        d.setStatus(status);
        d.setRefundFrozen(true);
        return d;
    }
}

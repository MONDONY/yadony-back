package com.yadony.api.tracking.declaration;

import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Aiguillage action + étape vers le bon appel de {@link HandoverDeclarationService}. */
@ExtendWith(MockitoExtension.class)
class DeclarationActionServiceTest {

    @Mock HandoverDeclarationService service;
    @Mock HandoverDeclarationRepository declarations;

    private final UUID bidId = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();
    private HandoverDeclarationEntity declaration;
    private DeclarationActionService actions;

    @BeforeEach
    void setUp() {
        actions = newActions(true);
        declaration = new HandoverDeclarationEntity();
        ReflectionTestUtils.setField(declaration, "id", id);
    }

    // ── declare ──────────────────────────────────────────────────────────────

    @Test
    void declare_routesEachActionToItsServiceMethod() {
        when(service.declareHandedOver(bidId, "uid")).thenReturn(declaration);
        when(service.declareDelivered(bidId, "uid", "key")).thenReturn(declaration);
        when(service.senderReceived(bidId, "uid")).thenReturn(declaration);

        assertThat(actions.declare(bidId, "HANDED_OVER", "ignored", "uid")).isSameAs(declaration);
        assertThat(actions.declare(bidId, "DELIVERED", "key", "uid")).isSameAs(declaration);
        assertThat(actions.declare(bidId, "RECEIVED", null, "uid")).isSameAs(declaration);

        verify(service).declareHandedOver(bidId, "uid");
        verify(service).declareDelivered(bidId, "uid", "key");
        verify(service).senderReceived(bidId, "uid");
    }

    @Test
    void declare_actionIsCaseInsensitive() {
        when(service.declareHandedOver(bidId, "uid")).thenReturn(declaration);
        assertThat(actions.declare(bidId, " handed_over ", null, "uid")).isSameAs(declaration);
    }

    @Test
    void declare_unknownOrBlankAction_is422_andNothingIsCalled() {
        for (String bad : new String[]{"CONFIRM", "", "  ", null}) {
            YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                    () -> actions.declare(bidId, bad, null, "uid"));
            assertThat(ex.getStatus()).as("action %s", bad).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(ex.getErrorCode()).isEqualTo("invalid-declaration-action");
        }
        verifyNoInteractions(service);
    }

    // ── respond : actions qui dépendent de l'étape ───────────────────────────

    @Test
    void respond_notYet_handoverAndDelivery() {
        when(declarations.findById(id)).thenReturn(Optional.of(declaration));
        stage(DeclarationStage.HANDOVER);
        actions.respond(id, "NOT_YET", null, "uid");
        verify(service).answerNotYet(id, "uid");

        stage(DeclarationStage.DELIVERY);
        actions.respond(id, "NOT_YET", null, "uid");
        verify(service).answerDeliveryNotYet(id, "uid");
    }

    @Test
    void respond_confirm_handoverCarriesThePhoto_deliveryDoesNot() {
        stage(DeclarationStage.HANDOVER);
        when(service.confirmHandover(id, "uid", "photo")).thenReturn(declaration);
        assertThat(actions.respond(id, "CONFIRM", "photo", "uid")).isSameAs(declaration);

        stage(DeclarationStage.DELIVERY);
        when(service.confirmDelivery(id, "uid")).thenReturn(declaration);
        assertThat(actions.respond(id, "CONFIRM", "photo", "uid")).isSameAs(declaration);
    }

    @Test
    void respond_deny_handoverReturnsTheDeclaration_deliveryReloadsIt() {
        stage(DeclarationStage.HANDOVER);
        when(service.denyHandover(id, "uid")).thenReturn(declaration);
        assertThat(actions.respond(id, "DENY", null, "uid")).isSameAs(declaration);

        stage(DeclarationStage.DELIVERY);
        when(declarations.findById(id)).thenReturn(Optional.of(declaration));
        assertThat(actions.respond(id, "DENY", null, "uid")).isSameAs(declaration);
        verify(service).denyDelivery(id, "uid");
    }

    @Test
    void respond_withdraw_handoverAndDelivery() {
        when(declarations.findById(id)).thenReturn(Optional.of(declaration));
        stage(DeclarationStage.HANDOVER);
        actions.respond(id, "WITHDRAW", null, "uid");
        verify(service).withdrawHandover(id, "uid");

        stage(DeclarationStage.DELIVERY);
        actions.respond(id, "WITHDRAW", null, "uid");
        verify(service).withdrawDelivery(id, "uid");
    }

    // ── respond : actions d'une seule étape ──────────────────────────────────

    @Test
    void respond_contest_deliveryOnly() {
        when(declarations.findById(id)).thenReturn(Optional.of(declaration));
        stage(DeclarationStage.DELIVERY);
        assertThat(actions.respond(id, "CONTEST", null, "uid")).isSameAs(declaration);
        verify(service).contestDeliveryDenial(id, "uid");

        stage(DeclarationStage.HANDOVER);
        assertNotOpen(() -> actions.respond(id, "CONTEST", null, "uid"));
    }

    @Test
    void respond_correctToReceived_handoverOnly() {
        when(declarations.findById(id)).thenReturn(Optional.of(declaration));
        stage(DeclarationStage.HANDOVER);
        assertThat(actions.respond(id, "CORRECT_TO_RECEIVED", "photo", "uid")).isSameAs(declaration);
        verify(service).correctToReceived(id, "uid", "photo");

        stage(DeclarationStage.DELIVERY);
        assertNotOpen(() -> actions.respond(id, "CORRECT_TO_RECEIVED", null, "uid"));
    }

    @Test
    void respond_acknowledge_handoverOnly() {
        when(declarations.findById(id)).thenReturn(Optional.of(declaration));
        stage(DeclarationStage.HANDOVER);
        assertThat(actions.respond(id, "ACKNOWLEDGE", null, "uid")).isSameAs(declaration);
        verify(service).acknowledgeNotice(id, "uid");

        stage(DeclarationStage.DELIVERY);
        assertNotOpen(() -> actions.respond(id, "ACKNOWLEDGE", null, "uid"));
    }

    // ── respond : erreurs ────────────────────────────────────────────────────

    @Test
    void respond_unknownAction_is422_beforeAnyLookup() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> actions.respond(id, "EXPLODE", null, "uid"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(ex.getErrorCode()).isEqualTo("invalid-declaration-action");
        verifyNoInteractions(service, declarations);
    }

    @Test
    void respond_unknownDeclaration_is404() {
        when(declarations.findStageById(id)).thenReturn(Optional.empty());

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> actions.respond(id, "CONFIRM", null, "uid"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("declaration-not-found");
        verifyNoInteractions(service);
    }

    @Test
    void respond_declarationGoneAfterTheAction_is404() {
        stage(DeclarationStage.HANDOVER);
        when(declarations.findById(id)).thenReturn(Optional.empty());

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> actions.respond(id, "NOT_YET", null, "uid"));

        assertThat(ex.getErrorCode()).isEqualTo("declaration-not-found");
    }

    @Test
    void flagOff_is404FeatureDisabled_forBothEntryPoints() {
        DeclarationActionService off = newActions(false);

        for (Runnable call : List.<Runnable>of(
                () -> off.declare(bidId, "HANDED_OVER", null, "uid"),
                () -> off.respond(id, "CONFIRM", null, "uid"))) {
            YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class, call::run);
            assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
        }
        verifyNoInteractions(service);
        verify(declarations, never()).findStageById(any());
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private void stage(DeclarationStage stage) {
        when(declarations.findStageById(id)).thenReturn(Optional.of(stage));
    }

    private static void assertNotOpen(Runnable call) {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class, call::run);
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("declaration-not-open");
    }

    private DeclarationActionService newActions(boolean enabled) {
        DeclarationProperties props = new DeclarationProperties(enabled, Duration.ofHours(2), Duration.ofHours(2), 5,
                Duration.ofHours(1), LocalTime.of(22, 0), LocalTime.of(7, 0), Duration.ofHours(48),
                List.of(Duration.ofHours(24), Duration.ofHours(44)), Duration.ofHours(24), "0 0/15 * * * *");
        return new DeclarationActionService(service, declarations, props);
    }
}

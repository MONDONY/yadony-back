package com.yadony.api.rewards.wheel;

import com.yadony.api.promo.PromoReleaseListener;
import com.yadony.api.cancellation.CancellationScope;
import com.yadony.api.cancellation.NoShowAdminDecision;
import com.yadony.api.cancellation.events.NoShowAdminDecisionEvent;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@DisplayName("Écouteurs de la roue : branchement")
class WheelListenersTest {

    private static List<Method> handlers(Class<?> listener) {
        return Arrays.stream(listener.getDeclaredMethods())
                .filter(m -> m.getName().startsWith("on") && m.getParameterCount() == 1 && !m.isSynthetic()).toList();
    }

    private static Set<Class<?>> events(Class<?> listener) {
        return handlers(listener).stream().map(m -> m.getParameterTypes()[0]).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("chaque méthode est branchée après commit")
    void everyHandlerRunsAfterCommit() {
        for (Class<?> listener : List.of(WheelCancellationListener.class, WheelObjectiveListener.class,
                GoldWheelListener.class)) {
            assertThat(handlers(listener)).isNotEmpty().allSatisfy(m -> {
                TransactionalEventListener annotation = m.getAnnotation(TransactionalEventListener.class);
                assertThat(annotation).as(m.getName()).isNotNull();
                assertThat(annotation.phase()).as(m.getName()).isEqualTo(TransactionPhase.AFTER_COMMIT);
            });
        }
    }

    @Test
    @DisplayName("la roue et les codes promo écoutent exactement les mêmes fins de colis")
    void sameEndingsAsPromoCodes() {
        assertThat(events(WheelCancellationListener.class)).isEqualTo(events(PromoReleaseListener.class)).hasSize(11);
    }

    private static NoShowAdminDecisionEvent noShow(UUID bidId, List<String> closed) {
        return new NoShowAdminDecisionEvent(UUID.randomUUID(), bidId, CancellationScope.DELIVERY,
                "TRAVELER_DELIVERY_NO_SHOW", NoShowAdminDecision.REJECTED, UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), closed);
    }

    @Test
    @DisplayName("absence tranchée : la roue en or ne réagit que si un litige est clos ; une erreur ou un colis absent "
            + "ne remonte jamais, et l'expéditeur en échec ne prive pas le voyageur")
    void goldListener() {
        GoldWheelService gold = mock(GoldWheelService.class);
        GoldWheelListener listener = new GoldWheelListener(gold);
        UUID bidId = UUID.randomUUID();
        listener.onNoShowDecision(noShow(bidId, List.of()));
        listener.onDisputeOpened(new DisputeOpenedEvent(null, null, null, "OTHER"));
        verifyNoInteractions(gold);

        listener.onNoShowDecision(noShow(bidId, List.of("TRAVELER_DELIVERY_NO_SHOW_CONTESTED")));
        verify(gold).disputeClosed(bidId);

        doThrow(new IllegalStateException("base")).when(gold).deliveredForSender(bidId);
        listener.onDeliveryConfirmed(new DeliveryConfirmedEvent(bidId, UUID.randomUUID(), UUID.randomUUID()));
        verify(gold).deliveredForTraveler(bidId);
    }
}

package com.yadony.api.rewards.wheel;

import com.yadony.api.promo.PromoReleaseListener;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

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
        for (Class<?> listener : List.of(WheelCancellationListener.class, WheelObjectiveListener.class)) {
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
}

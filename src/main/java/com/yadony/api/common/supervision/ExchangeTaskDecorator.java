package com.yadony.api.common.supervision;

import com.yadony.api.common.RequestCorrelationFilter;
import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;

/**
 * Transmet l'échange et le numéro de requête aux traitements {@code @Async} : une notification
 * partie après la réponse rejoint son échange, et ses lignes de journal portent le même numéro.
 *
 * <p>Branché dans {@code AsyncConfig}. L'exécuteur des envois de masse, déclaré à part, n'est pas
 * concerné.
 */
public class ExchangeTaskDecorator implements TaskDecorator {

    @Override
    public Runnable decorate(Runnable task) {
        String requestId = MDC.get(RequestCorrelationFilter.MDC_KEY);
        Runnable carried = ExchangeTrace.carry(task);
        if (requestId == null) {
            return carried;
        }
        return () -> {
            String before = MDC.get(RequestCorrelationFilter.MDC_KEY);
            MDC.put(RequestCorrelationFilter.MDC_KEY, requestId);
            try {
                carried.run();
            } finally {
                if (before == null) {
                    MDC.remove(RequestCorrelationFilter.MDC_KEY);
                } else {
                    MDC.put(RequestCorrelationFilter.MDC_KEY, before);
                }
            }
        };
    }
}

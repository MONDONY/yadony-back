package com.yadony.api.shopping;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidService;
import com.yadony.api.matching.events.BidCreatedEvent;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Acceptation automatique en échec : journalisée avec l'identifiant du colis et le type d'erreur seuls. Sa transaction
 * écrit l'offre (destinataire compris) : le message d'une violation de contrainte citerait la ligne.
 */
class ShoppingAutoAcceptListenerLogTest {

    @Test
    void aFailureIsLoggedWithTheBidIdAndTheErrorTypeOnly() {
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any()))
                .thenThrow(new IllegalStateException("Failing row contains (Awa Diallo, +221771234567)"));
        ShoppingAutoAcceptListener listener = new ShoppingAutoAcceptListener(mock(BidRepository.class),
                mock(ShoppingParcelRepository.class), mock(BidService.class), transactions);
        UUID bidId = UUID.randomUUID();
        Logger logger = (Logger) LoggerFactory.getLogger(ShoppingAutoAcceptListener.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            BidCreatedEvent event = mock(BidCreatedEvent.class);
            when(event.getBidId()).thenReturn(bidId);

            listener.onBidCreated(event);
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).singleElement().satisfies(e -> {
            assertThat(e.getFormattedMessage()).contains(bidId.toString()).contains("IllegalStateException")
                    .doesNotContain("Awa").doesNotContain("+221");
            assertThat(e.getThrowableProxy()).isNull();
        });
    }
}

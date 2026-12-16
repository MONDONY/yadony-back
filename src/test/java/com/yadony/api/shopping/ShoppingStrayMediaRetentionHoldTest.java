package com.yadony.api.shopping;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Carton orphelin signalé : toutes les photos du colis (suivi, dont la photo DEPART, réception, messagerie) sont des
 * preuves tant que court le délai de retrait. La retenue les garde pour chaque participant de la purge.
 */
@DisplayName("Retenue des médias d'un achat en ligne pendant le délai de retrait du carton")
class ShoppingStrayMediaRetentionHoldTest {

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final UUID bidId = UUID.randomUUID();

    private ShoppingStrayMediaRetentionHold hold() {
        ShoppingStrayMediaRetentionHold hold = new ShoppingStrayMediaRetentionHold(parcels,
                new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true));
        return hold;
    }

    @Test
    void holdsWhileThePickupWindowRuns_andAsksForADeclarationWithinThirtyDays() {
        when(parcels.existsByBidIdAndStrayArrivalAtAfter(eq(bidId), any(LocalDateTime.class))).thenReturn(true);

        assertThat(hold().holds(bidId, List.of())).isTrue();

        org.mockito.ArgumentCaptor<LocalDateTime> after = org.mockito.ArgumentCaptor.forClass(LocalDateTime.class);
        org.mockito.Mockito.verify(parcels).existsByBidIdAndStrayArrivalAtAfter(eq(bidId), after.capture());
        assertThat(after.getValue()).isBetween(LocalDateTime.now(ZoneOffset.UTC).minusDays(30).minusMinutes(1),
                LocalDateTime.now(ZoneOffset.UTC).minusDays(30).plusMinutes(1));
    }

    @Test
    void releasesOnceTheWindowIsOver_orWithoutACarton() {
        when(parcels.existsByBidIdAndStrayArrivalAtAfter(eq(bidId), any(LocalDateTime.class))).thenReturn(false);

        assertThat(hold().holds(bidId, List.of())).isFalse();
        assertThat(hold().holds(null, List.of())).isFalse();
    }
}

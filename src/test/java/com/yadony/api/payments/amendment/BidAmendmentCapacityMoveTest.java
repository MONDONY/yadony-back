package com.yadony.api.payments.amendment;

import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.CapacityUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Achat resté à quai (lot 5) : les kilos des modifications acquises suivent le colis sur son nouveau trajet. */
class BidAmendmentCapacityMoveTest {

    private final UUID bidId = UUID.randomUUID();
    private final BidAmendmentRepository amendments = mock(BidAmendmentRepository.class);
    private final BidAmendmentCapacity capacity = new BidAmendmentCapacity(mock(AnnouncementRepository.class),
            amendments, new ConcurrentMapCacheManager());
    private final AnnouncementEntity from = trip(CapacityUnit.KG_EXACT, "2.00", AnnouncementStatus.IN_PROGRESS);

    private static AnnouncementEntity trip(CapacityUnit unit, String availableKg, AnnouncementStatus status) {
        AnnouncementEntity trip = new AnnouncementEntity();
        ReflectionTestUtils.setField(trip, "id", UUID.randomUUID());
        trip.setCapacityUnit(unit);
        trip.setAvailableKg(new BigDecimal(availableKg));
        trip.setTotalKg(new BigDecimal("20.00"));
        trip.setStatus(status);
        return trip;
    }

    private BidAmendmentEntity amendment(UUID tripId, String reservedKg) {
        BidAmendmentEntity amendment = new BidAmendmentEntity();
        amendment.setAnnouncementId(tripId);
        amendment.setCapacityReservedKg(reservedKg == null ? null : new BigDecimal(reservedKg));
        return amendment;
    }

    private void given(BidAmendmentEntity... all) {
        when(amendments.findByBidIdForUpdate(bidId)).thenReturn(List.of(all));
        when(amendments.findByBidIdOrderByCreatedAtDesc(bidId)).thenReturn(List.of(all));
    }

    @Test
    @DisplayName("kilos rendus à l'ancien trajet, pris au nouveau, et rendus un jour au nouveau")
    void reservedKilosFollowTheParcel() {
        AnnouncementEntity to = trip(CapacityUnit.KG_EXACT, "10.00", AnnouncementStatus.ACTIVE);
        BidAmendmentEntity acquired = amendment(from.getId(), "3.00");
        BidAmendmentEntity released = amendment(from.getId(), "0.00");
        given(acquired, released, amendment(from.getId(), null));

        assertThat(capacity.heldKg(bidId)).isEqualByComparingTo("3");
        capacity.moveTo(bidId, from, to);

        assertThat(from.getAvailableKg()).isEqualByComparingTo("5");
        assertThat(to.getAvailableKg()).isEqualByComparingTo("7");
        assertThat(acquired.getAnnouncementId()).isEqualTo(to.getId());
        assertThat(acquired.getCapacityReservedKg()).isEqualByComparingTo("3");
        assertThat(released.getAnnouncementId()).isEqualTo(to.getId());
        assertThat(from.getStatus()).as("un trajet parti ne revient pas en recherche")
                .isEqualTo(AnnouncementStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("nouveau trajet au kilo libre : rien n'y est retenu, donc rien ne lui sera rendu")
    void freeCapacityHoldsNothing() {
        AnnouncementEntity to = trip(CapacityUnit.KG_FREE, "10.00", AnnouncementStatus.ACTIVE);
        BidAmendmentEntity acquired = amendment(from.getId(), "3.00");
        given(acquired);

        capacity.moveTo(bidId, from, to);

        assertThat(from.getAvailableKg()).isEqualByComparingTo("5");
        assertThat(to.getAvailableKg()).isEqualByComparingTo("10");
        assertThat(acquired.getCapacityReservedKg()).isEqualByComparingTo("0");
    }
}

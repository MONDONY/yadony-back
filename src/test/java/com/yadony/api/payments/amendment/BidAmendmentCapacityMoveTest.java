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

        assertThat(capacity.heldKg(bidId, from)).isEqualByComparingTo("3");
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

    @Test
    @DisplayName("ancien trajet au kilo libre : l'ajout payé prend ses kilos au nouveau, un ajout refusé n'en prend aucun")
    void paidAmendmentOfAFreeTripTakesItsKilos() {
        AnnouncementEntity free = trip(CapacityUnit.KG_FREE, "20.00", AnnouncementStatus.IN_PROGRESS);
        AnnouncementEntity to = trip(CapacityUnit.KG_EXACT, "10.00", AnnouncementStatus.ACTIVE);
        BidAmendmentEntity paid = amendment(free.getId(), "0.00");
        paid.setAddedWeightKg(new BigDecimal("4.00"));
        paid.setStatus(BidAmendmentStatus.ACCEPTED);
        BidAmendmentEntity declined = amendment(free.getId(), null);
        declined.setAddedWeightKg(new BigDecimal("9.00"));
        declined.setStatus(BidAmendmentStatus.DECLINED);
        given(paid, declined);

        assertThat(capacity.heldKg(bidId, free)).isEqualByComparingTo("4");
        capacity.moveTo(bidId, free, to);

        assertThat(free.getAvailableKg()).as("rien n'y était retenu").isEqualByComparingTo("20");
        assertThat(to.getAvailableKg()).isEqualByComparingTo("6");
        assertThat(paid.getCapacityReservedKg()).as("rendus un jour au nouveau trajet").isEqualByComparingTo("4");
        assertThat(declined.getCapacityReservedKg()).isNull();
    }
}

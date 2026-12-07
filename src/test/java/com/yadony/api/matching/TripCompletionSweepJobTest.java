package com.yadony.api.matching;

import com.yadony.api.matching.port.ExternalParcelCounts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Rattrapage de fin des trajets : lecture par pages, seuls les trajets à colis hors Yadony, erreurs isolées. */
class TripCompletionSweepJobTest {

    private static final List<BidStatus> IN_FLIGHT = List.copyOf(BidStatus.IN_FLIGHT);
    private static final UUID FIRST = new UUID(0L, 0L);

    private AnnouncementRepository announcements;
    private AnnouncementCompletionListener completion;
    private ExternalParcelCounts external;
    private TripCompletionSweepJob job;

    @BeforeEach
    void setUp() {
        announcements = mock(AnnouncementRepository.class);
        completion = mock(AnnouncementCompletionListener.class);
        external = mock(ExternalParcelCounts.class);
        job = new TripCompletionSweepJob(announcements, completion);
        job.setExternalParcelCounts(external);
    }

    private static List<UUID> ids(int n) {
        List<UUID> ids = new ArrayList<>(IntStream.range(0, n).mapToObj(i -> UUID.randomUUID()).toList());
        ids.sort(null);
        return ids;
    }

    @Test
    void onlyTripsCarryingExternalParcels_areChecked_andCompletionsCounted() {
        List<UUID> page = ids(3);
        when(announcements.findInProgressIdsWithoutBidsIn(IN_FLIGHT, FIRST,
                PageRequest.of(0, TripCompletionSweepJob.PAGE_SIZE))).thenReturn(page);
        when(external.tripsWithExternalParcels(page)).thenReturn(Set.of(page.get(0), page.get(2)));
        when(completion.completeIfDone(page.get(0))).thenReturn(true);
        when(completion.completeIfDone(page.get(2))).thenReturn(false);

        assertThat(job.sweep()).isEqualTo(1);

        verify(completion, never()).completeIfDone(page.get(1));
    }

    @Test
    void fullPages_areReadOneAfterTheOther_fromTheLastId() {
        List<UUID> first = ids(TripCompletionSweepJob.PAGE_SIZE);
        List<UUID> second = ids(2);
        when(announcements.findInProgressIdsWithoutBidsIn(IN_FLIGHT, FIRST,
                PageRequest.of(0, TripCompletionSweepJob.PAGE_SIZE))).thenReturn(first);
        when(announcements.findInProgressIdsWithoutBidsIn(IN_FLIGHT, first.get(first.size() - 1),
                PageRequest.of(0, TripCompletionSweepJob.PAGE_SIZE))).thenReturn(second);
        when(external.tripsWithExternalParcels(any())).thenReturn(Set.copyOf(second));
        when(completion.completeIfDone(any())).thenReturn(true);

        assertThat(job.sweep()).isEqualTo(2);
    }

    @Test
    void aFailingTrip_doesNotStopTheOthers() {
        List<UUID> page = ids(2);
        when(announcements.findInProgressIdsWithoutBidsIn(eq(IN_FLIGHT), eq(FIRST), any())).thenReturn(page);
        when(external.tripsWithExternalParcels(page)).thenReturn(Set.copyOf(page));
        when(completion.completeIfDone(page.get(0))).thenThrow(new IllegalStateException("verrou"));
        when(completion.completeIfDone(page.get(1))).thenReturn(true);

        assertThat(job.sweep()).isEqualTo(1);
    }

    @Test
    void unreadableCandidates_endThePassQuietly() {
        when(announcements.findInProgressIdsWithoutBidsIn(any(), any(), any()))
                .thenThrow(new IllegalStateException("base"));

        assertThat(job.sweep()).isZero();
        verifyNoInteractions(completion);
    }

    @Test
    void withoutExternalParcelsPort_nothingIsRead() {
        TripCompletionSweepJob bare = new TripCompletionSweepJob(announcements, completion);

        bare.run();

        verifyNoInteractions(announcements, completion);
    }
}

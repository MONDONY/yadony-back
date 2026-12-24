package com.yadony.api.shopping;

import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.MatchingNegotiationConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** Drapeau du Shopping et relance ; le comportement complet est dans {@code ShoppingSchedulerIT}. */
class ShoppingReplyReminderServiceTest {

    private final BidRepository bids = mock(BidRepository.class);
    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

    @Test
    @DisplayName("drapeau éteint : aucun autre voyageur à proposer, aucune relance")
    void noReminderWhenShoppingIsOff() {
        var service = new ShoppingReplyReminderService(bids, parcels, mock(AnnouncementRepository.class),
                mock(MatchingNegotiationConfig.class), events,
                new ShoppingProperties(false, 2, 60, 30, 10, 25, false, true));

        assertThat(service.remindIfDue(UUID.randomUUID(), LocalDateTime.of(2026, 12, 24, 10, 0))).isFalse();

        verifyNoInteractions(bids, parcels, events);
    }
}

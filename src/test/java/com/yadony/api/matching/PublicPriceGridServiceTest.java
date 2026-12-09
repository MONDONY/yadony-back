package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.PublicPriceGridResponse;
import com.yadony.api.payments.currency.ActiveCurrencyResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PublicPriceGridServiceTest {

    @Mock UserRepository userRepository;
    @Mock BlockVisibility blockVisibility;
    @Mock PriceGridItemRepository gridRepo;
    @Mock PriceGridService priceGridService;
    @Mock ActiveCurrencyResolver activeCurrencyResolver;

    PublicPriceGridService service;

    final UUID travelerId = UUID.randomUUID();
    final UUID viewerId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new PublicPriceGridService(userRepository, blockVisibility, gridRepo,
                priceGridService, activeCurrencyResolver);
        lenient().when(activeCurrencyResolver.resolve(travelerId)).thenReturn("EUR");
    }

    private UserEntity traveler(boolean gpPro) {
        UserEntity u = new UserEntity();
        u.setGpPro(gpPro);
        return u;
    }

    private PriceGridItemEntity item(String label, String net) {
        PriceGridItemEntity e = new PriceGridItemEntity();
        e.setTravelerId(travelerId);
        e.setLabel(label);
        e.setUnitPriceNet(new BigDecimal(net));
        return e;
    }

    @Test
    void gpPro_servesDisplayPricesInTheTravelersCurrency() {
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler(true)));
        when(gridRepo.findByTravelerIdOrderByPositionAsc(travelerId))
                .thenReturn(List.of(item("Téléphone", "40.00"), item("Document", "10.00")));
        when(priceGridService.displayPrice(new BigDecimal("40.00"), travelerId)).thenReturn(new BigDecimal("42.00"));
        when(priceGridService.displayPrice(new BigDecimal("10.00"), travelerId)).thenReturn(new BigDecimal("10.50"));
        when(priceGridService.displaysPriceBeforeServiceFee()).thenReturn(false);

        PublicPriceGridResponse grid = service.getPublicGrid(travelerId, viewerId);

        assertThat(grid.currency()).isEqualTo("EUR");
        assertThat(grid.priceBeforeServiceFee()).isFalse();
        assertThat(grid.items()).extracting(PublicPriceGridResponse.Item::label)
                .containsExactly("Téléphone", "Document");
        assertThat(grid.items()).extracting(PublicPriceGridResponse.Item::unitPriceDisplay)
                .containsExactly(new BigDecimal("42.00"), new BigDecimal("10.50"));
    }

    @Test
    void gpProWithoutGrid_servesAnEmptyList() {
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler(true)));
        when(gridRepo.findByTravelerIdOrderByPositionAsc(travelerId)).thenReturn(List.of());

        assertThat(service.getPublicGrid(travelerId, viewerId).items()).isEmpty();
    }

    @Test
    void notGpPro_isNotFound() {
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler(false)));

        assertThatThrownBy(() -> service.getPublicGrid(travelerId, viewerId))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        verifyNoInteractions(gridRepo);
    }

    @Test
    void unknownTraveler_isNotFound() {
        when(userRepository.findById(travelerId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getPublicGrid(travelerId, viewerId))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void blocked_isNotFoundBeforeAnyRead() {
        doThrow(new YadonyBusinessException(HttpStatus.NOT_FOUND, "not-found", "Not Found", "x"))
                .when(blockVisibility).assertVisible(viewerId, travelerId);

        assertThatThrownBy(() -> service.getPublicGrid(travelerId, viewerId))
                .isInstanceOf(YadonyBusinessException.class);
        verifyNoInteractions(userRepository, gridRepo);
    }
}

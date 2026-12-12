package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import com.yadony.api.payments.cash.PaymentMethod;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Règles de création d'un colis achat en ligne que le parcours HTTP ne couvre pas : un trajet de société avec un magasin
 * de départ est refusé (la réception en magasin n'est pas dans ce lot : l'achat serait livré chez le voyageur alors que
 * le trajet prévoit une remise au magasin).
 */
@DisplayName("Création d'un colis achat en ligne : trajet avec magasin de départ")
class ShoppingGateCreationTest {

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingViewService viewService = mock(ShoppingViewService.class);
    private final ShoppingGateAdapter gate =
            new ShoppingGateAdapter(new ShoppingProperties(true, 2, 60, 30), parcels, viewService);

    private static AnnouncementEntity planeTrip() {
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setTransportMode(TransportMode.PLANE);
        trip.setDepartureDate(LocalDate.now(ZoneOffset.UTC).plusDays(10));
        return trip;
    }

    private static ShoppingDetailsRequest details() {
        return new ShoppingDetailsRequest("zara", "Zara", LocalDate.now(ZoneOffset.UTC).plusDays(3));
    }

    @Test
    @DisplayName("magasin de départ : 422 shopping-store-trip-not-supported, avant toute écriture")
    void tripWithADepartureStoreIsRefused() {
        AnnouncementEntity trip = planeTrip();
        trip.setDepartureStoreId(UUID.randomUUID());

        assertThatThrownBy(() -> gate.validateCreation(trip, details(), PaymentMethod.STRIPE, new BigDecimal("40")))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    org.assertj.core.api.Assertions.assertThat(e.getStatus())
                            .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    org.assertj.core.api.Assertions.assertThat(e.getErrorCode())
                            .isEqualTo("shopping-store-trip-not-supported");
                });
        verifyNoInteractions(parcels, viewService);
    }

    @Test
    @DisplayName("magasin d'arrivée seul : la réception reste chez le voyageur, la création passe")
    void tripWithAnArrivalStoreOnlyIsAccepted() {
        AnnouncementEntity trip = planeTrip();
        trip.setArrivalStoreId(UUID.randomUUID());

        assertThatCode(() -> gate.validateCreation(trip, details(), PaymentMethod.STRIPE, new BigDecimal("40")))
                .doesNotThrowAnyException();
    }
}

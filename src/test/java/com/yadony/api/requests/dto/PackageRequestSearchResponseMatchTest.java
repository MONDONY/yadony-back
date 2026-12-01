package com.yadony.api.requests.dto;

import com.yadony.api.matching.MatchingService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PackageRequestSearchResponseMatchTest {

    private PackageRequestSearchResponse base(UUID id) {
        return new PackageRequestSearchResponse(
                id, "Paris", "Dakar",
                null, null, null, null,
                LocalDate.of(2026, 8, 10), 5,
                new BigDecimal("2"), null, null, null,
                new BigDecimal("40"), true, null,
                null, null,
                new PackageRequestSearchResponse.SenderPublicProfile(
                        UUID.randomUUID(), "Fatou S.", 4.9, 12, true, false, null),
                Set.of(), List.of(), false, false,
                null, null, null, "EUR", Set.of(), new BigDecimal("44.80"), null, null, null);
    }

    @Test
    void withMatch_renseigneLesTroisChampsSansToucherAuReste() {
        UUID id = UUID.randomUUID();
        UUID tripId = UUID.randomUUID();
        PackageRequestSearchResponse sans = base(id);

        PackageRequestSearchResponse avec = sans.withMatch(
                new MatchingService.MatchInfo(id, tripId, LocalDate.of(2026, 8, 12), 94));

        assertThat(avec.matchScore()).isEqualTo(94);
        assertThat(avec.matchedTripId()).isEqualTo(tripId);
        assertThat(avec.matchedTripDepartureDate()).isEqualTo(LocalDate.of(2026, 8, 12));
        assertThat(avec.id()).isEqualTo(id);
        assertThat(avec.departureCity()).isEqualTo("Paris");
        assertThat(avec.sender().displayName()).isEqualTo("Fatou S.");
    }

    @Test
    void lesCopiesGardentLaValeurDuColis() {
        PackageRequestSearchResponse b = base(UUID.randomUUID());
        PackageRequestSearchResponse avecValeur = new PackageRequestSearchResponse(
                b.id(), b.departureCity(), b.arrivalCity(), b.departureLat(), b.departureLng(), b.arrivalLat(),
                b.arrivalLng(), b.desiredDate(), b.dateToleranceDays(), b.weightKg(), b.parcelSize(),
                b.transportMode(), b.contentCategory(), b.targetPriceEur(), b.negotiable(), b.photoUrl(),
                b.pickupNeighborhood(), b.deliveryNeighborhood(), b.sender(), b.acceptedPaymentMethods(),
                b.photos(), b.isFavorite(), b.urgent(), b.matchScore(), b.matchedTripId(),
                b.matchedTripDepartureDate(), b.currency(), b.availablePaymentMethods(), b.grossPriceEur(),
                b.convertedDisplayPrice(), b.convertedCurrency(), b.uniqueViewerCount(), b.myNegotiation(),
                b.commissionGridId(), b.itemSize(), new BigDecimal("750.00"), "EUR", true);

        for (PackageRequestSearchResponse copie : List.of(
                avecValeur.withMatch(new MatchingService.MatchInfo(b.id(), UUID.randomUUID(),
                        LocalDate.of(2026, 8, 12), 94)),
                avecValeur.withConvertedPrice(new BigDecimal("29384"), "XOF"),
                avecValeur.withUniqueViewerCount(3L),
                avecValeur.withMyNegotiation(null))) {
            assertThat(copie.parcelValue()).isEqualByComparingTo("750.00");
            assertThat(copie.parcelValueCurrency()).isEqualTo("EUR");
            assertThat(copie.highValueParcel()).isTrue();
        }
        // Ancienne arité : pas de valeur, pas de pastille.
        assertThat(b.parcelValue()).isNull();
        assertThat(b.parcelValueCurrency()).isNull();
        assertThat(b.highValueParcel()).isFalse();
    }

    @Test
    void sansMatch_lesTroisChampsSontNuls() {
        PackageRequestSearchResponse sans = base(UUID.randomUUID());

        assertThat(sans.matchScore()).isNull();
        assertThat(sans.matchedTripId()).isNull();
        assertThat(sans.matchedTripDepartureDate()).isNull();
    }
}

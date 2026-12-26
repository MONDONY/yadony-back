package com.yadony.api.admin.export;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.disputes.DisputeEntity;
import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.PaymentEntity;
import com.yadony.api.payments.PaymentRepository;
import com.yadony.api.payments.PaymentStatus;
import com.yadony.api.requests.entity.PackageRequestEntity;
import com.yadony.api.requests.entity.PackageRequestStatus;
import com.yadony.api.requests.entity.ParcelSize;
import com.yadony.api.requests.repository.PackageRequestRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdminExportServiceTest {

    @Mock PaymentRepository paymentRepository;
    @Mock UserRepository userRepository;
    @Mock DisputeRepository disputeRepository;
    @Mock com.yadony.api.auth.FirebaseContactService firebaseContact;
    @Mock AnnouncementRepository announcementRepository;
    @Mock PackageRequestRepository packageRequestRepository;

    private AdminExportService service() {
        org.mockito.Mockito.lenient()
                .when(firebaseContact.getContacts(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new java.util.HashMap<>());
        return new AdminExportService(paymentRepository, userRepository, disputeRepository, firebaseContact,
                announcementRepository, packageRequestRepository);
    }

    private static String text(byte[] csv) {
        return new String(csv, StandardCharsets.UTF_8);
    }

    @Test
    void exportTransactions_writesHeaderAndRows() {
        PaymentEntity p = new PaymentEntity();
        p.setBidId(UUID.randomUUID());
        p.setAmount(new BigDecimal("100.00"));
        p.setCommissionAmount(new BigDecimal("12.00"));
        p.setStatus(PaymentStatus.RELEASED);
        p.setStripePaymentIntentId("pi_123");
        when(paymentRepository.findAllByCreatedAtBetweenOrderByCreatedAtAsc(any(), any()))
                .thenReturn(List.of(p));

        String csv = text(service().exportTransactions(null, null));

        assertThat(csv).contains("id,bidId,statut,rail,devise,montant,commission,rembourse");
        assertThat(csv).contains("RELEASED");
        assertThat(csv).contains("100.00");
        assertThat(csv).contains("pi_123");
        assertThat(csv).startsWith("\uFEFF");
    }

    // Les colonnes « montantEur » mêlaient des XOF et des EUR sous un même nom.
    @Test
    void exportTransactions_writesRailAndCurrencyPerRow() {
        PaymentEntity card = new PaymentEntity();
        card.setBidId(UUID.randomUUID());
        card.setAmount(new BigDecimal("100.00"));
        card.setCommissionAmount(new BigDecimal("12.00"));
        card.setCurrency("eur");
        card.setStatus(PaymentStatus.RELEASED);
        card.setStripePaymentIntentId("pi_card");
        PaymentEntity mobileMoney = new PaymentEntity();
        mobileMoney.setBidId(UUID.randomUUID());
        mobileMoney.setRail(com.yadony.api.payments.PaymentRail.PAWAPAY);
        mobileMoney.setCurrency("XOF");
        mobileMoney.setAmount(new BigDecimal("6600.00"));
        mobileMoney.setCommissionAmount(new BigDecimal("600.00"));
        mobileMoney.setStatus(PaymentStatus.RELEASED);
        when(paymentRepository.findAllByCreatedAtBetweenOrderByCreatedAtAsc(any(), any()))
                .thenReturn(List.of(card, mobileMoney));

        String csv = text(service().exportTransactions(null, null));

        assertThat(csv).contains("RELEASED,STRIPE,EUR,100.00,12.00");
        assertThat(csv).contains("RELEASED,PAWAPAY,XOF,6600.00,600.00");
    }

    @Test
    void exportTransactions_dateRange_isInclusiveOfToDay() {
        when(paymentRepository.findAllByCreatedAtBetweenOrderByCreatedAtAsc(any(), any()))
                .thenReturn(List.of());
        ArgumentCaptor<LocalDateTime> fromCap = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> toCap = ArgumentCaptor.forClass(LocalDateTime.class);

        service().exportTransactions(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31));

        verify(paymentRepository).findAllByCreatedAtBetweenOrderByCreatedAtAsc(fromCap.capture(), toCap.capture());
        assertThat(fromCap.getValue()).isEqualTo(LocalDateTime.of(2026, 1, 1, 0, 0));
        // Borne haute exclusive au lendemain → couvre toute la journée du 31.
        assertThat(toCap.getValue()).isEqualTo(LocalDateTime.of(2026, 2, 1, 0, 0));
    }

    @Test
    void exportUsers_escapesCommasAndQuotes() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-jean");
        u.setFirstName("Jean, dit \"Jeannot\"");
        u.setLastName("Dupont");
        when(userRepository.findAllByCreatedAtBetweenOrderByCreatedAtAsc(any(), any()))
                .thenReturn(List.of(u));

        String csv = text(service().exportUsers(null, null));

        assertThat(csv).contains("\"Jean, dit \"\"Jeannot\"\"\"");
    }

    @Test
    void exportDisputes_includesResolutionColumns() {
        DisputeEntity d = new DisputeEntity();
        d.setBidId(UUID.randomUUID());
        d.setType("DAMAGED");
        d.setStatus("RESOLVED");
        d.setResolutionType("RESOLVED_FOR_SENDER");
        when(disputeRepository.findAllByCreatedAtBetweenOrderByCreatedAtAsc(any(), any()))
                .thenReturn(List.of(d));

        String csv = text(service().exportDisputes(null, null));

        assertThat(csv).contains("RESOLVED_FOR_SENDER");
    }

    @Test
    void exportPayouts_onlyGuaranteePaid_withAmount() {
        DisputeEntity d = new DisputeEntity();
        d.setBidId(UUID.randomUUID());
        d.setBeneficiaryUserId(UUID.randomUUID());
        d.setGuaranteeAmountCents(15000L);
        d.setResolutionNote("colis perdu");
        d.setResolvedAt(OffsetDateTime.now());
        when(disputeRepository.findAllByResolutionTypeAndResolvedAtBetweenOrderByResolvedAtAsc(
                eq("GUARANTEE_PAID"), any(), any()))
                .thenReturn(List.of(d));

        String csv = text(service().exportPayouts(null, null));

        assertThat(csv).contains("disputeId,bidId,beneficiaireUserId,montantCents");
        assertThat(csv).contains("15000");
        assertThat(csv).contains("colis perdu");
    }

    @Test
    void exportPayouts_nullAmount_writesEmptyCell() {
        DisputeEntity d = new DisputeEntity();
        d.setResolvedAt(OffsetDateTime.now());
        when(disputeRepository.findAllByResolutionTypeAndResolvedAtBetweenOrderByResolvedAtAsc(
                eq("GUARANTEE_PAID"), any(), any()))
                .thenReturn(List.of(d));

        String csv = text(service().exportPayouts(null, null));

        // ligne = disputeId vide,bidId vide,beneficiaire vide,montant vide,motif vide,date
        assertThat(csv.lines().count()).isEqualTo(2);
    }

    @Test
    void exportAnnouncements_writesHeaderAndRow_withoutPersonalData() {
        UUID travelerId = UUID.randomUUID();
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(travelerId);
        a.setTransportMode(TransportMode.PLANE);
        a.setDepartureCity("Paris");
        a.setDepartureCountryCode("FR");
        a.setArrivalCity("Dakar");
        a.setArrivalCountryCode("SN");
        a.setDepartureDate(LocalDate.of(2026, 12, 20));
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setTotalKg(new BigDecimal("23.00"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("9.50"));
        a.setCurrency("eur");
        a.setPickupAddressLabel("12 rue de la Paix, Paris");
        when(announcementRepository.findAllByDepartureDateBetweenAndStatusInOrderByDepartureDateAscCreatedAtAsc(any(), any(), any()))
                .thenReturn(List.of(a));

        String csv = text(service().exportAnnouncements(null, null, null));

        assertThat(csv).startsWith("\uFEFF");
        assertThat(csv).contains("id,voyageurId,modeTransport,villeDepart,paysDepart,villeArrivee,paysArrivee");
        assertThat(csv).contains(travelerId.toString());
        assertThat(csv).contains("PLANE,Paris,FR,Dakar,SN,2026-12-20");
        assertThat(csv).contains("ACTIVE,23.00,10.00,0,9.50,EUR,");
        // adresse exacte : jamais dans l'export
        assertThat(csv).doesNotContain("rue de la Paix");
        assertThat(csv.lines().count()).isEqualTo(2);
    }

    @Test
    void exportAnnouncements_nullAmounts_writeEmptyCells() {
        AnnouncementEntity a = new AnnouncementEntity();
        when(announcementRepository.findAllByDepartureDateBetweenAndStatusInOrderByDepartureDateAscCreatedAtAsc(any(), any(), any()))
                .thenReturn(List.of(a));

        String csv = text(service().exportAnnouncements(null, null, null));

        assertThat(csv.lines().count()).isEqualTo(2);
    }

    @Test
    void exportAnnouncements_filtersOnDepartureDate_andAllStatusesByDefault() {
        when(announcementRepository.findAllByDepartureDateBetweenAndStatusInOrderByDepartureDateAscCreatedAtAsc(any(), any(), any()))
                .thenReturn(List.of());

        service().exportAnnouncements(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31), null);

        verify(announcementRepository).findAllByDepartureDateBetweenAndStatusInOrderByDepartureDateAscCreatedAtAsc(
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31),
                java.util.EnumSet.allOf(AnnouncementStatus.class));
    }

    @Test
    void exportAnnouncements_noDates_usesOpenBoundsSoFutureTripsAreIncluded() {
        when(announcementRepository.findAllByDepartureDateBetweenAndStatusInOrderByDepartureDateAscCreatedAtAsc(any(), any(), any()))
                .thenReturn(List.of());

        service().exportAnnouncements(null, null, List.of());

        verify(announcementRepository).findAllByDepartureDateBetweenAndStatusInOrderByDepartureDateAscCreatedAtAsc(
                LocalDate.of(2000, 1, 1), LocalDate.of(2100, 12, 31),
                java.util.EnumSet.allOf(AnnouncementStatus.class));
    }

    @Test
    void exportAnnouncements_statusFilter_isCaseInsensitiveAndTrimmed() {
        when(announcementRepository.findAllByDepartureDateBetweenAndStatusInOrderByDepartureDateAscCreatedAtAsc(any(), any(), any()))
                .thenReturn(List.of());

        service().exportAnnouncements(null, null, List.of("active", " IN_PROGRESS ", ""));

        verify(announcementRepository).findAllByDepartureDateBetweenAndStatusInOrderByDepartureDateAscCreatedAtAsc(
                any(), any(), eq(java.util.EnumSet.of(AnnouncementStatus.ACTIVE, AnnouncementStatus.IN_PROGRESS)));
    }

    @Test
    void exportAnnouncements_unknownStatus_isRejectedNotIgnored() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service().exportAnnouncements(null, null, List.of("ACTIVE", "FINISHED")))
                .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                .extracting(e -> ((com.yadony.api.common.YadonyBusinessException) e).getStatus())
                .isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);
        org.mockito.Mockito.verifyNoInteractions(announcementRepository);
    }

    @Test
    void exportPackageRequests_filtersOnCreationDate_andStatus() {
        when(packageRequestRepository.findAllByCreatedAtBetweenAndStatusInOrderByCreatedAtAsc(any(), any(), any()))
                .thenReturn(List.of());

        service().exportPackageRequests(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31), List.of("open", "NEGOTIATING"));

        verify(packageRequestRepository).findAllByCreatedAtBetweenAndStatusInOrderByCreatedAtAsc(
                LocalDate.of(2026, 12, 1).atStartOfDay(), LocalDate.of(2027, 1, 1).atStartOfDay(),
                java.util.EnumSet.of(PackageRequestStatus.OPEN, PackageRequestStatus.NEGOTIATING));
    }

    @Test
    void exportAnnouncements_neutralisesFormulaInCityName() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setDepartureCity("=HYPERLINK(\"http://x\")");
        when(announcementRepository.findAllByDepartureDateBetweenAndStatusInOrderByDepartureDateAscCreatedAtAsc(any(), any(), any()))
                .thenReturn(List.of(a));

        String csv = text(service().exportAnnouncements(null, null, null));

        assertThat(csv).contains("'=HYPERLINK");
    }

    @Test
    void exportPackageRequests_writesHeaderAndRow_withoutRecipientData() {
        UUID senderId = UUID.randomUUID();
        PackageRequestEntity r = new PackageRequestEntity();
        r.setSenderId(senderId);
        r.setDepartureCity("Lyon");
        r.setArrivalCity("Abidjan");
        r.setDesiredDate(LocalDate.of(2026, 12, 22));
        r.setWeightKg(new BigDecimal("5.50"));
        r.setParcelSize(ParcelSize.MEDIUM);
        r.setContentCategory("Vêtements, chaussures");
        r.setTargetPriceEur(new BigDecimal("40.00"));
        r.setCurrency("eur");
        r.setStatus(PackageRequestStatus.OPEN);
        r.setParcelValueAmount(new BigDecimal("120.00"));
        r.setParcelValueCurrency("EUR");
        r.setRecipientName("Awa Diop");
        r.setRecipientPhone("+221770000000");
        r.setPickupAddressLabel("3 avenue Jean Jaurès, Lyon");
        when(packageRequestRepository.findAllByCreatedAtBetweenAndStatusInOrderByCreatedAtAsc(any(), any(), any()))
                .thenReturn(List.of(r));

        String csv = text(service().exportPackageRequests(null, null, null));

        assertThat(csv).startsWith("\uFEFF");
        assertThat(csv).contains("id,expediteurId,villeDepart,villeArrivee,dateSouhaitee,poidsKg,taille");
        assertThat(csv).contains(senderId.toString());
        assertThat(csv).contains("Lyon,Abidjan,2026-12-22,5.50,MEDIUM,");
        // virgule dans le texte : la cellule est mise entre guillemets
        assertThat(csv).contains("\"Vêtements, chaussures\"");
        assertThat(csv).contains("OPEN,120.00,EUR");
        assertThat(csv).doesNotContain("Awa Diop").doesNotContain("+221770000000").doesNotContain("Jean Jaurès");
        assertThat(csv.lines().count()).isEqualTo(2);
    }

    @Test
    void exportPackageRequests_empty_writesOnlyHeader() {
        when(packageRequestRepository.findAllByCreatedAtBetweenAndStatusInOrderByCreatedAtAsc(any(), any(), any()))
                .thenReturn(List.of());

        String csv = text(service().exportPackageRequests(null, null, null));

        assertThat(csv.lines().count()).isEqualTo(1);
    }
}

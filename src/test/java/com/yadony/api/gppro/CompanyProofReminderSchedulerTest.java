package com.yadony.api.gppro;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * Rappels du justificatif sur base réelle (H2, sans transaction de test) : la ligne {@code notifications} doit
 * exister, et le marqueur {@code company_proof_reminders} borne la relance à une par semaine et le rappel « liquide »
 * à un seul.
 */
@SpringBootTest
@ActiveProfiles("test")
class CompanyProofReminderSchedulerTest {

    @Autowired CompanyProofReminderScheduler scheduler;
    @Autowired CompanyProofCashReminderListener cashListener;
    @Autowired UserRepository userRepository;
    @Autowired CompanyProofRepository proofs;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired JdbcTemplate jdbc;
    @SpyBean UserRepository spyUsers;

    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate cleanupJdbc;

    @org.junit.jupiter.api.AfterEach
    void wipeCompanyRows() {
        com.yadony.api.common.CompanyTestData.wipe(cleanupJdbc);
    }

    @BeforeEach
    void setUp() {
        doAnswer(inv -> spyUsers.findById(inv.getArgument(0))).when(spyUsers).findByIdForUpdate(any());
    }

    private UserEntity company(String number) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-cpr-" + suffix);
        u.setUsername("cpr" + suffix);
        u.setFirstName("Awa");
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.VERIFIED);
        u.setRoles(new HashSet<>(Set.of(Role.TRAVELER)));
        u.setGpPro(true);
        u.becomeProfessional("Acme Transit", number, "SN", "2026-11-10");
        return userRepository.saveAndFlush(u);
    }

    private int reminders(UUID userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id = ? AND type = ?",
                Integer.class, userId, CompanyProofNotifications.REMINDER);
    }

    private BidEntity parcel(UUID creatorId, PaymentMethod method) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(creatorId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().minusDays(2));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Dakar Centre");
        a.setDeliveryLat(new BigDecimal("14.693000"));
        a.setDeliveryLng(new BigDecimal("-17.447000"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("5.00"));
        a.setStatus(AnnouncementStatus.IN_PROGRESS);
        a = announcementRepository.save(a);
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(UUID.randomUUID());
        bid.setWeightKg(new BigDecimal("5.00"));
        bid.setStatus(BidStatus.COMPLETED);
        bid.setPaymentMethod(method);
        return bidRepository.save(bid);
    }

    @Test
    void weekly_reminder_sent_once_per_7_days() {
        UserEntity withoutProof = company(null);
        UserEntity underReview = company(null);
        proofs.saveAndFlush(new CompanyProofEntity(underReview.getId(), "SN-DKR-2024-B-1"));
        UserEntity grandfathered = company("SN DKR 2019 B 778");

        scheduler.run();
        scheduler.run();

        assertThat(reminders(withoutProof.getId())).isEqualTo(1);
        assertThat(reminders(underReview.getId())).isZero();
        assertThat(reminders(grandfathered.getId())).isZero();

        jdbc.update("UPDATE company_proof_reminders SET last_reminder_at = ? WHERE user_id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusDays(8), withoutProof.getId());
        scheduler.run();

        assertThat(reminders(withoutProof.getId())).isEqualTo(2);
    }

    @Test
    void cash_delivery_confirmed_sends_one_proof_reminder_to_company_without_proof() {
        UserEntity company = company(null);
        BidEntity card = parcel(company.getId(), PaymentMethod.STRIPE);
        BidEntity cash = parcel(company.getId(), PaymentMethod.CASH);
        BidEntity secondCash = parcel(company.getId(), PaymentMethod.CASH);

        cashListener.onDeliveryConfirmed(new DeliveryConfirmedEvent(card.getId(), card.getSenderId(), company.getId()));
        assertThat(reminders(company.getId())).isZero();

        cashListener.onDeliveryConfirmed(new DeliveryConfirmedEvent(cash.getId(), cash.getSenderId(), company.getId()));
        cashListener.onDeliveryConfirmed(
                new DeliveryConfirmedEvent(secondCash.getId(), secondCash.getSenderId(), company.getId()));
        assertThat(reminders(company.getId())).isEqualTo(1);

        UserEntity grandfathered = company("SN DKR 2019 B 779");
        BidEntity theirs = parcel(grandfathered.getId(), PaymentMethod.CASH);
        cashListener.onDeliveryConfirmed(
                new DeliveryConfirmedEvent(theirs.getId(), theirs.getSenderId(), grandfathered.getId()));
        assertThat(reminders(grandfathered.getId())).isZero();
    }

    @Test
    void cash_listener_never_throws_back_at_the_delivery_flow() {
        cashListener.onDeliveryConfirmed(new DeliveryConfirmedEvent(UUID.randomUUID(), UUID.randomUUID(), null));
        cashListener.onDeliveryConfirmed(new DeliveryConfirmedEvent(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID()));
    }
}

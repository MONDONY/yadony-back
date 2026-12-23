package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.cancellation.CancellationReason;
import com.yadony.api.cancellation.events.BidCancelledBeforePaymentEvent;
import com.yadony.api.cancellation.events.CancellationConfirmedEvent;
import com.yadony.api.cancellation.events.TripCancelledEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidService;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.CapacityUnit;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.events.BidAcceptedEvent;
import com.yadony.api.matching.events.BidAwaitingPaymentAbandonedEvent;
import com.yadony.api.matching.events.BidExpiredOnDepartureEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.matching.events.HandoverExpiredEvent;
import com.yadony.api.matching.events.ParcelRefusedEvent;
import com.yadony.api.matching.events.VoyageurNoShowEvent;
import com.yadony.api.payments.PaymentEntity;
import com.yadony.api.payments.PaymentRail;
import com.yadony.api.payments.PaymentRepository;
import com.yadony.api.payments.PaymentStatus;
import com.yadony.api.payments.cash.CashCommissionService;
import com.yadony.api.payments.cash.CommissionSource;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.events.AdminPaymentRefundedEvent;
import com.yadony.api.payments.events.MobileMoneyPaymentConfirmedEvent;
import com.yadony.api.payments.events.MobileMoneyPaymentExpiredEvent;
import com.yadony.api.payments.events.PaymentMethodAddedEvent;
import com.yadony.api.payments.events.StripeOnboardingCompletedEvent;
import com.yadony.api.payments.mobilemoney.MobileMoneyBidPaymentService;
import com.yadony.api.payments.wallet.WalletAccountEntity;
import com.yadony.api.payments.wallet.WalletAccountRepository;
import com.yadony.api.promo.PromoCodeRepository;
import com.yadony.api.promo.PromoCodeStatus;
import com.yadony.api.promo.PromoService;
import com.yadony.api.requests.event.PackageRequestAcceptedEvent;
import com.yadony.api.rewards.wheel.config.CountryConfig;
import com.yadony.api.rewards.wheel.config.ObjectiveConfig;
import com.yadony.api.rewards.wheel.config.ObjectiveType;
import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.PrizeType;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfig;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSection;
import com.yadony.api.rewards.wheel.dto.MyRewardResponse;
import com.yadony.api.rewards.wheel.dto.WheelSpinResponse;
import com.yadony.api.rewards.wheel.dto.WheelStateResponse;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Objectifs et annulations sur un vrai PostgreSQL, par les vrais chemins d'acceptation. Événement utilisé selon le
 * rail : carte, automatisation et espèces {@link BidAcceptedEvent} ; mobile money
 * {@link MobileMoneyPaymentConfirmedEvent} ; demande négociée {@code BidMaterializedEvent}.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Roue : objectifs et annulations (PostgreSQL)")
class WheelObjectivesPostgresIT {

    private static final int WIN = 0;
    private static final int LOSE = 9_999;

    private static EmbeddedPostgres postgres;

    /** Chaque chemin qui confirme un colis, et l'événement qui le dit à la roue. */
    enum Rail {
        /** Offre payée par carte, acceptée par le voyageur : {@code BidAcceptedEvent}. */
        CARD,
        /** La même, acceptée par une automatisation : {@code BidAcceptedEvent}. */
        AUTOMATION,
        /** Espèces, après la commission du voyageur : {@code BidAcceptedEvent}. */
        CASH,
        /** Dépôt encaissé : {@code MobileMoneyPaymentConfirmedEvent}. */
        MOBILE_MONEY,
        /** Demande négociée : {@code PackageRequestAcceptedEvent}, puis {@code BidMaterializedEvent}. */
        NEGOTIATED
    }

    @Autowired WheelStateService states;
    @Autowired WheelSpinService spins;
    @Autowired MyRewardsService rewards;
    @Autowired WheelSeriesRepository seriesRepository;
    @Autowired WheelConfigService config;
    @Autowired WheelCancellationListener cancellations;
    @Autowired UserRepository userRepository;
    @Autowired PromoCodeRepository promoCodeRepository;
    @Autowired PromoService promoService;
    @Autowired BidService bidService;
    @Autowired CashCommissionService cashCommissionService;
    @Autowired MobileMoneyBidPaymentService mobileMoney;
    @Autowired BidRepository bidRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired PaymentRepository paymentRepository;
    @Autowired WalletAccountRepository walletAccountRepository;
    @Autowired ApplicationEventPublisher events;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean FirebaseContactService firebaseContact;

    private volatile int roll;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
    }

    @BeforeEach
    void openWheel() {
        roll = LOSE;
        phone("+33612345678");
        when(firebaseContact.readContactStrict(any())).thenReturn(Optional.of(FirebaseContactService.Contact.EMPTY));
        ReflectionTestUtils.setField(spins, "random", (RandomGenerator) new RandomGenerator() {
            @Override
            public long nextLong() {
                return 0;
            }

            @Override
            public int nextInt(int bound) {
                return bound == 10_000 ? roll : 0;
            }
        });
        wheel(true);
        objectives(3, true);
        config.update(WheelSection.COUNTRIES, List.of(new CountryConfig("33", null, true, null),
                new CountryConfig("221", null, false, null)), null);
    }

    // ── Décor ────────────────────────────────────────────────────────────────────

    private void phone(String number) {
        when(firebaseContact.getContact(any())).thenReturn(new FirebaseContactService.Contact(number, null, null));
    }

    private void wheel(boolean active) {
        config.update(WheelSection.NORMAL, new WheelConfig(active, 2, 300, 50, 18, 30, List.of(new PrizeConfig(
                UUID.nameUUIDFromBytes("objectives-it".getBytes()), PrizeType.FEE_CODE, 80, null, 14, 600,
                WheelAudience.ALL, true))), null);
    }

    private void objectives(int chances, boolean active) {
        config.update(WheelSection.OBJECTIVES, List.of(
                new ObjectiveConfig(ObjectiveType.ACCOUNT_COMPLETED, chances, active),
                new ObjectiveConfig(ObjectiveType.PAYMENT_METHOD_ADDED, 1, active),
                new ObjectiveConfig(ObjectiveType.PARCEL_SENT, chances, active),
                new ObjectiveConfig(ObjectiveType.TRIP_FIRST_PARCEL, chances, active)), null);
    }

    private UserEntity user(KycStatus kyc, String lastName) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("wheel-obj-" + UUID.randomUUID());
        user.setFirstName("Awa");
        user.setLastName(lastName);
        user.setBirthDate(LocalDate.of(1990, 1, 1));
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(kyc);
        user.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private UserEntity user() {
        return user(KycStatus.VERIFIED, "Diallo");
    }

    private AnnouncementEntity trip(UserEntity owner) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(owner.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().plusDays(10));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Gare du Nord");
        a.setPickupLat(new BigDecimal("48.880000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Plateau");
        a.setDeliveryLat(new BigDecimal("14.690000"));
        a.setDeliveryLng(new BigDecimal("-17.440000"));
        a.setCapacityUnit(CapacityUnit.KG_EXACT);
        a.setAvailableKg(new BigDecimal("200.00"));
        a.setTotalKg(new BigDecimal("200.00"));
        a.setPricePerKg(new BigDecimal("20.00"));
        a.setCurrency("EUR");
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH, PaymentMethod.MOBILE_MONEY));
        return announcementRepository.saveAndFlush(a);
    }

    private UUID bid(AnnouncementEntity trip, UserEntity sender, PaymentMethod method, BidStatus status) {
        BidEntity b = new BidEntity();
        b.setAnnouncementId(trip.getId());
        b.setSenderId(sender.getId());
        b.setWeightKg(new BigDecimal("5"));
        b.setDescription("Vêtements");
        b.setContentCategory("CLOTHING");
        b.setRecipientName("Aminata");
        b.setRecipientPhone("+221701234567");
        b.setCurrency("EUR");
        b.setPaymentMethod(method);
        b.setStatus(status);
        return bidRepository.saveAndFlush(b).getId();
    }

    /** Confirme un colis neuf par le vrai chemin du rail ; rend son id. */
    private UUID confirm(Rail rail, AnnouncementEntity trip, UserEntity traveler, UserEntity sender) {
        return switch (rail) {
            case CARD -> {
                UUID id = bid(trip, sender, PaymentMethod.STRIPE, BidStatus.PAYMENT_ESCROWED);
                bidService.acceptBid(id, traveler.getFirebaseUid());
                yield id;
            }
            case AUTOMATION -> {
                UUID id = bid(trip, sender, PaymentMethod.STRIPE, BidStatus.PAYMENT_ESCROWED);
                bidService.acceptBidBySystem(id, traveler.getId());
                yield id;
            }
            case CASH -> {
                WalletAccountEntity wallet = new WalletAccountEntity();
                wallet.setUserId(traveler.getId());
                wallet.setCurrency("EUR");
                wallet.setBalance(new BigDecimal("500"));
                walletAccountRepository.saveAndFlush(wallet);
                UUID id = bid(trip, sender, PaymentMethod.CASH, BidStatus.PENDING);
                cashCommissionService.acceptCashBid(id, traveler.getId(), CommissionSource.WALLET_FIRST);
                yield id;
            }
            case MOBILE_MONEY -> {
                UUID id = bid(trip, sender, PaymentMethod.MOBILE_MONEY, BidStatus.AWAITING_PAYMENT);
                // Ce que publie l'acceptation du voyageur, avant tout paiement.
                publish(new BidAcceptedEvent(id, sender.getId(), traveler.getId(), trip.getId(), true));
                assertThat(earned(sender)).as("mobile money non payé").isEmpty();
                assertThat(earned(traveler)).as("mobile money non payé").isEmpty();
                PaymentEntity p = new PaymentEntity();
                p.setBidId(id);
                p.setRail(PaymentRail.PAWAPAY);
                p.setAmount(new BigDecimal("112.00"));
                p.setCommissionAmount(new BigDecimal("12.00"));
                p.setCurrency("EUR");
                p.setStatus(PaymentStatus.PENDING);
                p.setLegacyDestinationCharge(false);
                mobileMoney.confirmEscrow(UUID.randomUUID(), paymentRepository.saveAndFlush(p).getId());
                yield id;
            }
            case NEGOTIATED -> negotiated(trip, traveler, sender);
        };
    }

    private UUID negotiated(AnnouncementEntity trip, UserEntity traveler, UserEntity sender) {
        UUID request = UUID.randomUUID();
        UUID thread = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO package_requests (id, sender_id, departure_city, arrival_city, desired_date,
                    weight_kg, parcel_size, content_category, transport_mode, status)
                VALUES (?, ?, 'Paris', 'Dakar', CURRENT_DATE + 10, 5, 'LARGE', 'CLOTHES', 'PLANE', 'OPEN')
                """, request, sender.getId());
        jdbc.update("""
                INSERT INTO negotiation_threads (id, package_request_id, traveler_id, traveler_travel_date,
                    traveler_available_kg, status, current_price_eur, created_at, updated_at)
                VALUES (?, ?, ?, CURRENT_DATE + 10, 200, 'OPEN', 100.0, now(), now())
                """, thread, request, traveler.getId());
        PackageRequestAcceptedEvent accepted = new PackageRequestAcceptedEvent(thread, request, sender.getId(),
                traveler.getId(), new BigDecimal("100.00"), trip.getId(), new BigDecimal("5"), "Vêtements",
                "CLOTHING", "pi_" + thread, "Awa", "+221771234567", LocalDateTime.now(ZoneOffset.UTC),
                "203.0.113.7", PaymentMethod.STRIPE, List.of(), null, null, null);
        publish(accepted);
        publish(accepted);
        return bidRepository.findByLinkedNegotiationThreadId(thread).orElseThrow().getId();
    }

    private UUID confirm(AnnouncementEntity trip, UserEntity traveler, UserEntity sender) {
        return confirm(Rail.CARD, trip, traveler, sender);
    }

    private void publish(Object event) {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> events.publishEvent(event));
    }

    /** Séries d'objectif de ce compte, la série normale exclue. */
    private List<WheelSeriesEntity> earned(UserEntity user) {
        return seriesRepository.findAll().stream()
                .filter(s -> s.getUserId().equals(user.getId()) && !s.isCooldown()).toList();
    }

    private WheelSeriesEntity only(UserEntity user) {
        assertThat(earned(user)).hasSize(1);
        return earned(user).get(0);
    }

    private void cancelStatus(UUID bidId) {
        jdbc.update("update bids set status = 'CANCELLED' where id = ?", bidId);
    }

    private WheelSpinResponse spin(UserEntity user) {
        return spins.spin(user.getFirebaseUid(), WheelKind.NORMAL, UUID.randomUUID());
    }

    private long revocations(UserEntity user) {
        return jdbc.queryForObject("select count(*) from audit_log where action = 'WHEEL_REWARD_REVOKED' "
                + "and actor_id = ?", Long.class, user.getId());
    }

    // ── Colis envoyé et premier colis du trajet ──────────────────────────────────

    @ParameterizedTest
    @EnumSource(Rail.class)
    @DisplayName("chaque rail : une série par personne, une fois le colis confirmé ; événements rejoués sans effet")
    void eachRailGivesOneSeries(Rail rail) {
        UserEntity sender = user();
        UserEntity traveler = user();
        AnnouncementEntity trip = trip(traveler);

        UUID bidId = confirm(rail, trip, traveler, sender);

        assertThat(only(sender)).satisfies(s -> {
            assertThat(s.getSource()).isEqualTo(WheelSeriesSource.PARCEL_SENT);
            assertThat(s.getReference()).isEqualTo(bidId.toString());
            assertThat(s.getAudience()).isEqualTo(WheelAudience.SENDER);
            assertThat(s.getWheel()).isEqualTo(WheelKind.NORMAL);
            assertThat(s.getChancesLeft()).isEqualTo(3);
        });
        assertThat(only(traveler)).satisfies(s -> {
            assertThat(s.getSource()).isEqualTo(WheelSeriesSource.TRIP_FIRST_PARCEL);
            assertThat(s.getReference()).isEqualTo(trip.getId() + ":" + bidId);
            assertThat(s.getAudience()).isEqualTo(WheelAudience.TRAVELER);
        });

        publish(new BidAcceptedEvent(bidId, sender.getId(), traveler.getId(), trip.getId()));
        publish(new MobileMoneyPaymentConfirmedEvent(bidId, sender.getId(), traveler.getId(), BigDecimal.TEN, "EUR"));
        assertThat(earned(sender)).hasSize(1);
        assertThat(earned(traveler)).hasSize(1);
    }

    @Test
    @DisplayName("deuxième colis du trajet : l'expéditeur gagne, le voyageur non ; un autre trajet compte")
    void secondParcelOfTheTrip() {
        UserEntity traveler = user();
        UserEntity second = user();
        AnnouncementEntity trip = trip(traveler);
        confirm(trip, traveler, user());
        confirm(trip, traveler, second);
        assertThat(earned(second)).hasSize(1);
        assertThat(earned(traveler)).hasSize(1);

        confirm(trip(traveler), traveler, second);
        assertThat(earned(second)).hasSize(2);
        assertThat(earned(traveler)).hasSize(2);
    }

    @RepeatedTest(3)
    @DisplayName("deux colis du même trajet confirmés en même temps : une seule série pour le trajet")
    void twoParcelsAtOnce() throws Exception {
        UserEntity traveler = user();
        UserEntity sender = user();
        AnnouncementEntity trip = trip(traveler);
        List<UUID> bids = List.of(bid(trip, sender, PaymentMethod.MOBILE_MONEY, BidStatus.ACCEPTED),
                bid(trip, sender, PaymentMethod.MOBILE_MONEY, BidStatus.ACCEPTED));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> calls = new ArrayList<>();
            for (UUID id : bids) {
                calls.add(pool.submit(() -> {
                    start.await();
                    publish(new MobileMoneyPaymentConfirmedEvent(id, sender.getId(), traveler.getId(),
                            BigDecimal.TEN, "EUR"));
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> call : calls) {
                call.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(earned(traveler)).hasSize(1);
        assertThat(earned(sender)).hasSize(2);
    }

    @Test
    @DisplayName("roue éteinte, objectif éteint, pays fermé ou mineur : rien, même une fois la roue ouverte ; "
            + "nombre de chances du réglage du moment")
    void nothingWhenClosed() {
        UserEntity sender = user();
        UserEntity traveler = user();
        AnnouncementEntity trip = trip(traveler);
        wheel(false);
        confirm(trip, traveler, sender);
        wheel(true);
        objectives(3, false);
        confirm(trip, traveler, sender);
        objectives(3, true);
        phone("+221771234567");
        confirm(trip, traveler, sender);
        phone("+33612345678");
        jdbc.update("update users set birth_date = current_date - 3650 where id in (?, ?)", sender.getId(),
                traveler.getId());
        confirm(trip, traveler, sender);
        assertThat(earned(sender)).isEmpty();
        assertThat(earned(traveler)).isEmpty();

        jdbc.update("update users set birth_date = '1990-01-01' where id in (?, ?)", sender.getId(), traveler.getId());
        objectives(5, true);
        confirm(trip, traveler, sender);
        assertThat(only(sender).getChancesTotal()).isEqualTo(5);
        assertThat(only(traveler).getChancesTotal()).isEqualTo(5);
    }

    @Test
    @DisplayName("expéditeur et voyageur sont le même compte : aucune chance")
    void selfDealing() {
        UserEntity both = user();
        AnnouncementEntity trip = trip(both);
        UUID bidId = bid(trip, both, PaymentMethod.CASH, BidStatus.ACCEPTED);
        publish(new BidAcceptedEvent(bidId, both.getId(), both.getId(), trip.getId()));
        assertThat(earned(both)).isEmpty();
    }

    @Test
    @DisplayName("roue en panne : l'acceptation passe quand même, l'autre personne garde ses chances")
    void wheelFailureNeverBlocks() {
        UserEntity sender = user();
        UserEntity traveler = user();
        // Firebase muet pour l'expéditeur : la roue répond 503, l'écouteur l'avale.
        when(firebaseContact.getContact(sender.getFirebaseUid())).thenReturn(FirebaseContactService.Contact.EMPTY);
        when(firebaseContact.readContactStrict(sender.getFirebaseUid())).thenReturn(Optional.empty());

        UUID bidId = confirm(trip(traveler), traveler, sender);

        assertThat(bidRepository.findById(bidId).orElseThrow().getStatus()).isEqualTo(BidStatus.ACCEPTED);
        assertThat(earned(sender)).isEmpty();
        assertThat(earned(traveler)).hasSize(1);
    }

    // ── Annulations ──────────────────────────────────────────────────────────────

    /** Les événements de {@code PromoReleaseListener}. */
    enum Ending {
        BID_REJECTED, TRIP_CANCELLED, EXPIRED_ON_DEPARTURE, MM_PAYMENT_EXPIRED, TRAVELER_NO_SHOW, HANDOVER_EXPIRED,
        SENDER_NO_SHOW, PARCEL_REFUSED, ADMIN_REFUND, ADMIN_REFUND_THREAD, PAYMENT_ABANDONED, BEFORE_PAYMENT
    }

    /** L'écouteur est appelé directement : publiés, ces événements lanceraient aussi les vrais remboursements. */
    private void end(Ending ending, UUID bid, UUID trip, UUID sender, UUID traveler) {
        switch (ending) {
            case BID_REJECTED -> cancellations.onBidRejected(new BidRejectedEvent(bid, sender, "refus"));
            case TRIP_CANCELLED -> cancellations.onTripCancelled(
                    new TripCancelledEvent(trip, traveler, List.of(sender), "annulé", List.of(bid)));
            case EXPIRED_ON_DEPARTURE -> cancellations.onBidExpiredOnDeparture(
                    new BidExpiredOnDepartureEvent(bid, sender, trip, traveler));
            case MM_PAYMENT_EXPIRED -> cancellations.onMobileMoneyPaymentExpired(
                    new MobileMoneyPaymentExpiredEvent(bid, sender, traveler));
            case TRAVELER_NO_SHOW -> cancellations.onTravelerNoShow(new VoyageurNoShowEvent(bid, traveler, sender, 1));
            case HANDOVER_EXPIRED -> cancellations.onHandoverExpired(
                    new HandoverExpiredEvent(bid, trip, sender, traveler, true));
            case SENDER_NO_SHOW -> cancellations.onCancellationConfirmed(
                    new CancellationConfirmedEvent(bid, UUID.randomUUID(), CancellationReason.SENDER_NO_SHOW));
            case PARCEL_REFUSED -> cancellations.onParcelRefused(new ParcelRefusedEvent(bid, traveler, sender, "refus"));
            case ADMIN_REFUND -> cancellations.onAdminPaymentRefunded(
                    new AdminPaymentRefundedEvent(UUID.randomUUID(), bid, null, null));
            case ADMIN_REFUND_THREAD -> cancellations.onAdminPaymentRefunded(
                    new AdminPaymentRefundedEvent(UUID.randomUUID(), null, jdbc.queryForObject(
                            "select linked_negotiation_thread_id from bids where id = ?", UUID.class, bid), null));
            case PAYMENT_ABANDONED -> cancellations.onBidAwaitingPaymentAbandoned(
                    new BidAwaitingPaymentAbandonedEvent(bid, sender));
            case BEFORE_PAYMENT -> {
                BidCancelledBeforePaymentEvent event = mock(BidCancelledBeforePaymentEvent.class);
                when(event.bidId()).thenReturn(bid);
                cancellations.onBidCancelledBeforePayment(event);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Ending.class)
    @DisplayName("chaque fin sans livraison annule les chances non jouées des deux personnes (no-show du voyageur en "
            + "espèces compris)")
    void eachEndingCancelsUnplayedChances(Ending ending) {
        UserEntity sender = user();
        UserEntity traveler = user();
        AnnouncementEntity trip = trip(traveler);
        Rail rail = ending == Ending.ADMIN_REFUND_THREAD ? Rail.NEGOTIATED
                : ending == Ending.TRAVELER_NO_SHOW ? Rail.CASH : Rail.CARD;
        UUID bidId = confirm(rail, trip, traveler, sender);
        spin(sender);

        end(ending, bidId, trip.getId(), sender.getId(), traveler.getId());

        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
        assertThat(only(sender).getChancesLeft()).isEqualTo(2);
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
    }

    @Test
    @DisplayName("événement d'annulation publié : chances annulées après commit, pas pour un autre motif ni si la "
            + "transaction échoue ; acceptation rejouée ensuite : rien")
    void publishedCancellation() {
        UserEntity sender = user();
        UserEntity traveler = user();
        AnnouncementEntity trip = trip(traveler);
        UUID bidId = confirm(Rail.CASH, trip, traveler, sender);

        cancellations.onCancellationConfirmed(
                new CancellationConfirmedEvent(bidId, UUID.randomUUID(), CancellationReason.OTHER));
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            events.publishEvent(new BidRejectedEvent(bidId, sender.getId(), "CANCELLED_BY_SENDER"));
            tx.setRollbackOnly();
        });
        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);

        cancelStatus(bidId);
        publish(new BidRejectedEvent(bidId, sender.getId(), "CANCELLED_BY_SENDER"));

        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
        publish(new BidAcceptedEvent(bidId, sender.getId(), traveler.getId(), trip.getId()));
        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
        assertThat(earned(traveler)).hasSize(1);
    }

    @Test
    @DisplayName("code gagné et jamais utilisé : désactivé, audité une fois, absent des récompenses à utiliser ; "
            + "le trajet peut être regagné par le colis accepté suivant")
    void unusedCodeIsRevoked() {
        UserEntity sender = user(KycStatus.PENDING, "Diallo");
        UserEntity traveler = user(KycStatus.PENDING, "Diallo");
        AnnouncementEntity trip = trip(traveler);
        UUID bidId = confirm(trip, traveler, sender);
        roll = WIN;
        String senderCode = spin(sender).reward().code();
        String travelerCode = spin(traveler).reward().code();
        assertThat(states.mine(sender.getFirebaseUid()).rewardsToUse()).isEqualTo(1);

        cancelStatus(bidId);
        for (int i = 0; i < 2; i++) {
            end(Ending.BID_REJECTED, bidId, trip.getId(), sender.getId(), traveler.getId());
        }

        for (String code : List.of(senderCode, travelerCode)) {
            assertThat(promoCodeRepository.findByCode(code).orElseThrow().getStatus())
                    .isEqualTo(PromoCodeStatus.DISABLED);
        }
        assertThat(revocations(sender)).isEqualTo(1);
        assertThat(revocations(traveler)).isEqualTo(1);
        assertThat(states.mine(sender.getFirebaseUid()).rewardsToUse()).isZero();
        assertThat(rewards.list(sender.getFirebaseUid(), MyRewardResponse.Status.TO_USE, 0, 20).content()).isEmpty();

        UUID next = confirm(trip, traveler, user());
        assertThat(earned(traveler)).hasSize(2).filteredOn(s -> s.getStatus() == WheelSeriesStatus.ACTIVE)
                .singleElement().satisfies(s -> assertThat(s.getReference()).isEqualTo(trip.getId() + ":" + next));
    }

    @Test
    @DisplayName("code déjà utilisé : intact, non audité ; le trajet a eu ses chances, le colis suivant n'en redonne pas")
    void usedCodeIsUntouched() {
        UserEntity traveler = user(KycStatus.PENDING, "Diallo");
        UserEntity sender = user();
        AnnouncementEntity trip = trip(traveler);
        UUID bidId = confirm(trip, traveler, sender);
        roll = WIN;
        String code = spin(traveler).reward().code();
        promoService.redeem(code, traveler.getId(), UUID.randomUUID(), new BigDecimal("0.02"));

        end(Ending.PARCEL_REFUSED, bidId, trip.getId(), sender.getId(), traveler.getId());

        assertThat(promoCodeRepository.findByCode(code).orElseThrow().getStatus()).isEqualTo(PromoCodeStatus.ACTIVE);
        assertThat(revocations(traveler)).isZero();
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.WON);
        confirm(trip, traveler, user());
        assertThat(earned(traveler)).hasSize(1);
    }

    @Test
    @DisplayName("annuler le deuxième colis ne touche pas aux chances du trajet, même roue éteinte depuis")
    void cancellingAnotherParcel() {
        UserEntity traveler = user();
        UserEntity second = user();
        AnnouncementEntity trip = trip(traveler);
        confirm(trip, traveler, user());
        UUID bidId = confirm(trip, traveler, second);
        wheel(false);

        end(Ending.BID_REJECTED, bidId, trip.getId(), second.getId(), traveler.getId());

        assertThat(only(second).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);
    }

    // ── Compte complété, moyen de paiement ───────────────────────────────────────

    @Test
    @DisplayName("compte complet : donné à la première lecture roue ouverte, une seule fois ; incomplet : jamais")
    void accountCompleted() {
        UserEntity user = user();
        wheel(false);
        states.mine(user.getFirebaseUid());
        assertThat(earned(user)).isEmpty();

        wheel(true);
        WheelStateResponse first = states.mine(user.getFirebaseUid()).normal();
        states.mine(user.getFirebaseUid());

        assertThat(only(user).getSource()).isEqualTo(WheelSeriesSource.ACCOUNT_COMPLETED);
        assertThat(first.seriesSource()).isEqualTo(WheelSeriesSource.ACCOUNT_COMPLETED);
        assertThat(first.objectives()).filteredOn(o -> o.type() == ObjectiveType.ACCOUNT_COMPLETED)
                .singleElement().satisfies(o -> assertThat(o.done()).isTrue());

        for (UserEntity incomplete : List.of(user(KycStatus.PENDING, "Diallo"), user(KycStatus.VERIFIED, " "))) {
            states.mine(incomplete.getFirebaseUid());
            assertThat(earned(incomplete)).isEmpty();
        }
    }

    @Test
    @DisplayName("moyen de paiement : objectif éteint, rien ; actif, une chance, une seule fois quel que soit le moyen")
    void paymentMethodAdded() {
        UserEntity user = user();
        objectives(3, false);
        publish(new PaymentMethodAddedEvent(user.getId()));
        assertThat(earned(user)).isEmpty();

        objectives(3, true);
        publish(new PaymentMethodAddedEvent(user.getId()));
        publish(new PaymentMethodAddedEvent(user.getId()));
        publish(new StripeOnboardingCompletedEvent(user.getId()));

        assertThat(only(user)).satisfies(s -> {
            assertThat(s.getSource()).isEqualTo(WheelSeriesSource.PAYMENT_METHOD_ADDED);
            assertThat(s.getChancesTotal()).isEqualTo(1);
        });
    }
}

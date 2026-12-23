package com.yadony.api.payments.cash;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.CommissionRateResolver;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.events.BidAcceptedEvent;
import com.yadony.api.payments.cash.dto.AcceptBidResponse;
import com.yadony.api.payments.cash.dto.AcceptanceStatusDto;
import com.yadony.api.payments.cash.dto.CommissionMethodResponse;
import com.yadony.api.payments.cash.dto.ConfirmAcceptanceResponse;
import com.yadony.api.payments.cash.dto.SetupCommissionMethodResponse;
import com.yadony.api.payments.cash.event.CommissionMethodDetachedEvent;
import com.yadony.api.payments.cash.exception.CommissionMethodMissingException;
import com.stripe.exception.CardException;
import com.stripe.exception.StripeException;
import com.stripe.model.Customer;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.model.SetupIntent;
import com.stripe.net.RequestOptions;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.PaymentIntentCreateParams;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.SetupIntentCreateParams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@ExtendWith(MockitoExtension.class)
class CashCommissionServiceTest {

    /**
     * Coordonnées de test servies par Firebase — elles ne sont plus stockées en base
     * (cf. {@link com.yadony.api.auth.FirebaseContactService}).
     */
    private static com.yadony.api.auth.FirebaseContactService stubbedContacts() {
        var svc = org.mockito.Mockito.mock(com.yadony.api.auth.FirebaseContactService.class);
        org.mockito.Mockito.lenient()
                .when(svc.getContact(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new com.yadony.api.auth.FirebaseContactService.Contact(
                        "+33600000000", "test@yadony.app"));
        return svc;
    }


    @Mock private UserRepository userRepo;
    @Mock private BidRepository bidRepo;
    @Mock private AnnouncementRepository announcementRepo;
    @Mock private ApplicationEventPublisher events;
    @Mock private com.yadony.api.payments.wallet.WalletService walletService;
    @Mock private com.yadony.api.payments.wallet.WalletTransactionRepository walletTransactionRepository;
    @Mock private com.yadony.api.common.AuditService auditService;
    @Mock private CommissionRateResolver commissionRateResolver;
    @Mock private com.yadony.api.requests.repository.NegotiationThreadRepository negotiationThreadRepository;
    @Mock private com.yadony.api.matching.BidGridItemRepository bidGridItemRepository;
    @Mock private com.yadony.api.voucher.CommissionVoucherService voucherService;
    @Mock private com.yadony.api.payments.currency.ActiveCurrencyResolver activeCurrencyResolver;
    @Mock private com.yadony.api.payments.currency.ExchangeRateService exchangeRateService;
    @Mock private com.yadony.api.promo.PromoService promoService;
    @Mock private com.yadony.api.matching.PayoutTriggerPolicy payoutTriggerPolicy;

    private final CommissionProperties props =
            new CommissionProperties(new BigDecimal("0.12"), new BigDecimal("1.00"), 24);

    private CashCommissionService service;

    @BeforeEach
    void setUp() {
        stubBidParties();
        lenient().when(commissionRateResolver.resolve(any(), any())).thenReturn(new BigDecimal("0.12"));
        lenient().when(commissionRateResolver.resolve(any(), any(), any(), any(), any()))
                .thenReturn(new BigDecimal("0.12"));
        lenient().when(commissionRateResolver.resolve(any())).thenReturn(new BigDecimal("0.12"));
        lenient().when(bidGridItemRepository.findByBidId(any())).thenReturn(java.util.List.of());
        // Devise active par défaut = EUR, comme la devise par défaut d'un bid non
        // modifié explicitement (BidEntity.currency) : les tests existants qui ne
        // touchent pas à la devise restent donc sur le chemin "même devise, pas de
        // conversion" sans avoir à re-mocker ce resolver un par un.
        lenient().when(activeCurrencyResolver.resolve(any())).thenReturn("EUR");
        FixedRateConversions.stubRoundedConversion(exchangeRateService);
        service = new CashCommissionService(props, userRepo, bidRepo, announcementRepo, events,
                walletService, walletTransactionRepository, auditService, commissionRateResolver,
                negotiationThreadRepository, new StripeCashGatewayImpl(), bidGridItemRepository,
                stubbedContacts(), voucherService, activeCurrencyResolver,
                new WalletCommissionCollector(walletService, exchangeRateService, org.mockito.Mockito.mock(com.yadony.api.payments.currency.ExchangeRateFreshness.class)), TestMessages.resolver(),
                promoService, payoutTriggerPolicy);
        service.setClock(Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void clearRequest() {
        TestMessages.clearRequest();
    }

    // --- helpers ---

    private UserEntity userWithCard(String brand, String last4, int expMonth, int expYear) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
        u.setStripeCustomerId("cus_test");
        u.setCommissionPaymentMethodId("pm_test");
        u.setCommissionCardBrand(brand);
        u.setCommissionCardLast4(last4);
        u.setCommissionCardExpMonth(expMonth);
        u.setCommissionCardExpYear(expYear);
        return u;
    }

    private BidEntity bidForTraveler(UUID travelerId) {
        BidEntity b = new BidEntity();
        ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
        b.setWeightKg(new BigDecimal("5"));
        b.setAnnouncementId(UUID.randomUUID());
        b.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
        return b;
    }

    private AnnouncementEntity announcementWithPrice(UUID id, BigDecimal pricePerKg) {
        AnnouncementEntity a = new AnnouncementEntity();
        ReflectionTestUtils.setField(a, "id", id);
        a.setPricePerKg(pricePerKg);
        a.setAvailableKg(new BigDecimal("20"));
        return a;
    }

    // ===================== computeCommission =====================

    @Nested
    class ComputeCommission {

        @Test
        void usesRateAbovePlancher() {
            assertThat(service.computeCommission(new BigDecimal("100")))
                    .isEqualByComparingTo(new BigDecimal("12.00"));
        }

        @Test
        void appliesPlancherForSmallValue() {
            assertThat(service.computeCommission(new BigDecimal("5")))
                    .isEqualByComparingTo(new BigDecimal("1.00"));
        }

        @Test
        void roundsHalfUp() {
            // 12% of 9.00 = 1.08
            assertThat(service.computeCommission(new BigDecimal("9.00")))
                    .isEqualByComparingTo(new BigDecimal("1.08"));
        }

        @Test
        void plancherAppliesToSubUnitValues() {
            // 12% of 8.34 = 1.0008 → rounded to 1.00, plancher kicks in
            assertThat(service.computeCommission(new BigDecimal("8.34")))
                    .isEqualByComparingTo(new BigDecimal("1.00"));
        }

        /**
         * Le plancher est un barème que la plateforme fixe en euros : sur un trajet en
         * francs CFA il vaut environ 656 F CFA, pas 1 F CFA. Avant ce correctif, un bid
         * de 500 F CFA (60 F CFA de commission au taux) ne heurtait jamais le plancher.
         */
        @Test
        void computeCommission_inXof_scalesThePlancherToTheCurrency() {
            assertThat(service.computeCommission(new BigDecimal("500"), new BigDecimal("0.12"),
                    com.yadony.api.payments.currency.SupportedCurrency.XOF))
                    .isEqualByComparingTo("656");
        }

        @Test
        void computeCommission_inXof_hasNoMinorUnit() {
            // 100 000 × 12 % = 12 000 ; 6 837 × 12 % = 820,44 → 820 (XOF sans centimes)
            assertThat(service.computeCommission(new BigDecimal("100000"), new BigDecimal("0.12"),
                    com.yadony.api.payments.currency.SupportedCurrency.XOF))
                    .isEqualByComparingTo("12000");
            BigDecimal rounded = service.computeCommission(new BigDecimal("6837"), new BigDecimal("0.12"),
                    com.yadony.api.payments.currency.SupportedCurrency.XOF);
            assertThat(rounded).isEqualByComparingTo("820");
            assertThat(rounded.scale()).isZero();
        }

        @Test
        void computeCommission_inEur_keepsTheCentimePlancher() {
            assertThat(service.computeCommission(new BigDecimal("5"), new BigDecimal("0.12"),
                    com.yadony.api.payments.currency.SupportedCurrency.EUR))
                    .isEqualByComparingTo("1.00");
        }

        @Test
        void computeBidCommission_onXofAnnouncement_appliesTheScaledPlancher() {
            UUID travelerId = UUID.randomUUID();
            BidEntity bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setSenderId(UUID.randomUUID());
            bid.setWeightKg(new BigDecimal("1"));
            bid.setCurrency("XOF");
            AnnouncementEntity ann = new AnnouncementEntity();
            ReflectionTestUtils.setField(ann, "id", UUID.randomUUID());
            ann.setTravelerId(travelerId);
            ann.setCurrency("XOF");
            ann.setPricePerKg(new BigDecimal("500"));

            // 1 kg × 500 = 500 F CFA → 60 F CFA au taux, sous le plancher de 656 F CFA.
            BigDecimal commission = service.computeBidCommission(bid, ann);

            assertThat(commission).isEqualByComparingTo("656");
            assertThat(commission.scale()).isZero();
        }

        @Test
        void computeBidCommission_onNegotiatedXofBid_hasNoMinorUnit() {
            BidEntity bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setSenderId(UUID.randomUUID());
            bid.setWeightKg(new BigDecimal("10"));
            bid.setCurrency("XOF");
            bid.setNegotiatedGrossEur(new BigDecimal("30000"));
            bid.setNegotiatedNetEur(new BigDecimal("28500"));
            bid.setCommissionRate(new BigDecimal("0.05"));
            AnnouncementEntity ann = new AnnouncementEntity();
            ReflectionTestUtils.setField(ann, "id", UUID.randomUUID());
            ann.setTravelerId(UUID.randomUUID());
            ann.setCurrency("XOF");
            ann.setPricePerKg(new BigDecimal("5000"));

            BigDecimal commission = service.computeBidCommission(bid, ann);

            assertThat(commission).isEqualByComparingTo("1500");
            assertThat(commission.scale()).isZero();
        }

        @Test
        void computeBidCommission_appliesUserOverride_andSnapshotsRateOnBid() {
            UUID travelerId = UUID.randomUUID();
            UUID senderId = UUID.randomUUID();
            // Override 8 % pour ce couple (écrase le stub générique 12 % du setUp).
            when(commissionRateResolver.resolve(eq(travelerId), eq(senderId), isNull(), isNull(), any())).thenReturn(new BigDecimal("0.08"));

            BidEntity bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setSenderId(senderId);
            bid.setWeightKg(new BigDecimal("10"));
            AnnouncementEntity ann = new AnnouncementEntity();
            ReflectionTestUtils.setField(ann, "id", UUID.randomUUID());
            ann.setTravelerId(travelerId);
            ann.setPricePerKg(new BigDecimal("20"));

            // cashAmount = 10 × 20 = 200 → 200 × 8 % = 16,00 (au lieu de 24,00 au taux global)
            BigDecimal commission = service.computeBidCommission(bid, ann);

            assertThat(commission).isEqualByComparingTo("16.00");
            assertThat(bid.getCommissionRate()).isEqualByComparingTo("0.08");
        }

        /**
         * Sur un bid issu d'une négociation de prix, le barème de l'annonce (prix/kg,
         * grille) n'a plus aucun rapport avec ce que les deux parties ont convenu :
         * c'est {@code negotiatedNetEur} qui fait foi, et le taux figé à l'ouverture
         * du fil qui s'applique — le même raisonnement que
         * {@code settleNegotiationCommission} pour les fils de demande d'envoi.
         */
        @Test
        void computeBidCommission_onNegotiatedBid_usesAgreedNetAndFrozenRate() {
            UUID travelerId = UUID.randomUUID();
            UUID senderId = UUID.randomUUID();

            BidEntity bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setSenderId(senderId);
            bid.setWeightKg(new BigDecimal("10"));
            bid.setNegotiatedNetEur(new BigDecimal("42.86"));
            bid.setNegotiatedGrossEur(new BigDecimal("45.00"));
            bid.setCommissionRate(new BigDecimal("0.05"));
            AnnouncementEntity ann = new AnnouncementEntity();
            ReflectionTestUtils.setField(ann, "id", UUID.randomUUID());
            ann.setTravelerId(travelerId);
            ann.setPricePerKg(new BigDecimal("20"));

            // Barème : 10 × 20 = 200 → 24,00 au taux global. Accord : 42,86 × 5 % = 2,14.
            BigDecimal commission = service.computeBidCommission(bid, ann);

            assertThat(commission).isEqualByComparingTo("2.14");
            assertThat(bid.getCommissionRate()).isEqualByComparingTo("0.05");
            verifyNoInteractions(commissionRateResolver);
        }

        /**
         * Le voyageur doit garder son net AU CENTIME.
         *
         * <p>En espèces l'expéditeur remet le brut en main propre : la plateforme ne
         * peut prélever que la différence exacte brut − net. Un {@code net × taux}
         * recalculé rompt l'invariant dès que l'arrondi du net s'écarte, soit ~4,8 %
         * des montants — dont 40,00 € pile. Le fil affichait alors 1,90 € et le
         * prélèvement en réclamait 1,91 €, un centime pris au voyageur.
         *
         * <p>Le cas de 45,00 € du test précédent ne pouvait pas le montrer : les deux
         * formules y tombent sur le même centime.
         */
        @Test
        void computeBidCommission_onNegotiatedBid_isTheExactGrossMinusNet() {
            BidEntity bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setSenderId(UUID.randomUUID());
            bid.setWeightKg(new BigDecimal("10"));
            bid.setNegotiatedGrossEur(new BigDecimal("40.00"));
            bid.setNegotiatedNetEur(new BigDecimal("38.10"));
            bid.setCommissionRate(new BigDecimal("0.05"));
            AnnouncementEntity ann = new AnnouncementEntity();
            ReflectionTestUtils.setField(ann, "id", UUID.randomUUID());
            ann.setTravelerId(UUID.randomUUID());
            ann.setPricePerKg(new BigDecimal("20"));

            BigDecimal commission = service.computeBidCommission(bid, ann);

            // 38,10 × 5 % arrondi donnerait 1,91 : ce test échoue sur l'ancien calcul.
            assertThat(commission).isEqualByComparingTo("1.90");
            assertThat(bid.getNegotiatedNetEur().add(commission))
                    .describedAs("net + commission doit redonner le brut marchandé")
                    .isEqualByComparingTo(bid.getNegotiatedGrossEur());
            verifyNoInteractions(commissionRateResolver);
        }
    }

    // ===================== setupCommissionMethod =====================

    @Nested
    class SetupCommissionMethod {

        @Test
        void createsSetupIntentForExistingCustomer() throws StripeException {
            UUID userId = UUID.randomUUID();
            UserEntity user = new UserEntity();
            ReflectionTestUtils.setField(user, "id", userId);
            user.setStripeCustomerId("cus_existing");
            when(userRepo.findById(userId)).thenReturn(Optional.of(user));

            SetupIntent mockIntent = new SetupIntent();
            mockIntent.setClientSecret("seti_secret");

            try (MockedStatic<SetupIntent> si = mockStatic(SetupIntent.class)) {
                si.when(() -> SetupIntent.create(any(SetupIntentCreateParams.class))).thenReturn(mockIntent);

                SetupCommissionMethodResponse resp = service.setupCommissionMethod(userId);
                assertThat(resp.clientSecret()).isEqualTo("seti_secret");

                ArgumentCaptor<SetupIntentCreateParams> captor = ArgumentCaptor.forClass(SetupIntentCreateParams.class);
                si.verify(() -> SetupIntent.create(captor.capture()));
                assertThat(captor.getValue().getCustomer()).isEqualTo("cus_existing");
                assertThat(captor.getValue().getUsage()).isEqualTo(SetupIntentCreateParams.Usage.OFF_SESSION);
            }
        }

        @Test
        void createsStripeCustomerIfMissing() throws StripeException {
            UUID userId = UUID.randomUUID();
            UserEntity user = new UserEntity();
            ReflectionTestUtils.setField(user, "id", userId);
            when(userRepo.findById(userId)).thenReturn(Optional.of(user));

            Customer mockCustomer = new Customer();
            mockCustomer.setId("cus_new");
            SetupIntent mockIntent = new SetupIntent();
            mockIntent.setClientSecret("seti_new");

            try (MockedStatic<Customer> c = mockStatic(Customer.class);
                 MockedStatic<SetupIntent> si = mockStatic(SetupIntent.class)) {
                c.when(() -> Customer.create(any(CustomerCreateParams.class))).thenReturn(mockCustomer);
                si.when(() -> SetupIntent.create(any(SetupIntentCreateParams.class))).thenReturn(mockIntent);

                service.setupCommissionMethod(userId);

                assertThat(user.getStripeCustomerId()).isEqualTo("cus_new");
                verify(userRepo, atLeastOnce()).save(user);
            }
        }
    }

    // ===================== getCommissionMethod =====================

    @Nested
    class GetCommissionMethod {

        @Test
        void returnsNullWhenNotConfigured() {
            UUID userId = UUID.randomUUID();
            UserEntity user = new UserEntity();
            ReflectionTestUtils.setField(user, "id", userId);
            when(userRepo.findById(userId)).thenReturn(Optional.of(user));
            assertThat(service.getCommissionMethod(userId)).isNull();
        }

        @Test
        void returnsValidStatusForFutureExpiry() {
            UUID userId = UUID.randomUUID();
            // Clock fixed to 2026-06, card expires 2028-12
            UserEntity user = userWithCard("visa", "4242", 12, 2028);
            when(userRepo.findById(userId)).thenReturn(Optional.of(user));

            CommissionMethodResponse resp = service.getCommissionMethod(userId);
            assertThat(resp.expirationStatus()).isEqualTo(ExpirationStatus.VALID);
        }

        @Test
        void returnsExpiresSoonWhenWithinOneMonth() {
            UUID userId = UUID.randomUUID();
            // Clock fixed to 2026-06-01, card expires 2026-07 (1 month away)
            UserEntity user = userWithCard("visa", "4242", 7, 2026);
            when(userRepo.findById(userId)).thenReturn(Optional.of(user));

            CommissionMethodResponse resp = service.getCommissionMethod(userId);
            assertThat(resp.expirationStatus()).isEqualTo(ExpirationStatus.EXPIRES_SOON);
        }

        @Test
        void returnsExpiredWhenPastMonth() {
            UUID userId = UUID.randomUUID();
            // Clock fixed to 2026-06-01, card expired 2026-05
            UserEntity user = userWithCard("visa", "4242", 5, 2026);
            when(userRepo.findById(userId)).thenReturn(Optional.of(user));

            CommissionMethodResponse resp = service.getCommissionMethod(userId);
            assertThat(resp.expirationStatus()).isEqualTo(ExpirationStatus.EXPIRED);
        }
    }

    // ===================== detachCommissionMethod =====================

    @Nested
    class DetachCommissionMethod {

        @Test
        void detachesAndClearsUserColumns() throws StripeException {
            UUID userId = UUID.randomUUID();
            UserEntity user = userWithCard("visa", "4242", 12, 2028);
            user.setCommissionPaymentMethodId("pm_abc");
            when(userRepo.findById(userId)).thenReturn(Optional.of(user));

            com.stripe.model.PaymentMethod mockPm = mock(com.stripe.model.PaymentMethod.class);
            when(mockPm.detach()).thenReturn(mockPm);

            try (MockedStatic<com.stripe.model.PaymentMethod> pm = mockStatic(com.stripe.model.PaymentMethod.class)) {
                pm.when(() -> com.stripe.model.PaymentMethod.retrieve("pm_abc")).thenReturn(mockPm);

                service.detachCommissionMethod(userId);

                assertThat(user.getCommissionPaymentMethodId()).isNull();
                assertThat(user.getCommissionCardBrand()).isNull();
                assertThat(user.getCommissionCardLast4()).isNull();
                verify(userRepo).save(user);
                verify(events).publishEvent(any(CommissionMethodDetachedEvent.class));
            }
        }

        @Test
        void isIdempotentWhenNoMethodRegistered() {
            UUID userId = UUID.randomUUID();
            UserEntity user = new UserEntity();
            ReflectionTestUtils.setField(user, "id", userId);
            when(userRepo.findById(userId)).thenReturn(Optional.of(user));

            service.detachCommissionMethod(userId);
            verifyNoInteractions(events);
        }
    }

    // ===================== chargeCommission =====================

    @Nested
    class ChargeCommission {

        private UUID travelerId;
        private UserEntity traveler;
        private BidEntity bid;

        @BeforeEach
        void setup() {
            travelerId = UUID.randomUUID();
            traveler = userWithCard("visa", "4242", 12, 2028);
            ReflectionTestUtils.setField(traveler, "id", travelerId);
            bid = bidForTraveler(travelerId);
            lenient().when(userRepo.findById(travelerId)).thenReturn(Optional.of(traveler));
            AnnouncementEntity ann = announcementWithPrice(bid.getAnnouncementId(), new BigDecimal("20.00"));
            lenient().when(announcementRepo.findById(bid.getAnnouncementId())).thenReturn(Optional.of(ann));
        }

        @Test
        void commissionIsComputedFromWeightTimesPrice() throws StripeException {
            // 5 kg × 20 €/kg = 100 € → 12 % = 12.00 € = 1 200 centimes
            ArgumentCaptor<PaymentIntentCreateParams> captor =
                    ArgumentCaptor.forClass(PaymentIntentCreateParams.class);
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_amount_test");
            mockPi.setStatus("succeeded");
            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(captor.capture(), any(RequestOptions.class)))
                        .thenReturn(mockPi);
                service.chargeCommission(bid, travelerId);
                assertThat(captor.getValue().getAmount()).isEqualTo(1200L);
            }
        }

        @Test
        void xofBidChargesInXofWithoutMinorUnitInflation() throws StripeException {
            // Régression : la commission était envoyée en "eur" avec un ×100 fixe.
            // XOF n'a pas de sous-unité → 5 kg × 20 000 = 100 000, 12 % = 12 000 XOF,
            // soit 12 000 unités mineures (et non 1 200 000).
            bid.setCurrency("XOF");
            AnnouncementEntity xofAnnouncement =
                    announcementWithPrice(bid.getAnnouncementId(), new BigDecimal("20000"));
            xofAnnouncement.setCurrency("XOF");
            when(announcementRepo.findById(bid.getAnnouncementId()))
                    .thenReturn(Optional.of(xofAnnouncement));

            ArgumentCaptor<PaymentIntentCreateParams> captor =
                    ArgumentCaptor.forClass(PaymentIntentCreateParams.class);
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_xof");
            mockPi.setStatus("succeeded");
            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(captor.capture(), any(RequestOptions.class)))
                        .thenReturn(mockPi);

                service.chargeCommission(bid, travelerId);

                assertThat(captor.getValue().getCurrency()).isEqualTo("xof");
                assertThat(captor.getValue().getAmount()).isEqualTo(12000L);
                assertThat(bid.getCashCommissionChargedAmount()).isEqualByComparingTo("12000");
            }
        }

        @Test
        void successPathReturnsAccepted() throws StripeException {
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_test");
            mockPi.setStatus("succeeded");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(mockPi);

                AcceptBidResponse resp = service.chargeCommission(bid, travelerId);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
                assertThat(bid.getCommissionPaymentIntentId()).isEqualTo("pi_test");
                // V348 : montant réellement prélevé (5 kg × 20 € × 12 %).
                assertThat(bid.getCashCommissionChargedAmount()).isEqualByComparingTo("12.00");
                verify(bidRepo).save(bid);
            }
        }

        @Test
        void requiresActionReturns3dsResponse() throws StripeException {
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_3ds");
            mockPi.setStatus("requires_action");
            mockPi.setClientSecret("pi_3ds_secret");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class))).thenReturn(mockPi);

                AcceptBidResponse resp = service.chargeCommission(bid, travelerId);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.REQUIRES_3DS);
                assertThat(resp.clientSecret()).isEqualTo("pi_3ds_secret");
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REQUIRES_3DS);
                assertThat(bid.getCashCommissionChargedAmount()).as("montant de la PaymentIntent, acquis à la 3DS")
                        .isEqualByComparingTo("12.00");
            }
        }

        @Test
        void cardDeclinedReturnsFailed() throws StripeException {
            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenThrow(new CardException("declined", null, null, "card_declined", null, null, null, null));

                AcceptBidResponse resp = service.chargeCommission(bid, travelerId);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.FAILED);
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.FAILED);
            }
        }

        @Test
        void throwsWhenNoCommissionMethod() {
            traveler.setCommissionPaymentMethodId(null);
            assertThatThrownBy(() -> service.chargeCommission(bid, travelerId))
                    .isInstanceOf(CommissionMethodMissingException.class);
        }

        @Test
        void isIdempotentWhenAlreadyCharged() {
            bid.setCommissionStatus(CommissionStatus.CHARGED);

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                AcceptBidResponse resp = service.chargeCommission(bid, travelerId);
                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
                pi.verifyNoInteractions();
            }
        }

        @Test
        void successPathSetsCommissionChargedViaCard() throws StripeException {
            // FIX #2 : un débit carte réussi doit marquer commissionChargedVia=CARD
            // pour que le routage des remboursements (Stripe Refund) soit correct.
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_via");
            mockPi.setStatus("succeeded");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(mockPi);

                service.chargeCommission(bid, travelerId);

                assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.CARD);
            }
        }

        @Test
        void expiredCardReturnsFailedWithRetryCountIncrement() throws StripeException {
            // Couvre la branche de message "expired_card" + l'incrément du compteur de retry.
            int before = bid.getCommissionRetryCount();
            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenThrow(new CardException("expired", null, "expired_card", null, null, null, null, null));

                AcceptBidResponse resp = service.chargeCommission(bid, travelerId);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.FAILED);
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.FAILED);
                assertThat(bid.getCommissionRetryCount()).isEqualTo(before + 1);
            }
        }

        @Test
        void expiredCard_englishRequest_returnsEnglishMessage() throws StripeException {
            TestMessages.requestWithAcceptLanguage("en");
            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenThrow(new CardException("expired", null, "expired_card", null, null, null, null, null));

                AcceptBidResponse resp = service.chargeCommission(bid, travelerId);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.FAILED);
                assertThat(resp.error()).isEqualTo("Your service fee card has expired.");
            }
        }
    }

    // ===================== confirmCommissionAcceptance =====================

    @Nested
    class ConfirmCommissionAcceptance {

        private BidEntity bid;
        private AnnouncementEntity announcement;
        private UUID announcementId;
        private UUID travelerId;

        @BeforeEach
        void setup() {
            announcementId = UUID.randomUUID();
            travelerId = UUID.randomUUID();

            bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setCommissionStatus(CommissionStatus.REQUIRES_3DS);
            bid.setCommissionPaymentIntentId("pi_xyz");
            bid.setAnnouncementId(announcementId);
            bid.setSenderId(UUID.randomUUID());
            bid.setWeightKg(new java.math.BigDecimal("5"));
            when(bidRepo.findById(bid.getId())).thenReturn(Optional.of(bid));

            announcement = new AnnouncementEntity();
            ReflectionTestUtils.setField(announcement, "id", announcementId);
            announcement.setTravelerId(travelerId);
            announcement.setAvailableKg(new java.math.BigDecimal("20"));
            lenient().when(announcementRepo.findByIdForUpdate(announcementId))
                    .thenReturn(Optional.of(announcement));
        }

        @Test
        void transitionsToCHARGEDAndAcceptsWhenPISucceeded() throws StripeException {
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setStatus("succeeded");
            mockPi.setAmount(600L); // bon de parrainage du voyageur : moitié de 12,00 €

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.retrieve("pi_xyz")).thenReturn(mockPi);

                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);

                assertThat(resp.accepted()).isTrue();
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
                assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.CARD); // FIX #2
                assertThat(bid.getCashCommissionChargedAmount()).isEqualByComparingTo("6.00");
                assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
                verify(bidRepo).save(bid);
                verify(events).publishEvent(any(BidAcceptedEvent.class));
            }
        }

        @Test
        void isIdempotentWhenAlreadyChargedAndAccepted() {
            bid.setCommissionStatus(CommissionStatus.CHARGED);
            bid.setStatus(BidStatus.ACCEPTED);

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);
                assertThat(resp.accepted()).isTrue();
                pi.verifyNoInteractions();
                verify(announcementRepo, never()).findByIdForUpdate(any());
            }
        }

        // Régression : l'expéditeur annule pendant l'attente 3DS, puis le PaymentIntent
        // aboutit. Le bid ne doit pas ressusciter en ACCEPTED, et la commission débitée
        // est remboursée (le remboursement à l'annulation ne voyait pas encore CHARGED).
        @Test
        void cancelledDuring3ds_piSucceeded_refundsCommissionAndNeverAccepts() {
            bid.setStatus(BidStatus.CANCELLED);
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setStatus("succeeded");
            mockPi.setAmount(1200L);
            Refund mockRefund = new Refund();
            mockRefund.setId("re_cancel");
            mockRefund.setStatus("succeeded");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class);
                 MockedStatic<Refund> refund = mockStatic(Refund.class)) {
                pi.when(() -> PaymentIntent.retrieve("pi_xyz")).thenReturn(mockPi);
                refund.when(() -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(mockRefund);

                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);

                assertThat(resp.accepted()).isFalse();
                assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REFUNDED);
                assertThat(bid.getCashCommissionChargedAmount()).isEqualByComparingTo("12.00");
                refund.verify(() -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)));
                verify(events, never()).publishEvent(any(BidAcceptedEvent.class));
            }
        }

        @Test
        void cancelledDuring3ds_piNotSucceeded_failsWithoutRefund() {
            bid.setStatus(BidStatus.CANCELLED);
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setStatus("requires_action");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class);
                 MockedStatic<Refund> refund = mockStatic(Refund.class)) {
                pi.when(() -> PaymentIntent.retrieve("pi_xyz")).thenReturn(mockPi);

                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);

                assertThat(resp.accepted()).isFalse();
                assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REQUIRES_3DS);
                refund.verifyNoInteractions();
                verify(events, never()).publishEvent(any(BidAcceptedEvent.class));
            }
        }

        @Test
        void negotiatingBid_alreadyCharged_neitherAcceptsNorRefunds() {
            bid.setStatus(BidStatus.NEGOTIATING);
            bid.setCommissionStatus(CommissionStatus.CHARGED);

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class);
                 MockedStatic<Refund> refund = mockStatic(Refund.class)) {
                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);

                assertThat(resp.accepted()).isFalse();
                assertThat(bid.getStatus()).isEqualTo(BidStatus.NEGOTIATING);
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
                pi.verifyNoInteractions();
                refund.verifyNoInteractions();
                verify(events, never()).publishEvent(any(BidAcceptedEvent.class));
            }
        }

        // Régression (revue de sécurité) : rejouer confirm-acceptance après la remise ne doit
        // jamais rembourser la commission due au titre d'un colis accepté.
        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.EnumSource(value = BidStatus.class,
                names = {"HANDED_OVER", "IN_TRANSIT", "ARRIVED", "COMPLETED", "NO_SHOW", "PARCEL_REFUSED"})
        void replayAfterAcceptance_neverRefundsCommission(BidStatus afterAcceptance) {
            bid.setStatus(afterAcceptance);
            bid.setCommissionStatus(CommissionStatus.CHARGED);

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class);
                 MockedStatic<Refund> refund = mockStatic(Refund.class)) {
                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);

                assertThat(resp.accepted()).isFalse();
                assertThat(bid.getStatus()).isEqualTo(afterAcceptance);
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
                pi.verifyNoInteractions();
                refund.verifyNoInteractions();
            }
        }

        @Test
        void finalizesWhenCommissionChargedButBidNotYetAccepted() {
            bid.setCommissionStatus(CommissionStatus.CHARGED);

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);
                assertThat(resp.accepted()).isTrue();
                assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
                pi.verifyNoInteractions();
            }
        }

        @Test
        void finalize_freezesPayoutTriggerOnTheTrip_beforeTheBidTurnsAccepted() {
            bid.setCommissionStatus(CommissionStatus.CHARGED);
            java.util.List<BidStatus> statusAtFreeze = new java.util.ArrayList<>();
            // Le gel simulé écrit une vraie règle DEPOSIT (champ réservé au package matching) : l'audit
            // d'acceptation espèces doit relire la règle figée, pas une constante.
            org.mockito.Mockito.doAnswer(inv -> {
                        BidEntity frozen = inv.getArgument(0);
                        statusAtFreeze.add(frozen.getStatus());
                        org.springframework.test.util.ReflectionTestUtils.setField(frozen, "payoutTrigger",
                                com.yadony.api.matching.PayoutTrigger.DEPOSIT);
                        return null;
                    })
                    .when(payoutTriggerPolicy).freeze(bid, announcement);

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                service.confirmCommissionAcceptance(bid.getId(), travelerId);
            }

            assertThat(statusAtFreeze).containsExactly(BidStatus.PENDING);
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
            verify(auditService).log(eq("BID"), eq(bid.getId()), eq("BID_ACCEPTED"), eq(travelerId), payload.capture());
            assertThat(payload.getValue()).containsEntry("payoutTrigger", "DEPOSIT");
        }

        @Test
        void finalize_alreadyAccepted_neverFreezesAgain() {
            bid.setCommissionStatus(CommissionStatus.CHARGED);
            bid.setStatus(BidStatus.ACCEPTED);

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                service.confirmCommissionAcceptance(bid.getId(), travelerId);
            }

            org.mockito.Mockito.verifyNoInteractions(payoutTriggerPolicy);
        }

        @Test
        // Lot B (correction 2, round 2) : la commission est déjà CHARGED (argent du
        // voyageur déjà prélevé) quand ce chemin s'exécute — un rejet dur ici laisserait
        // une commission prélevée sans bid accepté correspondant, donc finalizeBidAcceptance
        // finalise quand même le bid, mais ne doit JAMAIS réécrire l'annonce retirée en FULL
        // (defense-in-depth conservée de la correction round 1).
        void announcementRemovedByAdmin_stillFinalizesButDoesNotResurrectToFull() {
            bid.setCommissionStatus(CommissionStatus.CHARGED);
            bid.setWeightKg(new java.math.BigDecimal("5"));
            announcement.setStatus(AnnouncementStatus.REMOVED_BY_ADMIN);
            announcement.setAvailableKg(new java.math.BigDecimal("5")); // exactement plein après ce bid

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);

                assertThat(resp.accepted()).isTrue();
                assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
                assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.REMOVED_BY_ADMIN);
                pi.verifyNoInteractions();
            }
        }

        @Test
        // Lot C : le même rétrécissement existait dans finalizeBidAcceptance, atteint par
        // confirmCommissionAcceptance (chemin 3DS) SANS repasser par la garde d'entrée
        // d'acceptCashBid. Restreinte à REMOVED_BY_ADMIN, elle laissait un trajet annulé
        // ressusciter en FULL, statut qui réapparaît dans les allowlists ACTIVE/FULL.
        void announcementCancelled_stillFinalizesButDoesNotResurrectToFull() {
            bid.setCommissionStatus(CommissionStatus.CHARGED);
            bid.setWeightKg(new java.math.BigDecimal("5"));
            announcement.setStatus(AnnouncementStatus.CANCELLED);
            announcement.setAvailableKg(new java.math.BigDecimal("5")); // exactement plein après ce bid

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);

                assertThat(resp.accepted()).isTrue();
                assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
                assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.CANCELLED);
                pi.verifyNoInteractions();
            }
        }

        @Test
        void setsFailedWhenPINotSucceeded() throws StripeException {
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setStatus("requires_payment_method");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.retrieve("pi_xyz")).thenReturn(mockPi);

                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);

                assertThat(resp.accepted()).isFalse();
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.FAILED);
            }
        }

        @Test
        void backfillsChargedViaCardWhenAlreadyChargedWithPaymentIntent() {
            // FIX #2 : un bid déjà CHARGED via PaymentIntent mais sans commissionChargedVia
            // (ancien flux) doit se voir backfiller CARD au moment du confirm, sinon le
            // remboursement ne saurait pas router vers Stripe. PI déjà à pi_xyz, via=null.
            bid.setCommissionStatus(CommissionStatus.CHARGED);
            assertThat(bid.getCommissionChargedVia()).isNull();

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);
                assertThat(resp.accepted()).isTrue();
                pi.verifyNoInteractions(); // CHARGED court-circuite l'appel Stripe
            }
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.CARD);
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
        }

        @Test
        void failsWhenNoPaymentIntentToConfirm() {
            // bid ni CHARGED ni porteur d'un PaymentIntent → rien à confirmer.
            bid.setCommissionStatus(CommissionStatus.PENDING);
            bid.setCommissionPaymentIntentId(null);

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);
                assertThat(resp.accepted()).isFalse();
                pi.verifyNoInteractions();
            }
        }

        @Test
        void failsGracefullyOnStripeException() throws StripeException {
            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.retrieve("pi_xyz")).thenThrow(mock(StripeException.class));

                ConfirmAcceptanceResponse resp = service.confirmCommissionAcceptance(bid.getId(), travelerId);

                assertThat(resp.accepted()).isFalse();
            }
        }

        @Test
        void rejectsWhenCallerIsNotTripOwner() {
            // IDOR : un voyageur tiers (non-propriétaire du trajet) ne doit pas pouvoir
            // confirmer/casser l'acceptation. 403 attendu AVANT toute lecture Stripe ou
            // mutation d'état (bid reste REQUIRES_3DS, aucun save).
            UUID attacker = UUID.randomUUID();
            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                assertThatThrownBy(() -> service.confirmCommissionAcceptance(bid.getId(), attacker))
                        .isInstanceOf(YadonyBusinessException.class);
                pi.verifyNoInteractions();
            }
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REQUIRES_3DS);
            verify(bidRepo, never()).save(bid);
        }
    }

    // ===================== acceptCashBid =====================

    @Nested
    class AcceptCashBid {

        private UUID travelerId;
        private UserEntity traveler;
        private BidEntity bid;
        private AnnouncementEntity announcement;
        private UUID announcementId;

        @BeforeEach
        void setup() {
            travelerId = UUID.randomUUID();
            announcementId = UUID.randomUUID();

            traveler = userWithCard("visa", "4242", 12, 2028);
            ReflectionTestUtils.setField(traveler, "id", travelerId);
            lenient().when(userRepo.findById(travelerId)).thenReturn(Optional.of(traveler));
            // Solde wallet = 0 → fallback carte (préserve le comportement carte des tests existants)
            lenient().when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(java.math.BigDecimal.ZERO);

            bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            bid.setWeightKg(new java.math.BigDecimal("5"));
            bid.setSenderId(UUID.randomUUID());
            bid.setAnnouncementId(announcementId);
            bid.setStatus(BidStatus.PENDING);
            // lenient : les refus de propriété (B7) s'arrêtent avant cette lecture verrouillée.
            lenient().when(bidRepo.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

            java.util.Set<com.yadony.api.payments.cash.PaymentMethod> methods =
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH);
            announcement = new AnnouncementEntity();
            ReflectionTestUtils.setField(announcement, "id", announcementId);
            announcement.setTravelerId(travelerId);
            announcement.setAvailableKg(new java.math.BigDecimal("20"));
            announcement.setPricePerKg(new java.math.BigDecimal("20.00"));
            announcement.setAcceptedPaymentMethods(methods);
            lenient().when(announcementRepo.findByIdForUpdate(announcementId)).thenReturn(Optional.of(announcement));
            lenient().when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(announcement));
        }

        @Test
        // Lot B (correction 2, round 2) : la garde REMOVED_BY_ADMIN doit être posée AVANT
        // tout débit — le test prouve qu'aucune méthode de débit n'est appelée, pas
        // seulement que le bid reste non-accepté.
        void announcementRemovedByAdmin_rejectsBeforeAnyDebit() {
            announcement.setStatus(AnnouncementStatus.REMOVED_BY_ADMIN);

            assertThatThrownBy(() -> service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                    .satisfies(e -> {
                        var y = (com.yadony.api.common.YadonyBusinessException) e;
                        assertThat(y.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                        assertThat(y.getErrorCode()).isEqualTo("announcement-not-accepting");
                    });

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PENDING);
            verify(walletService, never()).getBalanceForUpdate(any(), any());
            verify(walletService, never()).debit(any(), any(), any(), any(), any());
            verify(bidRepo, never()).save(any());
            verify(announcementRepo, never()).save(any());
            verify(events, never()).publishEvent(any());
        }

        @Test
        // Audit 28/10 (B7) : un autre voyageur est refusé AVANT tout verrou sur le colis ou le trajet.
        void notTheTraveler_forbiddenBeforeAnyLock() {
            UUID stranger = UUID.randomUUID();
            // doReturn et non when(...) : when appellerait la réponse générique, qui lit le colis verrouillé.
            doReturn(Optional.of(new BidRepository.BidParties() {
                @Override public UUID getSenderId() { return bid.getSenderId(); }
                @Override public UUID getTravelerId() { return travelerId; }
            })).when(bidRepo).findPartiesById(bid.getId());

            assertThatThrownBy(() -> service.acceptCashBid(
                    bid.getId(), stranger, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((com.yadony.api.common.YadonyBusinessException) e).getStatus())
                            .isEqualTo(org.springframework.http.HttpStatus.FORBIDDEN));

            verify(bidRepo, never()).findByIdForUpdate(any());
            verify(announcementRepo, never()).findByIdForUpdate(any());
        }

        @Test
        void unknownBid_notFoundBeforeAnyLock() {
            UUID unknown = UUID.randomUUID();
            doReturn(Optional.empty()).when(bidRepo).findPartiesById(unknown);

            assertThatThrownBy(() -> service.acceptCashBid(
                    unknown, travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((com.yadony.api.common.YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("bid-not-found"));
            verify(bidRepo, never()).findByIdForUpdate(any());
        }

        @Test
        // Même garde, chemin CARD : aucune tentative de PaymentIntent Stripe — le mock
        // statique n'est même pas ouvert, la moindre tentative d'appel non stubbé
        // lèverait de toute façon une NPE/erreur Mockito plutôt que de silencieusement
        // réussir, donc l'absence d'exception Mockito ici est déjà une garantie suffisante.
        void announcementRemovedByAdmin_cardSource_rejectsBeforeAnyStripeCall() {
            announcement.setStatus(AnnouncementStatus.REMOVED_BY_ADMIN);

            assertThatThrownBy(() -> service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.CARD))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((com.yadony.api.common.YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("announcement-not-accepting"));

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PENDING);
        }

        @Test
        // FLUTTER-GA : passé la date limite de dépôt, aucune acceptation, aucun débit.
        void handoverDeadlinePassed_rejectsBeforeAnyDebit() {
            announcement.setStatus(AnnouncementStatus.ACTIVE);
            announcement.setTimezone("Europe/Paris");
            announcement.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2));

            assertThatThrownBy(() -> service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                    .satisfies(e -> {
                        var y = (com.yadony.api.common.YadonyBusinessException) e;
                        assertThat(y.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                        assertThat(y.getErrorCode()).isEqualTo("handover-deadline-passed");
                    });

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PENDING);
            verify(walletService, never()).debit(any(), any(), any(), any(), any());
            verify(bidRepo, never()).save(any());
        }

        @Test
        // Lot C : la garde ne visait que REMOVED_BY_ADMIN. Un trajet annulé par son
        // voyageur n'accepte pas davantage un nouvel engagement d'argent.
        void announcementCancelled_rejectsBeforeAnyDebit() {
            announcement.setStatus(AnnouncementStatus.CANCELLED);

            assertThatThrownBy(() -> service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                    .satisfies(e -> {
                        var y = (com.yadony.api.common.YadonyBusinessException) e;
                        assertThat(y.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                        assertThat(y.getErrorCode()).isEqualTo("announcement-not-accepting");
                    });

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PENDING);
            verify(walletService, never()).debit(any(), any(), any(), any(), any());
            verify(announcementRepo, never()).save(any());
        }

        @Test
        // Lot C : idem pour un trajet déjà livré — la course est terminée.
        void announcementCompleted_rejectsBeforeAnyDebit() {
            announcement.setStatus(AnnouncementStatus.COMPLETED);

            assertThatThrownBy(() -> service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((com.yadony.api.common.YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("announcement-not-accepting"));

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PENDING);
            verify(walletService, never()).debit(any(), any(), any(), any(), any());
        }

        @Test
        void walletFirstPath_sufficientBalance_debitsWalletAndFinalizesBid() {
            // Solde suffisant → débit wallet, pas de PaymentIntent Stripe
            java.math.BigDecimal commission = new java.math.BigDecimal("12.00"); // 5kg × 20€ × 12%
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(commission.add(java.math.BigDecimal.ONE));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.WALLET);
            verify(walletService).debit(eq(travelerId), eq("EUR"), any(), eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), any());
            verify(events).publishEvent(any(BidAcceptedEvent.class));
        }

        // --- Audit doublons 01/11 : un paiement carte de la commission encore vivant ne doit
        // jamais coexister avec un débit portefeuille (sinon la commission est payée deux fois).

        private PaymentIntent cardAttempt(String status) {
            PaymentIntent pi = mock(PaymentIntent.class);
            lenient().when(pi.getId()).thenReturn("pi_card_attempt");
            lenient().when(pi.getStatus()).thenReturn(status);
            lenient().when(pi.getAmount()).thenReturn(1200L);
            return pi;
        }

        private void givenWalletCoversCommission() {
            lenient().when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(new BigDecimal("13.00"));
            lenient().when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);
        }

        @Test
        void walletFirst_liveCardAttempt_isCanceledBeforeTheWalletIsDebited() throws StripeException {
            // confirm-acceptance a vu « requires_action » : commission FAILED, PaymentIntent jamais annulé.
            bid.setCommissionStatus(CommissionStatus.FAILED);
            bid.setCommissionPaymentIntentId("pi_card_attempt");
            bid.setCommissionRetryCount(2);
            givenWalletCoversCommission();
            PaymentIntent live = cardAttempt("requires_action");
            PaymentIntent canceled = new PaymentIntent();
            canceled.setStatus("canceled");
            when(live.cancel()).thenReturn(canceled);

            AcceptBidResponse resp;
            try (MockedStatic<PaymentIntent> st = mockStatic(PaymentIntent.class)) {
                st.when(() -> PaymentIntent.retrieve("pi_card_attempt")).thenReturn(live);
                resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);
            }

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            var order = inOrder(live, walletService);
            order.verify(live).cancel();
            order.verify(walletService).debit(eq(travelerId), eq("EUR"), any(),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), any());
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.WALLET);
            // Même convention que OrphanedPaymentIntentCleanupJob : un réessai carte part sur une clé neuve.
            assertThat(bid.getCommissionPaymentIntentId()).isNull();
            assertThat(bid.getCommissionRetryCount()).isEqualTo(3);
        }

        @Test
        void walletFirst_cardAttemptAlreadySucceeded_acceptsByCardWithoutTouchingTheWallet() {
            bid.setCommissionStatus(CommissionStatus.REQUIRES_3DS);
            bid.setCommissionPaymentIntentId("pi_card_attempt");
            givenWalletCoversCommission();
            PaymentIntent done = cardAttempt("succeeded");

            AcceptBidResponse resp;
            try (MockedStatic<PaymentIntent> st = mockStatic(PaymentIntent.class)) {
                st.when(() -> PaymentIntent.retrieve("pi_card_attempt")).thenReturn(done);
                resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);
            }

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.CARD);
            assertThat(bid.getCashCommissionChargedAmount()).isEqualByComparingTo("12.00");
            verify(walletService, never()).getBalanceForUpdate(any(), any());
        }

        @Test
        void walletFirst_cardAttemptStillProcessing_refusedWithoutDebit() {
            bid.setCommissionStatus(CommissionStatus.REQUIRES_3DS);
            bid.setCommissionPaymentIntentId("pi_card_attempt");
            givenWalletCoversCommission();
            PaymentIntent processing = cardAttempt("processing");

            try (MockedStatic<PaymentIntent> st = mockStatic(PaymentIntent.class)) {
                st.when(() -> PaymentIntent.retrieve("pi_card_attempt")).thenReturn(processing);
                assertThatThrownBy(() -> service.acceptCashBid(
                        bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                        .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                        .satisfies(e -> {
                            var y = (com.yadony.api.common.YadonyBusinessException) e;
                            assertThat(y.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                            assertThat(y.getErrorCode()).isEqualTo("commission-card-attempt-pending");
                        });
            }

            verify(walletService, never()).getBalanceForUpdate(any(), any());
            assertThat(bid.getStatus()).isEqualTo(BidStatus.PENDING);
        }

        @Test
        void walletFirst_cardAttemptCancelRefused_refusedWithoutDebit() throws StripeException {
            bid.setCommissionStatus(CommissionStatus.FAILED);
            bid.setCommissionPaymentIntentId("pi_card_attempt");
            givenWalletCoversCommission();
            PaymentIntent live = cardAttempt("requires_action");
            when(live.cancel()).thenThrow(new com.stripe.exception.ApiConnectionException("reset"));

            try (MockedStatic<PaymentIntent> st = mockStatic(PaymentIntent.class)) {
                st.when(() -> PaymentIntent.retrieve("pi_card_attempt")).thenReturn(live);
                assertThatThrownBy(() -> service.acceptCashBid(
                        bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                        .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                        .satisfies(e -> assertThat(((com.yadony.api.common.YadonyBusinessException) e).getErrorCode())
                                .isEqualTo("commission-card-attempt-pending"));
            }

            verify(walletService, never()).getBalanceForUpdate(any(), any());
            assertThat(bid.getCommissionPaymentIntentId()).isEqualTo("pi_card_attempt");
        }

        @Test
        void walletFirst_cardAttemptUnreadable_refusedWithoutDebit() {
            bid.setCommissionStatus(CommissionStatus.REQUIRES_3DS);
            bid.setCommissionPaymentIntentId("pi_card_attempt");
            givenWalletCoversCommission();

            try (MockedStatic<PaymentIntent> st = mockStatic(PaymentIntent.class)) {
                st.when(() -> PaymentIntent.retrieve("pi_card_attempt"))
                        .thenThrow(new com.stripe.exception.ApiConnectionException("timeout"));
                assertThatThrownBy(() -> service.acceptCashBid(
                        bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                        .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                        .satisfies(e -> assertThat(((com.yadony.api.common.YadonyBusinessException) e).getStatus())
                                .isEqualTo(org.springframework.http.HttpStatus.BAD_GATEWAY));
            }

            verify(walletService, never()).getBalanceForUpdate(any(), any());
        }

        @Test
        void walletFirst_cardAttemptAlreadyCanceled_debitsWalletAndFreesTheKey() {
            bid.setCommissionStatus(CommissionStatus.FAILED);
            bid.setCommissionPaymentIntentId("pi_card_attempt");
            givenWalletCoversCommission();
            PaymentIntent canceled = cardAttempt("canceled");

            AcceptBidResponse resp;
            try (MockedStatic<PaymentIntent> st = mockStatic(PaymentIntent.class)) {
                st.when(() -> PaymentIntent.retrieve("pi_card_attempt")).thenReturn(canceled);
                resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);
            }

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.WALLET);
            assertThat(bid.getCommissionRetryCount()).isEqualTo(1);
        }

        @Test
        void walletFirst_commissionAlreadyChargedByCardWebhook_acceptsWithoutDebit() {
            // Le webhook payment_intent.succeeded a réglé la commission, la demande est encore PENDING.
            bid.setCommissionStatus(CommissionStatus.CHARGED);
            bid.setCommissionChargedVia(CommissionChargedVia.CARD);
            bid.setCommissionPaymentIntentId("pi_card_attempt");
            givenWalletCoversCommission();

            AcceptBidResponse resp = service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.CARD);
            verify(walletService, never()).getBalanceForUpdate(any(), any());
        }

        @Test
        void walletFirstPath_nonEurCurrency_checksAndDebitsInBidCurrency() {
            // Un bid/annonce CAD doit interroger et débiter le wallet CAD, pas le
            // wallet EUR — sinon le voyageur avec un solde CAD suffisant se voit
            // renvoyer « solde insuffisant » à tort.
            bid.setCurrency("CAD");
            announcement.setCurrency("CAD");
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("CAD");
            java.math.BigDecimal commission = new java.math.BigDecimal("12.00"); // 5kg × 20 × 12%
            when(walletService.getBalanceForUpdate(travelerId, "CAD")).thenReturn(commission.add(java.math.BigDecimal.ONE));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            verify(walletService).debit(eq(travelerId), eq("CAD"), any(), eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), any());
            verify(walletService, never()).getBalanceForUpdate(travelerId, "EUR");
            verify(walletService, never()).debit(eq(travelerId), eq("EUR"), any(), any(), any());
        }

        @Test
        void walletFirstPath_announcementEurWalletXof_convertsAndAccepts() {
            // Correction du finding 2 de la revue tâche 9 : le flux interactif WALLET_FIRST
            // (acceptCashBid) doit lui aussi convertir devise annonce → devise propre du
            // voyageur pour la comparaison de solde, comme chargeCommissionFromWallet
            // — sinon un voyageur avec un wallet XOF suffisant se voit
            // refuser à tort une annonce en EUR.
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("XOF");
            when(exchangeRateService.convert(new BigDecimal("12.00"), "EUR", "XOF"))
                    .thenReturn(new BigDecimal("7869"));
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("8000.00"));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);

            AcceptBidResponse resp = service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.WALLET);
            verify(walletService).debit(eq(travelerId), eq("XOF"), eq(new BigDecimal("7869")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()),
                    eq("EUR"), eq(new BigDecimal("12.00")), eq(new BigDecimal("655.750000")));
            // Le portefeuille EUR (devise du bid) est consulté en premier mais vide (solde 0
            // du setup) : rien n'y est prélevé.
            verify(walletService, never()).debit(eq(travelerId), eq("EUR"), any(), any(), any());
        }

        @Test
        void walletFirstPath_announcementEurWalletXof_insufficientAfterConversion_returnsInsufficientWalletInTravelerCurrency() {
            // Même sans compte Connect (pas de repli carte automatique en WALLET_FIRST),
            // le voyageur doit être informé dans SA devise (XOF), pas dans celle de
            // l'annonce (EUR) : balance/requiredCommission/currency doivent désigner la
            // même unité.
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("XOF");
            when(exchangeRateService.convert(new BigDecimal("12.00"), "EUR", "XOF"))
                    .thenReturn(new BigDecimal("7869"));
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("100.00"));

            AcceptBidResponse resp = service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.INSUFFICIENT_WALLET);
            assertThat(resp.currency()).isEqualTo("XOF");
            assertThat(resp.availableBalance()).isEqualByComparingTo(new BigDecimal("100.00"));
            assertThat(resp.requiredCommission()).isEqualByComparingTo(new BigDecimal("7869"));
            verify(walletService, never()).debit(any(), any(), any(), any(), any());
        }

        @Test
        void walletFirstPath_fundingCurrencyChosen_debitsThatWalletInsteadOfActive() {
            // FLUTTER-CG : devise active EUR vide, recharge mobile money en XOF. Le voyageur
            // désigne XOF : le complément part du portefeuille XOF au taux du jour.
            when(exchangeRateService.convert(new BigDecimal("12.00"), "EUR", "XOF"))
                    .thenReturn(new BigDecimal("7869"));
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("8000.00"));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);

            AcceptBidResponse resp = service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST, "xof");

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            verify(walletService).debit(eq(travelerId), eq("XOF"), eq(new BigDecimal("7869")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()),
                    eq("EUR"), eq(new BigDecimal("12.00")), any());
            verify(activeCurrencyResolver, never()).resolve(travelerId);
        }

        @Test
        void walletFirstPath_noEuros_aNonActiveXofWalletCoversAlone_acceptsAndDebitsIt() {
            // Euros vides, devise active EUR, mais 8 000 F CFA (≈ 12,19 €) sur un portefeuille NON actif :
            // avant, la réponse proposait ce portefeuille en alternative et refusait l'acceptation ;
            // maintenant il règle la commission de 12,00 € lui-même, converti au taux du jour.
            com.yadony.api.payments.wallet.WalletAccountEntity xof = new com.yadony.api.payments.wallet.WalletAccountEntity();
            xof.setCurrency("XOF");
            xof.setBalance(new BigDecimal("8000"));
            when(walletService.getAllBalances(travelerId)).thenReturn(java.util.List.of(xof));
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("8000"));
            when(exchangeRateService.convert(new BigDecimal("12.00"), "EUR", "XOF"))
                    .thenReturn(new BigDecimal("7869"));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);

            AcceptBidResponse resp = service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.WALLET);
            verify(walletService).debit(eq(travelerId), eq("XOF"), eq(new BigDecimal("7869")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()),
                    eq("EUR"), eq(new BigDecimal("12.00")), any());
            verify(walletService, never()).debit(eq(travelerId), eq("EUR"), any(), any(), any());
        }

        @Test
        void walletFirstPath_allWalletsTogetherInsufficient_exposesTheDetailPerWallet_andDebitsNothing() {
            // Euros vides et 4 000 F CFA (6,098 €, arrondi à 6,09 €) pour 12,00 € : aucun portefeuille ne peut régler le reste,
            // donc aucune alternative. La réponse détaille chaque portefeuille et ce qui manque.
            com.yadony.api.payments.wallet.WalletAccountEntity xof = new com.yadony.api.payments.wallet.WalletAccountEntity();
            xof.setCurrency("XOF");
            xof.setBalance(new BigDecimal("4000"));
            when(walletService.getAllBalances(travelerId)).thenReturn(java.util.List.of(xof));
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("4000"));
            when(walletService.getBalance(travelerId, "EUR")).thenReturn(BigDecimal.ZERO);
            when(exchangeRateService.convert(new BigDecimal("12.00"), "EUR", "XOF"))
                    .thenReturn(new BigDecimal("7869"));

            AcceptBidResponse resp = service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.INSUFFICIENT_WALLET);
            assertThat(resp.bidCurrency()).isEqualTo("EUR");
            assertThat(resp.alternatives()).isEmpty();
            assertThat(resp.fundingDetail()).isNotNull();
            assertThat(resp.fundingDetail().commission()).isEqualByComparingTo("12.00");
            assertThat(resp.fundingDetail().availableInBid()).isEqualByComparingTo("6.09");
            assertThat(resp.fundingDetail().shortfallInBid()).isEqualByComparingTo("5.91");
            assertThat(resp.fundingDetail().wallets())
                    .extracting(com.yadony.api.payments.cash.CommissionSplit.WalletShare::currency)
                    .containsExactly("XOF");
            verify(walletService, never()).debit(any(), any(), any(), any(), any());
        }

        @Test
        void walletFirstPath_unknownFundingCurrency_returns422WithoutDebit() {
            assertThatThrownBy(() -> service.acceptCashBid(
                    bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST, "ZZZ"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY));
            verify(walletService, never()).debit(any(), any(), any(), any(), any());
        }

        @Test
        void gridOnlyBid_nullWeight_acceptsWithoutNpe_commissionFromGrid() {
            // Bid grille pure : weightKg null. La commission doit venir de la grille
            // (et non du poids), sans NPE, et la capacité kilo ne doit pas être touchée.
            bid.setWeightKg(null);
            com.yadony.api.matching.BidGridItemEntity gridItem =
                    new com.yadony.api.matching.BidGridItemEntity();
            gridItem.setUnitPriceNetSnapshot(new java.math.BigDecimal("50.00"));
            gridItem.setQuantity(1);
            when(bidGridItemRepository.findByBidId(bid.getId()))
                    .thenReturn(java.util.List.of(gridItem));
            // commission = 50 × 12% = 6.00 → solde suffisant
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(new java.math.BigDecimal("100"));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId,
                    com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
            // Capacité kilo non décrémentée pour un bid grille (poids null).
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo("20");
            verify(walletService).debit(eq(travelerId), eq("EUR"), eq(new java.math.BigDecimal("6.00")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), any());
        }

        @Test
        void walletFirstPath_insufficientBalance_returnsInsufficientWallet() {
            // Solde 0 → pas de carte non plus
            traveler.setCommissionPaymentMethodId(null);
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(java.math.BigDecimal.ZERO);

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.INSUFFICIENT_WALLET);
            assertThat(resp.hasCard()).isFalse();
            assertThat(bid.getStatus()).isNotEqualTo(BidStatus.ACCEPTED);
            verify(events, never()).publishEvent(any());
        }

        @Test
        void walletFirstPath_insufficientBalance_nonEurCurrency_exposesBidCurrency() {
            // Le client a besoin de savoir dans QUELLE devise sont exprimés
            // availableBalance/requiredCommission pour les afficher correctement —
            // sinon un montant CAD s'affiche avec le symbole € par défaut.
            bid.setCurrency("CAD");
            announcement.setCurrency("CAD");
            traveler.setCommissionPaymentMethodId(null);
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("CAD");
            when(walletService.getBalanceForUpdate(travelerId, "CAD")).thenReturn(java.math.BigDecimal.ZERO);

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.INSUFFICIENT_WALLET);
            assertThat(resp.currency()).isEqualTo("CAD");
        }

        @Test
        void walletFirstPath_insufficientBalance_hasCard_returnsInsufficientWalletWithHasCardTrue() {
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(java.math.BigDecimal.ZERO);

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.INSUFFICIENT_WALLET);
            assertThat(resp.hasCard()).isTrue();
        }

        @Test
        void walletFirstPath_toctouRace_returnsInsufficientWalletWithPostRaceBalance() {
            // FIX #3 : le solde est suffisant à la lecture mais debit() lève quand même
            // InsufficientWalletBalanceException (défense en profondeur : plan verrouille,
            // ce cas ne devrait plus survenir). Le service doit la rattraper, REPLANIFIER et
            // répondre INSUFFICIENT_WALLET (409) avec le solde relu, PAS laisser l'exception
            // rollback-only remonter en 500.
            java.math.BigDecimal commission = new java.math.BigDecimal("12.00"); // 5kg × 20€ × 12%
            when(walletService.getBalanceForUpdate(travelerId, "EUR"))
                    .thenReturn(commission.add(java.math.BigDecimal.TEN), // suffisant aux deux plans avant débit
                            commission.add(java.math.BigDecimal.TEN),
                            new java.math.BigDecimal("3.00"));           // relu après l'échec du débit
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);
            doThrow(new com.yadony.api.payments.wallet.InsufficientWalletBalanceException(
                    new java.math.BigDecimal("3.00"), commission))
                    .when(walletService).debit(eq(travelerId), eq("EUR"), any(),
                            eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), any());

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.INSUFFICIENT_WALLET);
            assertThat(resp.availableBalance()).isEqualByComparingTo("3.00"); // solde relu par la replanification
            assertThat(resp.hasCard()).isTrue();
            assertThat(bid.getStatus()).isNotEqualTo(BidStatus.ACCEPTED);
            verify(events, never()).publishEvent(any());
        }

        @Test
        void acceptBid_walletFirst_insufficient_exposesBreakdown() {
            // Colis en XOF, devise active EUR : 600 XOF + 0,10 EUR ne couvrent pas la
            // commission de 1050 XOF (5 kg × 1750 × 12 %). La réponse reste exprimée dans
            // la devise active (contrat inchangé) et le détail de la répartition est exposé.
            bid.setCurrency("XOF");
            announcement.setCurrency("XOF");
            announcement.setPricePerKg(new BigDecimal("1750"));
            traveler.setCommissionPaymentMethodId(null);
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("EUR");
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("600"));
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(new BigDecimal("0.10"));
            when(exchangeRateService.convert(new BigDecimal("1050"), "XOF", "EUR")).thenReturn(new BigDecimal("1.60"));
            when(exchangeRateService.convert(new BigDecimal("450"), "XOF", "EUR")).thenReturn(new BigDecimal("0.69"));

            AcceptBidResponse r = service.acceptCashBid(bid.getId(), travelerId,
                    com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(r.status()).isEqualTo(AcceptanceStatusDto.INSUFFICIENT_WALLET);
            assertThat(r.currency()).isEqualTo("EUR");
            assertThat(r.availableBalance()).isEqualByComparingTo("0.10");
            assertThat(r.requiredCommission()).isEqualByComparingTo("1.60");
            assertThat(r.hasCard()).isFalse();
            assertThat(r.breakdown()).isNotNull();
            assertThat(r.breakdown().bidCurrency()).isEqualTo("XOF");
            assertThat(r.breakdown().commission()).isEqualByComparingTo("1050");
            assertThat(r.breakdown().coveredByBidWallet()).isEqualByComparingTo("600");
            assertThat(r.breakdown().remainingBid()).isEqualByComparingTo("450");
            assertThat(r.breakdown().remainingInActive()).isEqualByComparingTo("0.69");
            assertThat(r.breakdown().activeCurrency()).isEqualTo("EUR");
            assertThat(r.breakdown().activeBalance()).isEqualByComparingTo("0.10");
            assertThat(bid.getStatus()).isNotEqualTo(BidStatus.ACCEPTED);
            verify(walletService, never()).debit(any(), any(), any(), any(), any());
            verify(walletService, never()).debit(any(), any(), any(), any(), any(), anyString(), any(), any());
        }

        @Test
        void acceptBid_walletFirst_bidWalletThenActive_acceptsWithTwoDebits() {
            // Colis en XOF, devise active EUR, 600 XOF + 1,33 EUR couvrent 1050 XOF :
            // deux débits (600 XOF puis 0,69 EUR converti) et le bid est accepté.
            bid.setCurrency("XOF");
            announcement.setCurrency("XOF");
            announcement.setPricePerKg(new BigDecimal("1750"));
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("EUR");
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("600"));
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(new BigDecimal("1.33"));
            when(exchangeRateService.convert(new BigDecimal("1050"), "XOF", "EUR")).thenReturn(new BigDecimal("1.60"));
            when(exchangeRateService.convert(new BigDecimal("450"), "XOF", "EUR")).thenReturn(new BigDecimal("0.69"));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);

            AcceptBidResponse r = service.acceptCashBid(bid.getId(), travelerId,
                    com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(r.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.WALLET);
            verify(walletService).debit(travelerId, "XOF", new BigDecimal("600"),
                    com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED, bid.getId());
            verify(walletService).debit(eq(travelerId), eq("EUR"), eq(new BigDecimal("0.69")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()),
                    eq("XOF"), eq(new BigDecimal("450")), any());
            verify(events).publishEvent(any(BidAcceptedEvent.class));
        }

        @Test
        void acceptBid_walletFirst_sameCurrencyInsufficient_noBreakdown() {
            // Même devise (EUR/EUR) : pas de répartition à expliquer, breakdown absent.
            traveler.setCommissionPaymentMethodId(null);
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(java.math.BigDecimal.ZERO);

            AcceptBidResponse r = service.acceptCashBid(bid.getId(), travelerId,
                    com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(r.status()).isEqualTo(AcceptanceStatusDto.INSUFFICIENT_WALLET);
            assertThat(r.currency()).isEqualTo("EUR");
            assertThat(r.requiredCommission()).isEqualByComparingTo("12.00");
            assertThat(r.breakdown()).isNull();
            verifyNoInteractions(exchangeRateService);
        }

        @Test
        void successPathFinalizesBidAsAccepted() throws StripeException {
            // Forcer le chemin CARD pour tester la logique Stripe
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_test");
            mockPi.setStatus("succeeded");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(mockPi);

                AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.CARD);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
                assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
                assertThat(announcement.getAvailableKg()).isEqualByComparingTo("15");
                verify(events).publishEvent(any(BidAcceptedEvent.class));
            }
        }

        @Test
        void requires3dsReturnClientSecretWithoutFinalizingBid() throws StripeException {
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_3ds");
            mockPi.setStatus("requires_action");
            mockPi.setClientSecret("pi_3ds_secret");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(mockPi);

                AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.CARD);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.REQUIRES_3DS);
                assertThat(resp.clientSecret()).isEqualTo("pi_3ds_secret");
                assertThat(bid.getStatus()).isNotEqualTo(BidStatus.ACCEPTED);
                verify(events, never()).publishEvent(any());
            }
        }

        @Test
        void throwsWhenTravelerDoesNotOwnAnnouncement() {
            announcement.setTravelerId(UUID.randomUUID());

            assertThatThrownBy(() -> service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class);
        }

        @Test
        void throwsWhenAnnouncementDoesNotAcceptCash() {
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE));

            assertThatThrownBy(() -> service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(com.yadony.api.payments.cash.exception.InvalidPaymentMethodForAnnouncementException.class);
        }

        @Test
        void isIdempotentWhenAlreadyChargedAndAccepted() {
            bid.setCommissionStatus(CommissionStatus.CHARGED);
            bid.setStatus(BidStatus.ACCEPTED);

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);
                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
                pi.verifyNoInteractions();
            }
        }

        @Test
        void unexpectedPiStatusReturnsFailed() throws StripeException {
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_proc");
            mockPi.setStatus("processing");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(mockPi);

                AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.CARD);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.FAILED);
                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.FAILED);
                assertThat(resp.error()).isEqualTo("Statut PaymentIntent inattendu : processing");
                verify(bidRepo).save(bid);
            }
        }

        @Test
        void unexpectedPiStatus_englishRequest_returnsEnglishMessage() throws StripeException {
            TestMessages.requestWithAcceptLanguage("en");
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_proc_en");
            mockPi.setStatus("processing");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(mockPi);

                AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.CARD);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.FAILED);
                assertThat(resp.error()).isEqualTo("Unexpected payment status: processing");
            }
        }

        @Test
        void bidTakesRemainingKg_setsAnnouncementToFull() throws StripeException {
            announcement.setAvailableKg(bid.getWeightKg()); // exactly full after this bid
            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_full");
            mockPi.setStatus("succeeded");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(mockPi);

                service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.CARD);

                assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.FULL);
            }
        }

        // Lot B (correction 2, round 2) : ce test remplace l'ancien
        // announcementRemovedByAdmin_doesNotResurrectToFull (round 1), devenu obsolète —
        // acceptCashBid rejette maintenant AVANT tout débit (voir
        // announcementRemovedByAdmin_rejectsBeforeAnyDebit ci-dessus), donc ce chemin ne
        // finalise plus jamais un bid sur une annonce REMOVED_BY_ADMIN. La protection
        // defense-in-depth de finalizeBidAcceptance (ne jamais réécrire FULL) reste
        // couverte séparément pour le chemin encore atteignable : confirmCommissionAcceptance
        // quand la commission est déjà CHARGED (cf. ConfirmCommissionAcceptance ci-dessous).

        // --- handover window inheritance ---

        @Test
        void finalizeBidAcceptance_copiesHandoverWindowFromAnnouncement() {
            java.time.LocalDateTime start = java.time.LocalDate.now().plusDays(5).atTime(16, 0);
            java.time.LocalDateTime end   = java.time.LocalDate.now().plusDays(5).atTime(18, 0);
            announcement.setHandoverDeadline(end);
            announcement.setPickupAddressLabel("Gare du Nord");
            // Use wallet path so no Stripe mocking needed
            java.math.BigDecimal commission = new java.math.BigDecimal("12.00"); // 5kg × 20€ × 12%
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(commission.add(java.math.BigDecimal.ONE));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getHandoverDeadline()).isEqualTo(end);
            assertThat(bid.getHandoverLocation()).isEqualTo("Gare du Nord");
        }

        // --- KG_FREE regression ---

        @Test
        void kgFreeAnnouncement_weightExceedsAvailable_doesNotThrowCapacityInsufficient() throws StripeException {
            // Régression : KG_FREE contourne le rejet « capacity-insufficient » et
            // ne décrémente pas availableKg ni ne passe l'annonce en FULL.
            announcement.setCapacityUnit(com.yadony.api.matching.CapacityUnit.KG_FREE);
            bid.setWeightKg(new java.math.BigDecimal("999")); // largement > availableKg=20
            java.math.BigDecimal availableKgBefore = announcement.getAvailableKg();

            PaymentIntent mockPi = new PaymentIntent();
            mockPi.setId("pi_kgfree");
            mockPi.setStatus("succeeded");

            try (MockedStatic<PaymentIntent> pi = mockStatic(PaymentIntent.class)) {
                pi.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(mockPi);

                AcceptBidResponse resp = service.acceptCashBid(
                        bid.getId(), travelerId, com.yadony.api.payments.cash.CommissionSource.CARD);

                // 1. Pas d'exception capacity-insufficient — bid accepté
                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
                assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);

                // 2. availableKg inchangé (KG_FREE ne décrémente pas)
                assertThat(announcement.getAvailableKg()).isEqualByComparingTo(availableKgBefore);

                // 3. L'annonce ne passe pas FULL
                assertThat(announcement.getStatus()).isNotEqualTo(AnnouncementStatus.FULL);

                // 4. L'événement BidAccepted est bien publié
                verify(events).publishEvent(any(BidAcceptedEvent.class));
            }
        }
    }

    // ===================== refundCommission =====================

    @Nested
    class RefundCommission {

        private BidEntity bid;

        @BeforeEach
        void setup() {
            bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setCommissionStatus(CommissionStatus.CHARGED);
            bid.setCommissionPaymentIntentId("pi_xyz");
        }

        @Test
        void createsRefundWithIdempotencyKey() throws StripeException {
            Refund mockRefund = new Refund();
            mockRefund.setId("re_test");

            try (MockedStatic<Refund> refund = mockStatic(Refund.class)) {
                refund.when(() -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(mockRefund);

                service.refundCommission(bid);

                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REFUNDED);
                verify(bidRepo).save(bid);

                ArgumentCaptor<RequestOptions> optCaptor = ArgumentCaptor.forClass(RequestOptions.class);
                refund.verify(() -> Refund.create(any(RefundCreateParams.class), optCaptor.capture()));
                assertThat(optCaptor.getValue().getIdempotencyKey())
                        .isEqualTo("bid_refund_" + bid.getId());
            }
        }

        @Test
        void isIdempotentWhenAlreadyRefunded() {
            bid.setCommissionStatus(CommissionStatus.REFUNDED);

            try (MockedStatic<Refund> refund = mockStatic(Refund.class)) {
                service.refundCommission(bid);
                refund.verifyNoInteractions();
            }
        }

        @Test
        void isNoOpWhenStatusNotCharged() {
            bid.setCommissionStatus(CommissionStatus.FAILED);

            try (MockedStatic<Refund> refund = mockStatic(Refund.class)) {
                service.refundCommission(bid);
                refund.verifyNoInteractions();
            }
            verify(bidRepo, never()).save(any());
        }

        @Test
        void setsRefundFailedOnStripeException() throws StripeException {
            try (MockedStatic<Refund> refund = mockStatic(Refund.class)) {
                refund.when(() -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                        .thenThrow(mock(StripeException.class));

                service.refundCommission(bid);

                assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REFUND_FAILED);
                verify(bidRepo).save(bid);
            }
        }

        @Test
        void negotiatedBid_refundsTheThreadCommissionPaymentIntent_andMarksThreadRefunded() throws StripeException {
            // Bid matérialisé depuis un fil CASH : le PI de commission vit sur le FIL,
            // jamais copié sur le bid (ThreadAcceptedBidListener).
            UUID threadId = UUID.randomUUID();
            bid.setCommissionPaymentIntentId(null);
            bid.setLinkedNegotiationThreadId(threadId);
            var thread = new com.yadony.api.requests.entity.NegotiationThreadEntity();
            ReflectionTestUtils.setField(thread, "id", threadId);
            thread.setCommissionPaymentIntentId("pi_thread_commission");
            thread.setCommissionStatus(CommissionStatus.CHARGED.name());
            when(negotiationThreadRepository.findById(threadId)).thenReturn(Optional.of(thread));

            try (MockedStatic<Refund> refund = mockStatic(Refund.class)) {
                refund.when(() -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(new Refund());

                service.refundCommission(bid);

                ArgumentCaptor<RefundCreateParams> params = ArgumentCaptor.forClass(RefundCreateParams.class);
                refund.verify(() -> Refund.create(params.capture(), any(RequestOptions.class)));
                assertThat(params.getValue().getPaymentIntent()).isEqualTo("pi_thread_commission");
            }
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REFUNDED);
            assertThat(thread.getCommissionStatus()).isEqualTo(CommissionStatus.REFUNDED.name());
            verify(negotiationThreadRepository).save(thread);
        }

        @Test
        void classicBid_neverLooksAtNegotiationThreads() throws StripeException {
            try (MockedStatic<Refund> refund = mockStatic(Refund.class)) {
                refund.when(() -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(new Refund());
                service.refundCommission(bid);
            }
            verifyNoInteractions(negotiationThreadRepository);
        }
    }

    // ===================== chargeCommissionFromWallet =====================

    @Nested
    class ChargeCommissionFromWallet {

        private UUID travelerId;
        private BidEntity bid;

        @BeforeEach
        void setup() {
            travelerId = UUID.randomUUID();
            bid = bidForTraveler(travelerId);
            // Le prélèvement planifie d'abord sur les portefeuilles (WalletCommissionCollector,
            // tout ou rien) : un solde couvrant par défaut, les tests cross-devise vident
            // explicitement le portefeuille de la devise du bid pour figer leur scénario.
            lenient().when(walletService.getBalanceForUpdate(eq(travelerId), any())).thenReturn(new BigDecimal("10000.00"));
        }

        @Test
        void debitsWalletSetsChargedViaWalletAndAudits() {
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(false);

            service.chargeCommissionFromWallet(bid, travelerId, new BigDecimal("12.00"));

            verify(walletService).debit(eq(travelerId), eq("EUR"), eq(new BigDecimal("12.00")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()));
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.WALLET);
            assertThat(bid.getCashCommissionChargedAmount()).isEqualByComparingTo("12.00");
            verify(bidRepo).save(bid);
            verify(auditService).log(eq("payment"), eq(bid.getId()), eq("COMMISSION_CHARGED_WALLET"),
                    eq(travelerId), any());
        }

        @Test
        void idempotentSkipWhenCommissionAlreadyDeducted() {
            // Garde idempotence : WalletService.debit n'est pas idempotent en lui-même.
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(true);

            service.chargeCommissionFromWallet(bid, travelerId, new BigDecimal("12.00"));

            verify(walletService, never()).debit(any(), anyString(), any(), any(), any());
            verify(bidRepo, never()).save(any());
            verifyNoInteractions(auditService);
        }

        @Test
        void travelerHoldsActiveVoucher_debitsHalfAndConsumesIt() {
            // Piège central du lot 3 : le bon du voyageur agit sur le PRÉLÈVEMENT, pas
            // sur le taux — le brut payé par l'expéditeur ne change pas, seul ce que le
            // voyageur reverse à yadony est réduit.
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(false);
            com.yadony.api.voucher.CommissionVoucherEntity voucher =
                    mock(com.yadony.api.voucher.CommissionVoucherEntity.class);
            lenient().when(voucher.getFactor()).thenReturn(new BigDecimal("0.50"));
            when(voucherService.consume(travelerId, bid.getId())).thenReturn(Optional.of(voucher));

            service.chargeCommissionFromWallet(bid, travelerId, new BigDecimal("12.00"));

            verify(walletService).debit(eq(travelerId), eq("EUR"), eq(new BigDecimal("6.00")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()));
            assertThat(bid.getCashCommissionChargedAmount()).as("prélèvement réduit, pas le brut − net")
                    .isEqualByComparingTo("6.00");
        }

        @Test
        void travelerHoldsNoVoucher_debitsFullCommission() {
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(false);
            when(voucherService.consume(travelerId, bid.getId())).thenReturn(Optional.empty());

            service.chargeCommissionFromWallet(bid, travelerId, new BigDecimal("12.00"));

            verify(walletService).debit(eq(travelerId), eq("EUR"), eq(new BigDecimal("12.00")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()));
        }

        @Test
        void debitsWalletInTravelerOwnCurrency_notTheBidCurrency() {
            // Un bid CAD doit débiter le wallet du voyageur DANS SA PROPRE devise (ici
            // CAD elle aussi, wallet déjà dans la même devise que le bid) : pas de
            // conversion nécessaire dès lors que les deux devises coïncident.
            bid.setCurrency("CAD");
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("CAD");
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(false);

            service.chargeCommissionFromWallet(bid, travelerId, new BigDecimal("12.00"));

            verify(walletService).debit(eq(travelerId), eq("CAD"), eq(new BigDecimal("12.00")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()));
            verify(walletService, never()).debit(eq(travelerId), eq("EUR"), any(), any(), any());
            verifyNoInteractions(exchangeRateService);
        }

        @Test
        void sameCurrency_noConversion_sourceColumnsLeftOut() {
            // Annonce et portefeuille dans la même devise (EUR par défaut ici) :
            // aucune conversion, l'overload de debit() portant source_currency /
            // source_amount / applied_rate n'est jamais appelé — ces trois colonnes
            // restent NULL sur la transaction.
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(false);

            service.chargeCommissionFromWallet(bid, travelerId, new BigDecimal("12.00"));

            verify(walletService).debit(eq(travelerId), eq("EUR"), eq(new BigDecimal("12.00")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()));
            verify(walletService, never()).debit(any(), any(), any(), any(), any(), anyString(), any(), any());
            verifyNoInteractions(exchangeRateService);
        }

        @Test
        void announcementEurWalletXof_debitsConvertedAmountAndSnapshotsSourceCurrencyAmountAndRate() {
            // Cas central de la tâche : annonce en EUR, portefeuille du voyageur en
            // XOF. La commission débitée est le montant CONVERTI (en XOF), et la
            // transaction enregistrée porte source_currency=EUR, le montant d'origine
            // et le taux appliqué.
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(false);
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("XOF");
            // Portefeuille EUR (devise du bid) vide : la règle « devise du colis d'abord »
            // n'y prend rien, tout le montant est converti sur le portefeuille XOF.
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(BigDecimal.ZERO);
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("8000.00"));
            when(exchangeRateService.convert(new BigDecimal("12.00"), "EUR", "XOF"))
                    .thenReturn(new BigDecimal("7869")); // taux administré : 655.75 XOF / EUR, arrondi à l'unité (XOF sans centimes)

            service.chargeCommissionFromWallet(bid, travelerId, new BigDecimal("12.00"));

            verify(walletService).debit(eq(travelerId), eq("XOF"), eq(new BigDecimal("7869")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()),
                    eq("EUR"), eq(new BigDecimal("12.00")), eq(new BigDecimal("655.750000")));
            verify(walletService, never()).debit(eq(travelerId), eq("XOF"), any(), any(), any());
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.WALLET);
            assertThat(bid.getCashCommissionChargedAmount()).as("dans la devise du colis, pas celle débitée")
                    .isEqualByComparingTo("12.00");
        }

        @Test
        void zeroCommissionCrossCurrency_debitsZeroWithoutDividingByZero() {
            // Régression : bid grille-only sans poids ni item -> commission effective
            // ZERO. Sur un bid cross-currency, convertedAmount.divide(effectiveCommission)
            // levait une ArithmeticException (division par zéro) avant ce fix. La garde
            // doit court-circuiter la conversion : exchangeRateService.convert n'est
            // JAMAIS appelé, et le débit se fait à zéro dans la devise du voyageur.
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(false);
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("XOF");

            org.assertj.core.api.Assertions.assertThatCode(() ->
                    service.chargeCommissionFromWallet(bid, travelerId, BigDecimal.ZERO))
                    .doesNotThrowAnyException();

            verify(walletService).debit(eq(travelerId), eq("XOF"), eq(BigDecimal.ZERO),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()));
            verify(walletService, never()).debit(any(), any(), any(), any(), any(), anyString(), any(), any());
            verifyNoInteractions(exchangeRateService);
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.WALLET);
        }

        @Test
        void rateChangedBetweenTwoCharges_eachCallForwardsItsOwnRateToWalletService() {
            // Portée de CE test (unitaire, WalletService mocké) : CashCommissionService
            // relit le taux courant à CHAQUE appel et transmet la valeur du moment à
            // walletService.debit(...), sans mémoriser/réutiliser un taux d'un appel
            // précédent. La preuve que ce taux, une fois VRAIMENT PERSISTÉ, reste figé
            // face à un changement ultérieur de exchange_rates vit dans
            // WalletServiceCurrencyConversionTest (base réelle, insert → relecture),
            // pas ici : WalletService étant mocké dans cette classe, on ne peut pas
            // prouver l'immutabilité d'une ligne déjà en base.
            BidEntity firstBid = bidForTraveler(travelerId);
            firstBid.setCurrency("EUR");
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(
                    travelerId, firstBid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(false);
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("XOF");
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(BigDecimal.ZERO);
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("20000.00"));
            when(exchangeRateService.convert(new BigDecimal("12.00"), "EUR", "XOF"))
                    .thenReturn(new BigDecimal("7869")); // taux du moment : 655.75

            service.chargeCommissionFromWallet(firstBid, travelerId, new BigDecimal("12.00"));

            verify(walletService).debit(eq(travelerId), eq("XOF"), eq(new BigDecimal("7869")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(firstBid.getId()),
                    eq("EUR"), eq(new BigDecimal("12.00")), eq(new BigDecimal("655.750000")));

            // Le taux administré change en base AVANT un second prélèvement.
            BidEntity secondBid = bidForTraveler(travelerId);
            secondBid.setCurrency("EUR");
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(
                    travelerId, secondBid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(false);
            when(exchangeRateService.convert(new BigDecimal("12.00"), "EUR", "XOF"))
                    .thenReturn(new BigDecimal("7900")); // nouveau taux administré : 658,333...

            service.chargeCommissionFromWallet(secondBid, travelerId, new BigDecimal("12.00"));

            verify(walletService).debit(eq(travelerId), eq("XOF"), eq(new BigDecimal("7900")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(secondBid.getId()),
                    eq("EUR"), eq(new BigDecimal("12.00")), eq(new BigDecimal("658.333333")));
        }

        @Test
        void chargeCommissionFromWallet_bidCurrencyWalletFirst_thenActiveWallet() {
            // Règle C1 : le portefeuille de la devise du colis (XOF) est vidé en premier,
            // sans conversion ; seul le RESTE (450 XOF) est converti et prélevé sur la
            // devise active (EUR), avec le snapshot devise/montant/taux d'origine.
            bid.setCurrency("XOF");
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("EUR");
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("600"));
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(new BigDecimal("1.33"));
            when(exchangeRateService.convert(new BigDecimal("1050"), "XOF", "EUR")).thenReturn(new BigDecimal("1.60"));
            when(exchangeRateService.convert(new BigDecimal("450"), "XOF", "EUR")).thenReturn(new BigDecimal("0.69"));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(travelerId, bid.getId(),
                    com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED)).thenReturn(false);

            service.chargeCommissionFromWallet(bid, travelerId, new BigDecimal("1050"));

            verify(walletService).debit(travelerId, "XOF", new BigDecimal("600"),
                    com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED, bid.getId());
            verify(walletService).debit(eq(travelerId), eq("EUR"), eq(new BigDecimal("0.69")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), eq(bid.getId()),
                    eq("XOF"), eq(new BigDecimal("450")), any());
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED);
            assertThat(bid.getCommissionChargedVia()).isEqualTo(CommissionChargedVia.WALLET);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Object>> audit = ArgumentCaptor.forClass(Map.class);
            verify(auditService).log(eq("payment"), eq(bid.getId()), eq("COMMISSION_CHARGED_WALLET"),
                    eq(travelerId), audit.capture());
            assertThat(audit.getValue())
                    .containsEntry("commission", "1050")
                    .containsEntry("bidCurrency", "XOF")
                    .containsEntry("fromBidWallet", "600")
                    .containsEntry("remainingActive", "0.69")
                    .containsEntry("activeCurrency", "EUR");
        }

        @Test
        void chargeCommissionFromWallet_notCovered_throwsInsufficientAndDebitsNothing() {
            // Tout ou rien : 600 XOF + 0,10 EUR ne couvrent pas 1050 XOF → aucun débit,
            // pas même le portefeuille XOF partiellement suffisant.
            bid.setCurrency("XOF");
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("EUR");
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("600"));
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(new BigDecimal("0.10"));
            when(exchangeRateService.convert(new BigDecimal("1050"), "XOF", "EUR")).thenReturn(new BigDecimal("1.60"));
            when(exchangeRateService.convert(new BigDecimal("450"), "XOF", "EUR")).thenReturn(new BigDecimal("0.69"));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(travelerId, bid.getId(),
                    com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED)).thenReturn(false);

            assertThatThrownBy(() -> service.chargeCommissionFromWallet(bid, travelerId, new BigDecimal("1050")))
                    .isInstanceOf(com.yadony.api.payments.wallet.InsufficientWalletBalanceException.class)
                    .satisfies(e -> assertThat(((com.yadony.api.payments.wallet.InsufficientWalletBalanceException) e)
                            .getAvailableBalance()).isEqualByComparingTo("0.10"));
            verify(walletService, never()).debit(any(UUID.class), any(String.class), any(BigDecimal.class),
                    any(com.yadony.api.payments.wallet.WalletTransactionType.class), any(UUID.class));
            verify(walletService, never()).debit(any(), any(), any(), any(), any(), anyString(), any(), any());
            assertThat(bid.getCommissionStatus()).isNotEqualTo(CommissionStatus.CHARGED);
            verify(bidRepo, never()).save(any());
        }

        @Test
        void chargeCommissionFromWallet_bidWalletCoversEverything_noActiveDebitNoAuditRemainder() {
            // Le portefeuille du colis suffit : un seul débit, dans la devise du colis,
            // aucun débit converti sur la devise active.
            bid.setCurrency("XOF");
            when(activeCurrencyResolver.resolve(travelerId)).thenReturn("EUR");
            when(walletService.getBalanceForUpdate(travelerId, "XOF")).thenReturn(new BigDecimal("2000"));
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(BigDecimal.ZERO);
            when(exchangeRateService.convert(new BigDecimal("1050"), "XOF", "EUR")).thenReturn(new BigDecimal("1.60"));
            when(walletTransactionRepository.existsByUserIdAndBidIdAndType(travelerId, bid.getId(),
                    com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED)).thenReturn(false);

            service.chargeCommissionFromWallet(bid, travelerId, new BigDecimal("1050"));

            verify(walletService).debit(travelerId, "XOF", new BigDecimal("1050"),
                    com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED, bid.getId());
            verify(walletService, never()).debit(any(), any(), any(), any(), any(), anyString(), any(), any());
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Object>> audit = ArgumentCaptor.forClass(Map.class);
            verify(auditService).log(eq("payment"), eq(bid.getId()), eq("COMMISSION_CHARGED_WALLET"),
                    eq(travelerId), audit.capture());
            assertThat(audit.getValue())
                    .containsEntry("fromBidWallet", "1050")
                    .doesNotContainKeys("remainingActive", "activeCurrency");
        }
    }

    // ===================== refundCommissionToWallet =====================

    @Nested
    class RefundCommissionToWallet {

        private UUID travelerId;
        private BidEntity bid;

        @BeforeEach
        void setup() {
            travelerId = UUID.randomUUID();
            bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setCommissionStatus(CommissionStatus.CHARGED);
        }

        /**
         * Copie du colis chargée avant qu'un autre déclencheur ne rembourse (encore CHARGED en
         * mémoire) : le statut relu en base sous verrou fait foi, rien n'est recrédité.
         */
        @Test
        void staleChargedCopy_butRefundedInDatabase_recreditsNothing() {
            when(bidRepo.findCommissionStatusById(bid.getId())).thenReturn(Optional.of(CommissionStatus.REFUNDED));

            service.refundCommissionToWallet(bid, travelerId, "wallet-refund-noshow-" + bid.getId());

            var order = inOrder(bidRepo);
            order.verify(bidRepo).lockForUpdate(bid.getId());
            order.verify(bidRepo).findCommissionStatusById(bid.getId());
            verifyNoInteractions(walletService);
            verify(bidRepo, never()).save(any());
        }

        private com.yadony.api.payments.wallet.WalletTransactionEntity commissionTx(BigDecimal amount) {
            return commissionTx(amount, "EUR");
        }

        private com.yadony.api.payments.wallet.WalletTransactionEntity commissionTx(BigDecimal amount, String currency) {
            com.yadony.api.payments.wallet.WalletTransactionEntity tx =
                    new com.yadony.api.payments.wallet.WalletTransactionEntity();
            tx.setAmount(amount.negate()); // débit stocké en négatif
            tx.setType(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED);
            tx.setCurrency(currency);
            return tx;
        }

        @Test
        void creditsWalletSetsRefundedAndAuditsWithGivenKey() {
            String key = "wallet-refund-noshow-" + bid.getId();
            when(walletTransactionRepository.findAllByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(java.util.List.of(commissionTx(new BigDecimal("12.00"))));

            service.refundCommissionToWallet(bid, travelerId, key);

            verify(walletService).credit(eq(travelerId), eq("EUR"), eq(new BigDecimal("12.00")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.REFUND),
                    eq("refund-" + bid.getId()), eq(key), eq(bid.getId()));
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REFUNDED);
            verify(bidRepo).save(bid);
            verify(auditService).log(eq("payment"), eq(bid.getId()), eq("COMMISSION_REFUNDED_TO_WALLET"),
                    eq(travelerId), any());
        }

        @Test
        void zeroAmountLine_isSkipped_butBidStillMarkedRefunded() {
            // Commission nulle (bid grille-only) : le collecteur pose une ligne à 0.
            // Rien à recréditer, mais le statut passe bien à REFUNDED.
            String key = "wallet-refund-cancel-" + bid.getId();
            when(walletTransactionRepository.findAllByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(java.util.List.of(commissionTx(BigDecimal.ZERO)));

            service.refundCommissionToWallet(bid, travelerId, key);

            verify(walletService, never()).credit(any(), any(), any(), any(), any(), any(), any());
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REFUNDED);
            verify(bidRepo).save(bid);
        }

        @Test
        void creditsWalletInOriginalTransactionCurrency_notAlwaysEur() {
            // Le remboursement doit créditer le wallet dans la MÊME devise que le
            // débit d'origine (CAD ici), jamais forcer EUR.
            String key = "wallet-refund-noshow-" + bid.getId();
            when(walletTransactionRepository.findAllByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(java.util.List.of(commissionTx(new BigDecimal("12.00"), "CAD")));

            service.refundCommissionToWallet(bid, travelerId, key);

            verify(walletService).credit(eq(travelerId), eq("CAD"), eq(new BigDecimal("12.00")),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.REFUND),
                    eq("refund-" + bid.getId()), eq(key), eq(bid.getId()));
            verify(walletService, never()).credit(eq(travelerId), eq("EUR"), any(), any(), any(), any(), any());
        }

        @Test
        void recreditsEveryLineInItsCurrency_whenCommissionWasSplitAcrossTwoWallets() {
            // Task 2 : une commission espèces peut créer DEUX lignes COMMISSION_DEDUCTED
            // (devise du colis + devise active). L'annulation doit recréditer chacune,
            // dans sa devise, avec une clé d'idempotence par devise.
            String key = "wallet-refund-cancel-" + bid.getId();
            var xof = commissionTx(new BigDecimal("600"), "XOF");
            var eur = commissionTx(new BigDecimal("0.69"), "EUR");
            when(walletTransactionRepository.findAllByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(java.util.List.of(xof, eur));

            service.refundCommissionToWallet(bid, travelerId, key);

            verify(walletService).credit(travelerId, "XOF", new BigDecimal("600"),
                    com.yadony.api.payments.wallet.WalletTransactionType.REFUND,
                    "refund-" + bid.getId(), key + "-XOF", bid.getId());
            verify(walletService).credit(travelerId, "EUR", new BigDecimal("0.69"),
                    com.yadony.api.payments.wallet.WalletTransactionType.REFUND,
                    "refund-" + bid.getId(), key + "-EUR", bid.getId());
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REFUNDED);
            verify(bidRepo).save(bid);
        }

        @Test
        void singleLine_keepsLegacyIdempotencyKey_unsuffixed() {
            // Une seule ligne : ne pas suffixer la clé, sinon les recrédits déjà émis
            // avant la répartition multidevise seraient rejoués (clé différente).
            String key = "k";
            when(walletTransactionRepository.findAllByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(java.util.List.of(commissionTx(new BigDecimal("12.00"), "EUR")));

            service.refundCommissionToWallet(bid, travelerId, key);

            verify(walletService).credit(travelerId, "EUR", new BigDecimal("12.00"),
                    com.yadony.api.payments.wallet.WalletTransactionType.REFUND,
                    "refund-" + bid.getId(), key, bid.getId());
        }

        @Test
        void noOpWhenAlreadyRefunded() {
            bid.setCommissionStatus(CommissionStatus.REFUNDED);

            service.refundCommissionToWallet(bid, travelerId, "k");

            verify(walletService, never()).credit(any(), anyString(), any(), any(), any(), any(), any());
            verify(bidRepo, never()).save(any());
        }

        @Test
        void noOpWhenStatusNotCharged() {
            bid.setCommissionStatus(CommissionStatus.FAILED);

            service.refundCommissionToWallet(bid, travelerId, "k");

            verify(walletService, never()).credit(any(), anyString(), any(), any(), any(), any(), any());
            verify(bidRepo, never()).save(any());
        }

        @Test
        void noOpWhenNoCommissionTransactionFound() {
            // Sécurité : sans tx COMMISSION_DEDUCTED pour ce couple (traveler, bid), pas de crédit.
            when(walletTransactionRepository.findAllByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(java.util.List.of());

            service.refundCommissionToWallet(bid, travelerId, "k");

            verify(walletService, never()).credit(any(), anyString(), any(), any(), any(), any(), any());
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.CHARGED); // inchangé
            // Bid classique : jamais de repli sur un fil de négociation.
            verify(walletTransactionRepository, never()).findAllByUserIdAndPaymentRefAndType(any(), any(), any());
            verifyNoInteractions(negotiationThreadRepository);
        }

        @Test
        void negotiatedBid_recreditsTheThreadCommissionLines_andMarksThreadRefunded() {
            // Bid matérialisé depuis un fil CASH : la commission a été débitée sur le FIL
            // (payment_ref = id du fil, bid_id NULL — WalletCommissionCollector#executeForNegotiation).
            UUID threadId = UUID.randomUUID();
            bid.setLinkedNegotiationThreadId(threadId);
            var thread = new com.yadony.api.requests.entity.NegotiationThreadEntity();
            ReflectionTestUtils.setField(thread, "id", threadId);
            thread.setCommissionStatus(CommissionStatus.CHARGED.name());
            when(negotiationThreadRepository.findById(threadId)).thenReturn(Optional.of(thread));
            String key = "wallet-refund-cancel-" + bid.getId();
            when(walletTransactionRepository.findAllByUserIdAndBidIdAndType(
                    travelerId, bid.getId(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(java.util.List.of());
            when(walletTransactionRepository.findAllByUserIdAndPaymentRefAndType(
                    travelerId, threadId.toString(), com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED))
                    .thenReturn(java.util.List.of(commissionTx(new BigDecimal("2945"), "XOF")));

            service.refundCommissionToWallet(bid, travelerId, key);

            verify(walletService).credit(travelerId, "XOF", new BigDecimal("2945"),
                    com.yadony.api.payments.wallet.WalletTransactionType.REFUND,
                    "refund-" + bid.getId(), key, bid.getId());
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.REFUNDED);
            assertThat(thread.getCommissionStatus()).isEqualTo(CommissionStatus.REFUNDED.name());
            verify(negotiationThreadRepository).save(thread);
        }

        @Test
        void negotiatedBid_alreadyRefunded_recreditsNothing() {
            bid.setLinkedNegotiationThreadId(UUID.randomUUID());
            bid.setCommissionStatus(CommissionStatus.REFUNDED);

            service.refundCommissionToWallet(bid, travelerId, "k");

            verify(walletService, never()).credit(any(), anyString(), any(), any(), any(), any(), any());
            verifyNoInteractions(walletTransactionRepository, negotiationThreadRepository);
        }
    }

    // ===================== saveCommissionMethod =====================

    @Nested
    class SaveCommissionMethod {

        private UUID userId;
        private UserEntity user;

        @BeforeEach
        void setup() {
            userId = UUID.randomUUID();
            user = new UserEntity();
            ReflectionTestUtils.setField(user, "id", userId);
            when(userRepo.findById(userId)).thenReturn(Optional.of(user));
        }

        private com.stripe.model.PaymentMethod pmWithCard() {
            com.stripe.model.PaymentMethod pm = mock(com.stripe.model.PaymentMethod.class);
            com.stripe.model.PaymentMethod.Card card = mock(com.stripe.model.PaymentMethod.Card.class);
            when(pm.getCard()).thenReturn(card);
            when(card.getBrand()).thenReturn("visa");
            when(card.getLast4()).thenReturn("4242");
            when(card.getExpMonth()).thenReturn(12L);
            when(card.getExpYear()).thenReturn(2030L);
            return pm;
        }

        @Test
        void savesCardFromRawPaymentMethodId() throws StripeException {
            com.stripe.model.PaymentMethod pm = pmWithCard();
            try (MockedStatic<com.stripe.model.PaymentMethod> pmStatic =
                    mockStatic(com.stripe.model.PaymentMethod.class)) {
                pmStatic.when(() -> com.stripe.model.PaymentMethod.retrieve("pm_abc")).thenReturn(pm);

                service.saveCommissionMethod(userId, "pm_abc");
            }
            assertThat(user.getCommissionPaymentMethodId()).isEqualTo("pm_abc");
            assertThat(user.getCommissionCardBrand()).isEqualTo("visa");
            assertThat(user.getCommissionCardLast4()).isEqualTo("4242");
            assertThat(user.getCommissionCardExpMonth()).isEqualTo(12);
            assertThat(user.getCommissionCardExpYear()).isEqualTo(2030);
            verify(userRepo).save(user);
            verify(events).publishEvent(new com.yadony.api.payments.events.PaymentMethodAddedEvent(userId));
        }

        @Test
        void resolvesPaymentMethodFromSetupIntent() throws StripeException {
            com.stripe.model.PaymentMethod pm = pmWithCard();
            SetupIntent si = mock(SetupIntent.class);
            when(si.getPaymentMethod()).thenReturn("pm_from_seti");
            try (MockedStatic<SetupIntent> siStatic = mockStatic(SetupIntent.class);
                 MockedStatic<com.stripe.model.PaymentMethod> pmStatic =
                         mockStatic(com.stripe.model.PaymentMethod.class)) {
                siStatic.when(() -> SetupIntent.retrieve("seti_123")).thenReturn(si);
                pmStatic.when(() -> com.stripe.model.PaymentMethod.retrieve("pm_from_seti")).thenReturn(pm);

                service.saveCommissionMethod(userId, "seti_123");
            }
            assertThat(user.getCommissionPaymentMethodId()).isEqualTo("pm_from_seti");
        }

        @Test
        void throwsWhenSetupIntentHasNoPaymentMethod() {
            SetupIntent si = mock(SetupIntent.class);
            when(si.getPaymentMethod()).thenReturn(null);
            try (MockedStatic<SetupIntent> siStatic = mockStatic(SetupIntent.class)) {
                siStatic.when(() -> SetupIntent.retrieve("seti_unconfirmed")).thenReturn(si);

                assertThatThrownBy(() -> service.saveCommissionMethod(userId, "seti_unconfirmed"))
                        .isInstanceOf(YadonyBusinessException.class);
            }
            verify(userRepo, never()).save(any());
        }

        @Test
        void throwsWhenPaymentMethodIsNotACard() throws StripeException {
            com.stripe.model.PaymentMethod pm = mock(com.stripe.model.PaymentMethod.class);
            when(pm.getCard()).thenReturn(null);
            try (MockedStatic<com.stripe.model.PaymentMethod> pmStatic =
                    mockStatic(com.stripe.model.PaymentMethod.class)) {
                pmStatic.when(() -> com.stripe.model.PaymentMethod.retrieve("pm_nocard")).thenReturn(pm);

                assertThatThrownBy(() -> service.saveCommissionMethod(userId, "pm_nocard"))
                        .isInstanceOf(YadonyBusinessException.class);
            }
            verify(userRepo, never()).save(any());
        }

        @Test
        void wrapsStripeExceptionAsRuntime() throws StripeException {
            try (MockedStatic<com.stripe.model.PaymentMethod> pmStatic =
                    mockStatic(com.stripe.model.PaymentMethod.class)) {
                pmStatic.when(() -> com.stripe.model.PaymentMethod.retrieve("pm_err"))
                        .thenThrow(mock(StripeException.class));

                assertThatThrownBy(() -> service.saveCommissionMethod(userId, "pm_err"))
                        .isInstanceOf(RuntimeException.class);
            }
        }
    }

    // ===================== acceptCashBid — gardes =====================

    @Nested
    class AcceptCashBidGuards {

        private BidEntity cashBid(UUID announcementId, BigDecimal weightKg) {
            BidEntity bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setAnnouncementId(announcementId);
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            bid.setWeightKg(weightKg);
            return bid;
        }

        private AnnouncementEntity cashAnnouncement(UUID id, UUID travelerId, BigDecimal availableKg) {
            AnnouncementEntity ann = new AnnouncementEntity();
            ReflectionTestUtils.setField(ann, "id", id);
            ann.setTravelerId(travelerId);
            ann.setAvailableKg(availableKg);
            ann.setPricePerKg(new BigDecimal("20.00"));
            ann.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));
            return ann;
        }

        @Test
        void throwsWhenBidNotFound() {
            UUID bidId = UUID.randomUUID();
            when(bidRepo.findByIdForUpdate(bidId)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.acceptCashBid(bidId, UUID.randomUUID(),
                    com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(YadonyBusinessException.class);
        }

        @Test
        void throwsWhenAnnouncementNotFound() {
            UUID announcementId = UUID.randomUUID();
            BidEntity bid = cashBid(announcementId, new BigDecimal("5"));
            when(bidRepo.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
            when(announcementRepo.findByIdForUpdate(announcementId)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.acceptCashBid(bid.getId(), UUID.randomUUID(),
                    com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(YadonyBusinessException.class);
        }

        @Test
        void throwsWhenBidPaymentMethodIsNotCash() {
            UUID travelerId = UUID.randomUUID();
            UUID announcementId = UUID.randomUUID();
            BidEntity bid = cashBid(announcementId, new BigDecimal("5"));
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.STRIPE); // pas cash
            AnnouncementEntity ann = cashAnnouncement(announcementId, travelerId, new BigDecimal("20"));
            when(bidRepo.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
            when(announcementRepo.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.acceptCashBid(bid.getId(), travelerId,
                    com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(
                            com.yadony.api.payments.cash.exception.InvalidPaymentMethodForAnnouncementException.class);
        }

        // Régression : findByIdForUpdate ne filtre que deleted_at. Sans garde de statut, le
        // voyageur forçait en ACCEPTED un bid annulé, refusé, expiré ou encore en négociation
        // (téléphone de l'expéditeur exposé). Le refus doit partir avant tout débit.
        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.EnumSource(value = BidStatus.class,
                names = {"CANCELLED", "REJECTED", "EXPIRED", "NEGOTIATING", "AWAITING_PAYMENT"})
        void rejectsBidThatIsNotPending_beforeAnyDebit(BidStatus status) {
            UUID travelerId = UUID.randomUUID();
            UUID announcementId = UUID.randomUUID();
            BidEntity bid = cashBid(announcementId, new BigDecimal("5"));
            bid.setStatus(status);
            AnnouncementEntity ann = cashAnnouncement(announcementId, travelerId, new BigDecimal("20"));
            when(bidRepo.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
            when(announcementRepo.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.acceptCashBid(bid.getId(), travelerId,
                    com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        assertThat(((YadonyBusinessException) e).getErrorCode()).isEqualTo("bid-not-pending");
                        assertThat(((YadonyBusinessException) e).getStatus())
                                .isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                    });
            assertThat(bid.getStatus()).isEqualTo(status);
            org.mockito.Mockito.verifyNoInteractions(walletService, promoService, events);
        }

        @Test
        void throwsWhenCapacityInsufficient() {
            UUID travelerId = UUID.randomUUID();
            UUID announcementId = UUID.randomUUID();
            BidEntity bid = cashBid(announcementId, new BigDecimal("30")); // > available
            AnnouncementEntity ann = cashAnnouncement(announcementId, travelerId, new BigDecimal("20"));
            when(bidRepo.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
            when(announcementRepo.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.acceptCashBid(bid.getId(), travelerId,
                    com.yadony.api.payments.cash.CommissionSource.WALLET_FIRST))
                    .isInstanceOf(YadonyBusinessException.class);
        }
    }

    // ===================== Code promo espèces =====================

    /**
     * Rachat du code promo d'un bid espèces : le taux réduit n'est accordé qu'avec un
     * enregistrement dans {@code promo_redemptions}, et seulement une fois la commission
     * réellement prélevée (portefeuille, carte, ou 3DS confirmé).
     */
    @Nested
    class PromoRedemption {

        private static final String CODE = "WELCOME05";
        private final UUID promoId = UUID.randomUUID();
        private UUID travelerId;
        private UserEntity traveler;
        private BidEntity bid;
        private AnnouncementEntity announcement;

        @BeforeEach
        void setup() {
            travelerId = UUID.randomUUID();
            UUID announcementId = UUID.randomUUID();
            traveler = userWithCard("visa", "4242", 12, 2028);
            ReflectionTestUtils.setField(traveler, "id", travelerId);
            lenient().when(userRepo.findById(travelerId)).thenReturn(Optional.of(traveler));
            lenient().when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(BigDecimal.ZERO);

            bid = new BidEntity();
            ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            bid.setWeightKg(new BigDecimal("5"));
            bid.setSenderId(UUID.randomUUID());
            bid.setAnnouncementId(announcementId);
            bid.setStatus(BidStatus.PENDING);
            bid.setPromoCode(CODE);
            lenient().when(bidRepo.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
            lenient().when(bidRepo.findById(bid.getId())).thenReturn(Optional.of(bid));

            announcement = new AnnouncementEntity();
            ReflectionTestUtils.setField(announcement, "id", announcementId);
            announcement.setTravelerId(travelerId);
            announcement.setAvailableKg(new BigDecimal("20"));
            announcement.setPricePerKg(new BigDecimal("20.00"));
            announcement.setAcceptedPaymentMethods(java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));
            lenient().when(announcementRepo.findByIdForUpdate(announcementId)).thenReturn(Optional.of(announcement));
            lenient().when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(announcement));

            // Taux promo : 12 % − 5 points = 7 % → 5 kg × 20 € × 7 % = 7,00 €.
            lenient().when(commissionRateResolver.resolve(any(), any(), eq(CODE), any(), any()))
                    .thenReturn(new BigDecimal("0.07"));
            lenient().when(promoService.lockForRedemption(CODE, bid.getSenderId(), bid.getId())).thenReturn(promoId);
            lenient().when(promoService.recordGrantedRedemption(any(), any(), any(), any()))
                    .thenAnswer(inv -> {
                        com.yadony.api.promo.PromoRedemptionEntity r = new com.yadony.api.promo.PromoRedemptionEntity();
                        r.setPromoCodeId(promoId);
                        r.setBidId(inv.getArgument(2));
                        return r;
                    });
        }

        private void walletCovers() {
            when(walletService.getBalanceForUpdate(travelerId, "EUR")).thenReturn(new BigDecimal("100"));
            lenient().when(walletTransactionRepository.existsByUserIdAndBidIdAndType(eq(travelerId), any(), any()))
                    .thenReturn(false);
        }

        private PaymentIntent pi(String id, String status) {
            PaymentIntent p = new PaymentIntent();
            p.setId(id);
            p.setStatus(status);
            p.setClientSecret(id + "_secret");
            return p;
        }

        @Test
        void quote_reportsPromoApplied_onlyWhenTheCodeValidated() {
            CashCommissionService.BidCommissionQuote q = service.quoteBidCommission(bid, announcement);
            assertThat(q.promoApplied()).isTrue();
            assertThat(q.commission()).isEqualByComparingTo("7.00");
            assertThat(bid.getCommissionRate()).isEqualByComparingTo("0.07");
        }

        @Test
        void wallet_withPromo_redeemsOnce_andStampsPromoCodeId() {
            walletCovers();

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            verify(walletService).debit(eq(travelerId), eq("EUR"), argThat(a -> a.compareTo(new BigDecimal("7.00")) == 0),
                    eq(com.yadony.api.payments.wallet.WalletTransactionType.COMMISSION_DEDUCTED), any());
            verify(promoService).lockForRedemption(CODE, bid.getSenderId(), bid.getId());
            verify(promoService, times(1)).recordGrantedRedemption(
                    eq(CODE), eq(bid.getSenderId()), eq(bid.getId()), argThat(r -> r.compareTo(new BigDecimal("0.07")) == 0));
            assertThat(bid.getPromoCodeId()).isEqualTo(promoId);
        }

        @Test
        void card_succeeded_redeemsOnce() {
            try (MockedStatic<PaymentIntent> p = mockStatic(PaymentIntent.class)) {
                p.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(pi("pi_promo_ok", "succeeded"));

                AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, CommissionSource.CARD);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            }
            verify(promoService, times(1)).recordGrantedRedemption(eq(CODE), eq(bid.getSenderId()), eq(bid.getId()), any());
            assertThat(bid.getPromoCodeId()).isEqualTo(promoId);
        }

        @Test
        void card_requires3ds_noRedeemBeforeConfirmation_oneAfter() {
            try (MockedStatic<PaymentIntent> p = mockStatic(PaymentIntent.class)) {
                p.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(pi("pi_promo_3ds", "requires_action"));
                p.when(() -> PaymentIntent.retrieve("pi_promo_3ds")).thenReturn(pi("pi_promo_3ds", "succeeded"));

                AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, CommissionSource.CARD);
                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.REQUIRES_3DS);
                verify(promoService, never()).recordGrantedRedemption(any(), any(), any(), any());
                // Le rattachement suit le taux figé, pour que la confirmation sache quoi racheter.
                assertThat(bid.getPromoCodeId()).isEqualTo(promoId);

                ConfirmAcceptanceResponse confirm = service.confirmCommissionAcceptance(bid.getId(), travelerId);
                assertThat(confirm.accepted()).isTrue();
            }
            verify(promoService, times(1)).recordGrantedRedemption(
                    eq(CODE), eq(bid.getSenderId()), eq(bid.getId()), argThat(r -> r.compareTo(new BigDecimal("0.07")) == 0));
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
        }

        @Test
        void card_3dsConfirmationFails_neverRedeems() {
            try (MockedStatic<PaymentIntent> p = mockStatic(PaymentIntent.class)) {
                p.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenReturn(pi("pi_promo_3ds_ko", "requires_action"));
                p.when(() -> PaymentIntent.retrieve("pi_promo_3ds_ko"))
                        .thenReturn(pi("pi_promo_3ds_ko", "requires_payment_method"));

                service.acceptCashBid(bid.getId(), travelerId, CommissionSource.CARD);
                ConfirmAcceptanceResponse confirm = service.confirmCommissionAcceptance(bid.getId(), travelerId);
                assertThat(confirm.accepted()).isFalse();
            }
            verify(promoService, never()).recordGrantedRedemption(any(), any(), any(), any());
        }

        @Test
        void wallet_insufficient_neverRedeems() {
            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.INSUFFICIENT_WALLET);
            verify(promoService, never()).recordGrantedRedemption(any(), any(), any(), any());
            assertThat(bid.getStatus()).isEqualTo(BidStatus.PENDING);
        }

        @Test
        void card_declined_failed_neverRedeems() {
            try (MockedStatic<PaymentIntent> p = mockStatic(PaymentIntent.class)) {
                p.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class), any(RequestOptions.class)))
                        .thenThrow(new CardException("declined", null, null, "card_declined", null, null, null, null));

                AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, CommissionSource.CARD);

                assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.FAILED);
            }
            assertThat(bid.getCommissionStatus()).isEqualTo(CommissionStatus.FAILED);
            verify(promoService, never()).recordGrantedRedemption(any(), any(), any(), any());
        }

        @Test
        void invalidPromo_fallsBackToFullRate_andNeverRedeems() {
            when(commissionRateResolver.resolve(any(), any(), eq(CODE), any(), any()))
                    .thenThrow(new YadonyBusinessException(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                            "promo-limit-reached", "Promo Limit Reached", "limite"));
            walletCovers();

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getCommissionRate()).isEqualByComparingTo("0.12");
            verify(walletService).debit(eq(travelerId), eq("EUR"), argThat(a -> a.compareTo(new BigDecimal("12.00")) == 0),
                    any(), any());
            verify(promoService, never()).lockForRedemption(any(), any(), any());
            verify(promoService, never()).recordGrantedRedemption(any(), any(), any(), any());
            assertThat(bid.getPromoCodeId()).isNull();
        }

        @Test
        void doubleAcceptance_redeemsOnlyOnce() {
            walletCovers();

            service.acceptCashBid(bid.getId(), travelerId, CommissionSource.WALLET_FIRST);
            AcceptBidResponse again = service.acceptCashBid(bid.getId(), travelerId, CommissionSource.WALLET_FIRST);

            assertThat(again.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            verify(promoService, times(1)).recordGrantedRedemption(any(), any(), any(), any());
            verify(walletService, times(1)).debit(any(), any(), any(), any(), any());
        }

        @Test
        void negotiatedBid_frozenRate_neverRedeems() {
            bid.setNegotiatedNetEur(new BigDecimal("45.00"));
            bid.setCommissionRate(new BigDecimal("0.10"));
            walletCovers();

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(service.quoteBidCommission(bid, announcement).promoApplied()).isFalse();
            verify(promoService, never()).lockForRedemption(any(), any(), any());
            verify(promoService, never()).recordGrantedRedemption(any(), any(), any(), any());
        }

        @Test
        void limitReachedUnderLock_failsBeforeAnyDebit_withRfc7807Code() {
            when(promoService.lockForRedemption(CODE, bid.getSenderId(), bid.getId()))
                    .thenThrow(new YadonyBusinessException(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                            "promo-limit-reached", "Promo Limit Reached", "limite"));

            assertThatThrownBy(() -> service.acceptCashBid(bid.getId(), travelerId, CommissionSource.WALLET_FIRST))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("promo-limit-reached"));

            verify(walletService, never()).debit(any(), any(), any(), any(), any());
            verify(promoService, never()).recordGrantedRedemption(any(), any(), any(), any());
            assertThat(bid.getStatus()).isEqualTo(BidStatus.PENDING);
        }

        @Test
        void alreadyChargedBid_keepsItsPromoBinding_withoutRecheckingLimits() {
            // Finalisation rejouée sur une commission déjà prise (webhook avant la
            // confirmation) : on n'oppose jamais une limite à un argent déjà prélevé.
            bid.setCommissionStatus(CommissionStatus.CHARGED);
            bid.setCommissionChargedVia(CommissionChargedVia.CARD);
            bid.setPromoCodeId(promoId);

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, CommissionSource.CARD);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            verify(promoService, never()).lockForRedemption(any(), any(), any());
            verify(promoService, times(1)).recordGrantedRedemption(eq(CODE), eq(bid.getSenderId()), eq(bid.getId()), any());
        }

        @Test
        void redemptionLost_promoDeleted_keepsAcceptance() {
            walletCovers();
            when(promoService.recordGrantedRedemption(any(), any(), any(), any())).thenReturn(null);

            AcceptBidResponse resp = service.acceptCashBid(bid.getId(), travelerId, CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
        }
    }

    /**
     * Parties du colis déduites du colis et du trajet simulés par chaque test (lecture préalable
     * au verrou, cf. CashCommissionService#acceptCashBid).
     */
    private void stubBidParties() {
        lenient().when(bidRepo.findPartiesById(any())).thenAnswer(inv -> {
            java.util.Optional<com.yadony.api.matching.BidEntity> bid = bidRepo.findByIdForUpdate(inv.getArgument(0));
            if (bid == null || bid.isEmpty()) {
                return java.util.Optional.empty();
            }
            java.util.Optional<com.yadony.api.matching.AnnouncementEntity> announcement =
                    announcementRepo.findByIdForUpdate(bid.get().getAnnouncementId());
            java.util.UUID travelerId = announcement == null || announcement.isEmpty() ? null
                    : announcement.get().getTravelerId();
            java.util.UUID senderId = bid.get().getSenderId();
            return java.util.Optional.of(new BidRepository.BidParties() {
                @Override public java.util.UUID getSenderId() { return senderId; }
                @Override public java.util.UUID getTravelerId() { return travelerId; }
            });
        });
    }
}

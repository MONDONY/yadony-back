package com.yadony.api.matching;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserBlockEntity;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.config.YadonyConfigProperties;
import com.yadony.api.favorites.FavoriteRepository;
import com.yadony.api.matching.dto.AnnouncementSearchResponse;
import com.yadony.api.matching.dto.SimilarAnnouncementResponse;
import com.yadony.api.matching.dto.UnmetCriterionDto;
import com.yadony.api.matching.ranking.TripRankingProperties;
import com.yadony.api.matching.ranking.TripScoreCalculator;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.currency.ActiveCurrencyResolver;
import com.yadony.api.payments.currency.ExchangeRateService;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Root;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Recherche de trajets en deux blocs (spec 2026-10-21-classement-annonces) : bloc 1 des
 * annonces exactes classées par score caché, bloc 2 des annonces du même trajet qui ratent
 * un critère souple, avec leurs écarts.
 *
 * <p>Ordre des appels {@code findAll} mockés : 1) annonces exactes (candidats ou page),
 * 2) vivier strict du bloc 2 quand il est calculé.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AnnouncementService.searchAnnouncements — classement en deux blocs")
class AnnouncementSearchRankingTest {

    @Mock private AnnouncementRepository announcementRepository;
    @Mock private BidRepository bidRepository;
    @Mock private UserRepository userRepository;
    @Mock private AuditService auditService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private PriceGridService priceGridService;
    @Mock private com.yadony.api.country.FlagService flagService;
    @Mock private com.yadony.api.common.StorageService storageService;
    @Mock private FavoriteRepository favoriteRepository;
    @Mock private ActiveCurrencyResolver activeCurrencyResolver;
    @Mock private ExchangeRateService exchangeRateService;
    @Mock private com.yadony.api.requests.repository.PackageRequestRepository packageRequestRepository;
    @Mock private com.yadony.api.requests.repository.NegotiationThreadRepository negotiationThreadRepository;
    @Mock private com.yadony.api.notifications.NotificationDispatcher notificationDispatcher;

    private AnnouncementService service;
    /** Interrupteur du regroupement : allumé par défaut dans ces tests, un test l'éteint avant init. */
    private boolean groupByCorridor = true;
    private TripScoreCalculator scoreCalculator;
    private com.yadony.api.likes.TripLikeService tripLikeService;
    private final Map<UUID, UserEntity> users = new HashMap<>();
    /** Annonces créées par le test : servies par {@code findAllById} (chargement de la page). */
    private final Map<UUID, AnnouncementEntity> announcements = new HashMap<>();
    /** Lectures de candidats ({@code findAll} ou {@code findRankingRows}), dans l'ordre des appels. */
    private final List<Read> reads = new ArrayList<>();

    private record Read(Specification<AnnouncementEntity> spec, Pageable pageable, boolean rows) {
    }
    private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

    @BeforeEach
    void init() {
        lenient().when(activeCurrencyResolver.resolveDisplay(any())).thenReturn("EUR");
        lenient().when(exchangeRateService.convert(any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(storageService.avatarUrl(any())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(bidRepository.countVisibleByAnnouncementIds(anyCollection())).thenReturn(List.of());
        stubFindAllById();
        lenient().when(userRepository.findAllById(any())).thenAnswer(inv -> {
            Iterable<UUID> ids = inv.getArgument(0);
            return StreamSupport.stream(ids.spliterator(), false)
                    .map(users::get).filter(java.util.Objects::nonNull).toList();
        });
        buildService();
    }

    /** Construit le service (réglages du classement compris) : repris tel quel pour changer l'interrupteur. */
    private void buildService() {
        YadonyConfigProperties config = new YadonyConfigProperties(null, null,
                new YadonyConfigProperties.Urgency(3), null);
        AnnouncementSearchMapper realMapper = new AnnouncementSearchMapper(
                userRepository, bidRepository, priceGridService, storageService,
                com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3));
        TripRankingProperties props = new TripRankingProperties(null, 0, 0, 0, 0, groupByCorridor);
        scoreCalculator = org.mockito.Mockito.spy(new TripScoreCalculator(props));
        tripLikeService = org.mockito.Mockito.mock(com.yadony.api.likes.TripLikeService.class);
        service = new AnnouncementService(
                announcementRepository, bidRepository, userRepository,
                auditService, eventPublisher, config,
                com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3),
                priceGridService, flagService,
                storageService, favoriteRepository, activeCurrencyResolver, exchangeRateService, realMapper,
                packageRequestRepository, negotiationThreadRepository, notificationDispatcher,
                mock(com.yadony.api.common.BlockVisibility.class),
                mock(AnnouncementViewService.class),
                mock(TravelerPayoutNetworksPort.class),
                props, scoreCalculator,
                mock(TravelerParcelsNetPort.class),
                org.mockito.Mockito.mock(com.yadony.api.matching.TransportModeGuard.class),
                tripLikeService);
    }

    // ─── Fabriques ────────────────────────────────────────────────────────────

    private static void setId(Object entity, UUID id) {
        try {
            Class<?> c = entity.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField("id");
                    f.setAccessible(true);
                    f.set(entity, id);
                    return;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Voyageur sans historique (fiabilité 0,8, note a priori). */
    private UserEntity traveler() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-" + UUID.randomUUID());
        u.getRoles().add(Role.TRAVELER);
        setId(u, UUID.randomUUID());
        users.put(u.getId(), u);
        return u;
    }

    /** Voyageur très fiable : 100 envois, 50 avis à 5. */
    private UserEntity greatTraveler() {
        UserEntity u = traveler();
        u.setTotalDeliveries(100);
        u.setAverageRating(new BigDecimal("5.0"));
        u.setRatingCount(50);
        return u;
    }

    /** Voyageur peu fiable : annulations et absences, espèces seules sur ses trajets. */
    private UserEntity badTraveler() {
        UserEntity u = traveler();
        u.setCancellationCount(5);
        u.setNoShowCount(3);
        return u;
    }

    private AnnouncementEntity trip(UserEntity t, int daysAhead) {
        AnnouncementEntity a = new AnnouncementEntity();
        setId(a, UUID.randomUUID());
        a.setTravelerId(t.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(TODAY.plusDays(daysAhead));
        a.setAvailableKg(BigDecimal.valueOf(20));
        a.setTotalKg(BigDecimal.valueOf(20));
        a.setPricePerKg(BigDecimal.valueOf(5));
        a.setPricePerKgEur(BigDecimal.valueOf(5));
        a.setCurrency("EUR");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("CDG");
        a.setPickupLat(BigDecimal.valueOf(49.009));
        a.setPickupLng(BigDecimal.valueOf(2.547));
        a.setDeliveryAddressLabel("DSS");
        a.setDeliveryLat(BigDecimal.valueOf(14.739));
        a.setDeliveryLng(BigDecimal.valueOf(-17.490));
        announcements.put(a.getId(), a);
        return a;
    }

    private List<AnnouncementEntity> trips(UserEntity t, int count, int daysAhead) {
        List<AnnouncementEntity> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            out.add(trip(t, daysAhead));
        }
        return out;
    }

    /**
     * Un trajet par voyageur distinct, de même qualité : le classement regroupe les trajets d'un même
     * voyageur sur un même corridor, donc des résultats séparés demandent des voyageurs séparés.
     */
    private List<AnnouncementEntity> tripsOfDistinctTravelers(int count, int daysAhead) {
        List<AnnouncementEntity> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            out.add(trip(traveler(), daysAhead));
        }
        return out;
    }

    private void stubFindAllById() {
        lenient().when(announcementRepository.findAllById(any())).thenAnswer(inv -> {
            Iterable<UUID> ids = inv.getArgument(0);
            return StreamSupport.stream(ids.spliterator(), false)
                    .map(announcements::get).filter(java.util.Objects::nonNull).toList();
        });
    }

    /** Change l'id d'une annonce déjà créée en gardant le registre à jour. */
    private void reId(AnnouncementEntity a, UUID id) {
        announcements.remove(a.getId());
        setId(a, id);
        announcements.put(id, a);
    }

    @SafeVarargs
    private void stubFindAll(List<AnnouncementEntity>... pages) {
        stubReads(java.util.Arrays.stream(pages).map(p -> (Page<AnnouncementEntity>) new PageImpl<>(p)).toList());
    }

    /**
     * Sert les lectures de candidats dans l'ordre des appels, qu'elles passent par
     * {@code findAll} (page SQL des tris manuels et du compteur) ou par {@code findRankingRows}
     * (projection du score et du vivier du bloc 2). La dernière réponse se répète, comme
     * {@code thenReturn}.
     */
    private void stubReads(List<Page<AnnouncementEntity>> pages) {
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Supplier<Page<AnnouncementEntity>> nextPage =
                () -> pages.get(Math.min(next.getAndIncrement(), pages.size() - 1));
        lenient().when(announcementRepository.findAll(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                .thenAnswer(inv -> {
                    reads.add(new Read(inv.getArgument(0), inv.getArgument(1), false));
                    return nextPage.get();
                });
        lenient().when(announcementRepository.findRankingRows(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                .thenAnswer(inv -> {
                    reads.add(new Read(inv.getArgument(0), inv.getArgument(1), true));
                    return nextPage.get().getContent().stream().map(RankingRow::of).toList();
                });
    }

    /** Paramètres de recherche, null = absent. */
    private final class Q {
        String dep = "Paris", arr = "Dakar", sortBy, sortDir = "asc", viewer;
        LocalDate from, to;
        BigDecimal minKg, maxPrice, minRating;
        Boolean kyc;
        Set<PaymentMethod> payments = Set.of();
        boolean includeFull;
        /** Recherche publique anonyme (PublicAnnouncementSearchService) : ni bloc 2 ni conversions. */
        boolean publicView;
        Pageable pageable = PageRequest.of(0, 20);

        TripSearchPage<AnnouncementSearchResponse> run() {
            Page<AnnouncementSearchResponse> page = service.searchAnnouncements(
                    dep, arr, from, to, minKg, null, maxPrice, minRating, null, null,
                    null, kyc, null, null, null, null,
                    sortBy, sortDir, pageable, viewer, null,
                    new AnnouncementSearchExtras(null, payments, includeFull, publicView));
            assertThat(page).isInstanceOf(TripSearchPage.class);
            return (TripSearchPage<AnnouncementSearchResponse>) page;
        }
    }

    private static List<UUID> ids(Page<AnnouncementSearchResponse> page) {
        return page.getContent().stream().map(AnnouncementSearchResponse::id).toList();
    }

    private static List<UUID> similarIds(TripSearchPage<AnnouncementSearchResponse> page) {
        return page.similarAnnouncements().stream().map(s -> s.announcement().id()).toList();
    }

    /** Toutes les Specifications des lectures de candidats, dans l'ordre des appels. */
    private List<Specification<AnnouncementEntity>> capturedSpecs(int calls) {
        assertThat(reads).hasSize(calls);
        return reads.stream().map(Read::spec).toList();
    }

    /** Exécute une Specification sur des mocks Criteria pour savoir quels filtres elle porte. */
    private record Probe(Root<AnnouncementEntity> root, CriteriaQuery<?> query, CriteriaBuilder cb) {
        @SuppressWarnings("unchecked")
        static Probe of(Specification<AnnouncementEntity> spec) {
            Root<AnnouncementEntity> root = mock(Root.class, RETURNS_DEEP_STUBS);
            CriteriaQuery<?> query = mock(CriteriaQuery.class, RETURNS_DEEP_STUBS);
            CriteriaBuilder cb = mock(CriteriaBuilder.class, RETURNS_DEEP_STUBS);
            spec.toPredicate(root, query, cb);
            return new Probe(root, query, cb);
        }
    }

    // ─── Bloc 1 : ordre par score ─────────────────────────────────────────────

    @Test
    @DisplayName("tri par défaut : le score passe devant la date de départ")
    void exactSortedByScore_notByDate() {
        AnnouncementEntity soonBad = trip(badTraveler(), 2);
        soonBad.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.CASH));
        AnnouncementEntity laterGreat = trip(greatTraveler(), 20);
        // La base renvoie les candidats par date de départ : le bon voyageur arrive second.
        stubFindAll(List.of(soonBad, laterGreat));
        Q q = new Q();
        q.dep = null;
        q.arr = null;

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(ids(page)).containsExactly(laterGreat.getId(), soonBad.getId());
        assertThat(page.getTotalElements()).isEqualTo(2);
        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(announcementRepository).findRankingRows(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), pageable.capture());
        // Sans aucune ville : plafond maxCandidatesWithoutCity (300), pas maxCandidates.
        assertThat(pageable.getValue().getPageSize()).isEqualTo(300);
        assertThat(pageable.getValue().getSort().getOrderFor("departureDate")).isNotNull();
        assertThat(pageable.getValue().getSort().getOrderFor("travelerIsPro")).isNull();
    }

    @Test
    @DisplayName("j'aime : à qualité égale, le trajet à 15 j'aime sort avant celui à 0, même avec un id plus grand")
    void likes_breakTieInFavourOfLikedTrip() {
        AnnouncementEntity none = trip(traveler(), 11);
        AnnouncementEntity liked = trip(traveler(), 11);
        reId(none, UUID.fromString("00000000-0000-0000-0000-000000000001"));
        reId(liked, UUID.fromString("00000000-0000-0000-0000-000000000002"));
        stubFindAll(List.of(none, liked));
        when(tripLikeService.countsFor(any())).thenReturn(Map.of(liked.getId(), 15L));

        TripSearchPage<AnnouncementSearchResponse> page = new Q().run();

        assertThat(ids(page)).containsExactly(liked.getId(), none.getId());
    }

    @Test
    @DisplayName("j'aime : sans j'aime, l'id départage toujours")
    void withoutLikes_idStillBreaksTies() {
        AnnouncementEntity a = trip(traveler(), 11);
        AnnouncementEntity b = trip(traveler(), 11);
        reId(a, UUID.fromString("00000000-0000-0000-0000-000000000009"));
        reId(b, UUID.fromString("00000000-0000-0000-0000-000000000003"));
        stubFindAll(List.of(a, b));

        TripSearchPage<AnnouncementSearchResponse> page = new Q().run();

        assertThat(ids(page)).containsExactly(b.getId(), a.getId());
    }

    @Test
    @DisplayName("j'aime : le premier countsFor reçoit les identifiants des candidats")
    @SuppressWarnings("unchecked")
    void likes_countsForCalledOverCandidatesIds() {
        UserEntity t = traveler();
        AnnouncementEntity a = trip(t, 11);
        AnnouncementEntity b = trip(t, 12);
        stubFindAll(List.of(a, b));
        ArgumentCaptor<java.util.Collection<UUID>> captor = ArgumentCaptor.forClass(java.util.Collection.class);

        new Q().run();

        // Un appel pour le classement (les deux candidats) ; les suivants servent l'affichage.
        verify(tripLikeService, atLeastOnce()).countsFor(captor.capture());
        assertThat(captor.getAllValues().get(0)).containsExactlyInAnyOrder(a.getId(), b.getId());
    }

    @Test
    @DisplayName("score avec une ville : plafond maxCandidates (1000)")
    void scoreWithCity_usesMaxCandidates() {
        stubFindAll(tripsOfDistinctTravelers(7, 11));
        Q q = new Q();

        q.run();

        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(announcementRepository).findRankingRows(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), pageable.capture());
        assertThat(pageable.getValue().getPageSize()).isEqualTo(1000);
    }

    @Test
    @DisplayName("score : découpe la page demandée dans le classement complet")
    void exactSortedByScore_slicesRequestedPage() {
        AnnouncementEntity a = trip(badTraveler(), 2);
        AnnouncementEntity b = trip(traveler(), 5);
        AnnouncementEntity c = trip(greatTraveler(), 9);
        stubFindAll(List.of(a, b, c));
        Q q = new Q();
        q.dep = null;
        q.arr = null;
        q.pageable = PageRequest.of(1, 2);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(ids(page)).containsExactly(a.getId());
        assertThat(page.getTotalElements()).isEqualTo(3);
    }

    @Test
    @DisplayName("un voyageur Pro ne devance plus un trajet mieux classé")
    void proTraveler_doesNotOutrankBetterScore() {
        AnnouncementEntity pro = trip(badTraveler(), 15);
        pro.setTravelerIsPro(true);
        AnnouncementEntity better = trip(greatTraveler(), 15);
        stubFindAll(List.of(pro, better));
        Q q = new Q();
        q.dep = null;
        q.arr = null;

        assertThat(ids(q.run())).containsExactly(better.getId(), pro.getId());
    }

    // ─── Bloc 2 : déclenchement ───────────────────────────────────────────────

    @Test
    @DisplayName("6 annonces exactes → bloc 2 avec l'écart de date")
    void sixExact_returnsSimilarBlock() {
        List<AnnouncementEntity> exact = tripsOfDistinctTravelers(6, 11);
        AnnouncementEntity offDate = trip(traveler(), 20);
        List<AnnouncementEntity> pool = new ArrayList<>(exact);
        pool.add(offDate);
        stubFindAll(exact, pool);
        Q q = new Q();
        q.from = TODAY.plusDays(10);
        q.to = TODAY.plusDays(12);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getContent()).hasSize(6);
        assertThat(similarIds(page)).containsExactly(offDate.getId());
        assertThat(page.similarAnnouncements().get(0).unmet())
                .containsExactly(new UnmetCriterionDto("DATE", TODAY.plusDays(12).toString(),
                        TODAY.plusDays(20).toString()));
    }

    @Test
    @DisplayName("7 annonces exactes → pas de bloc 2, pas de requête du vivier")
    void sevenExact_noSimilarBlock() {
        stubFindAll(tripsOfDistinctTravelers(7, 11));
        Q q = new Q();
        q.from = TODAY.plusDays(10);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getContent()).hasSize(7);
        assertThat(page.similarAnnouncements()).isEmpty();
        assertThat(reads).hasSize(1);
    }

    @Test
    @DisplayName("recherche publique : 6 exactes avec ville → ni bloc 2 ni lecture du vivier")
    void publicView_sixExactWithCity_noSimilarBlock() {
        UserEntity t = traveler();
        List<AnnouncementEntity> exact = trips(t, 6, 11);
        List<AnnouncementEntity> pool = new ArrayList<>(exact);
        pool.add(trip(t, 20));
        stubFindAll(exact, pool);
        Q q = new Q();
        q.from = TODAY.plusDays(10);
        q.to = TODAY.plusDays(12);
        q.sortBy = "date";
        q.publicView = true;

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getContent()).hasSize(6);
        assertThat(page.similarAnnouncements()).isEmpty();
        // Une seule lecture : la page. Ni vivier du bloc 2 (jusqu'à 1000 lignes), ni relecture
        // des exactes, ni chargement de voyageurs pour lui.
        assertThat(reads).hasSize(1);
        verify(announcementRepository, never()).findRankingRows(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class));
    }

    @Test
    @DisplayName("même recherche sans le drapeau public → bloc 2 calculé comme avant")
    void withoutPublicView_sixExactWithCity_similarBlockUnchanged() {
        UserEntity t = traveler();
        List<AnnouncementEntity> exact = trips(t, 6, 11);
        AnnouncementEntity offDate = trip(t, 20);
        List<AnnouncementEntity> pool = new ArrayList<>(exact);
        pool.add(offDate);
        stubFindAll(exact, pool);
        Q q = new Q();
        q.from = TODAY.plusDays(10);
        q.to = TODAY.plusDays(12);
        q.sortBy = "date";

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(similarIds(page)).containsExactly(offDate.getId());
        assertThat(reads).hasSize(2);
    }

    @Test
    @DisplayName("recherche publique : aucune conversion de devise, champs convertis absents")
    void publicView_skipsCurrencyConversions() {
        AnnouncementEntity xof = trip(traveler(), 11);
        xof.setCurrency("XOF");
        xof.setPricePerKg(BigDecimal.valueOf(5000));
        when(priceGridService.displayPrice(any(), any())).thenReturn(BigDecimal.valueOf(5600));
        stubFindAll(List.of(xof));
        Q q = new Q();
        q.sortBy = "date";
        q.publicView = true;

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        verify(exchangeRateService, never()).convert(any(), any(), any());
        AnnouncementSearchResponse r = page.getContent().get(0);
        assertThat(r.pricePerKgDisplay()).isEqualByComparingTo("5600");
        assertThat(r.currency()).isEqualTo("XOF");
        assertThat(r.convertedPricePerKg()).isNull();
        assertThat(r.convertedCurrency()).isNull();
        assertThat(r.pricePerKgDisplayConverted()).isNull();
    }

    @Test
    @DisplayName("sans le drapeau public → conversions inchangées")
    void withoutPublicView_convertsAsBefore() {
        AnnouncementEntity xof = trip(traveler(), 11);
        xof.setCurrency("XOF");
        xof.setPricePerKg(BigDecimal.valueOf(5000));
        when(priceGridService.displayPrice(any(), any())).thenReturn(BigDecimal.valueOf(5600));
        stubFindAll(List.of(xof));
        Q q = new Q();
        q.sortBy = "date";

        AnnouncementSearchResponse r = q.run().getContent().get(0);

        verify(exchangeRateService, atLeastOnce()).convert(any(), eq("XOF"), eq("EUR"));
        assertThat(r.convertedCurrency()).isEqualTo("EUR");
        assertThat(r.pricePerKgDisplayConverted()).isEqualByComparingTo("5600");
    }

    @Test
    @DisplayName("page 2 → pas de bloc 2")
    void similarBlock_onlyOnFirstPage() {
        stubFindAll(tripsOfDistinctTravelers(3, 11));
        Q q = new Q();
        q.from = TODAY.plusDays(10);
        q.pageable = PageRequest.of(1, 2);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getContent()).hasSize(1);
        assertThat(page.similarAnnouncements()).isEmpty();
        assertThat(reads).hasSize(1);
    }

    @Test
    @DisplayName("bloc 2 plafonné à 20 annonces")
    void similarBlock_cappedAt20() {
        stubFindAll(List.of(), tripsOfDistinctTravelers(25, 30));
        Q q = new Q();
        q.to = TODAY.plusDays(10);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getContent()).isEmpty();
        assertThat(page.similarAnnouncements()).hasSize(20);
        assertThat(page.similarAnnouncements()).allSatisfy(s -> assertThat(s.unmet()).isNotEmpty());
    }

    @Test
    @DisplayName("bloc 2 : moins d'écarts d'abord, même devant un meilleur score")
    void similarBlock_orderedByFewerMisses() {
        AnnouncementEntity twoMisses = trip(greatTraveler(), 30);
        twoMisses.setAvailableKg(BigDecimal.valueOf(3));
        AnnouncementEntity oneMiss = trip(badTraveler(), 30);
        stubFindAll(List.of(), List.of(twoMisses, oneMiss));
        Q q = new Q();
        q.to = TODAY.plusDays(10);
        q.minKg = BigDecimal.valueOf(8);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(similarIds(page)).containsExactly(oneMiss.getId(), twoMisses.getId());
        assertThat(page.similarAnnouncements().get(1).unmet()).extracting(UnmetCriterionDto::code)
                .containsExactly("DATE", "AVAILABLE_KG");
    }

    @Test
    @DisplayName("aucune ville → pas de bloc 2")
    void noCity_noSimilarBlock() {
        stubFindAll(List.of());
        Q q = new Q();
        q.dep = null;
        q.arr = "  ";
        q.to = TODAY.plusDays(10);

        assertThat(q.run().similarAnnouncements()).isEmpty();
        assertThat(reads).hasSize(1);
    }

    @Test
    @DisplayName("une ville suffit à déclencher le bloc 2")
    void oneCity_triggersSimilarBlock() {
        AnnouncementEntity offDate = trip(traveler(), 30);
        stubFindAll(List.of(), List.of(offDate));
        Q q = new Q();
        q.arr = null;
        q.to = TODAY.plusDays(10);

        assertThat(similarIds(q.run())).containsExactly(offDate.getId());
    }

    // ─── Filtres stricts : jamais relâchés dans le bloc 2 ────────────────────

    @Test
    @DisplayName("kycVerifiedOnly reste strict dans le vivier du bloc 2 ; les dates, elles, sont relâchées")
    void kycVerifiedOnly_staysStrict() {
        stubFindAll(List.of(), List.of());
        Q q = new Q();
        q.kyc = true;
        q.from = TODAY.plusDays(10);

        q.run();

        Probe pool = Probe.of(capturedSpecs(2).get(1));
        verify(pool.cb(), atLeastOnce()).equal(any(Expression.class), eq(KycStatus.VERIFIED));
        // Date saisie relâchée : seule reste la borne « pas encore parti » (aujourd'hui).
        verify(pool.cb(), never()).greaterThanOrEqualTo(any(Expression.class), eq(TODAY.plusDays(10)));
        Probe exact = Probe.of(capturedSpecs(2).get(0));
        verify(exact.root(), atLeastOnce()).get("departureDate");
    }

    @Test
    @DisplayName("maxPricePerKg reste strict dans le vivier du bloc 2")
    void maxPricePerKg_staysStrict() {
        when(exchangeRateService.toEurPivot(BigDecimal.TEN, "EUR")).thenReturn(BigDecimal.TEN);
        stubFindAll(List.of(), List.of());
        Q q = new Q();
        q.maxPrice = BigDecimal.TEN;

        q.run();

        Probe pool = Probe.of(capturedSpecs(2).get(1));
        verify(pool.root(), atLeastOnce()).get("pricePerKgEur");
    }

    @Test
    @DisplayName("le filtre moyens de paiement reste strict dans le vivier du bloc 2")
    void paymentMethods_staysStrict() {
        stubFindAll(List.of(), List.of());
        Q q = new Q();
        q.payments = Set.of(PaymentMethod.CASH);

        q.run();

        Probe pool = Probe.of(capturedSpecs(2).get(1));
        verify(pool.root(), atLeastOnce()).get("acceptedPaymentMethods");
    }

    @Test
    @DisplayName("le vivier du bloc 2 exclut les voyageurs bloqués (dans les deux sens)")
    void similarBlock_excludesBlockedTravelers() {
        UserEntity viewer = traveler();
        when(userRepository.findByFirebaseUid(viewer.getFirebaseUid())).thenReturn(Optional.of(viewer));
        stubFindAll(List.of(), List.of());
        Q q = new Q();
        q.viewer = viewer.getFirebaseUid();
        q.to = TODAY.plusDays(10);

        q.run();

        Probe pool = Probe.of(capturedSpecs(2).get(1));
        verify(pool.query().subquery(UUID.class), times(2)).from(UserBlockEntity.class);
    }

    // ─── Tri manuel ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("tri par prix : remplace le score dans chaque bloc, les blocs restent séparés")
    void manualPriceSort_keepsBlocksSeparated() {
        UserEntity t = traveler();
        AnnouncementEntity exact = trip(t, 11);
        exact.setPricePerKgEur(BigDecimal.valueOf(20));
        AnnouncementEntity dear = trip(greatTraveler(), 30);
        dear.setPricePerKgEur(BigDecimal.valueOf(9));
        AnnouncementEntity cheap = trip(t, 30);
        cheap.setPricePerKgEur(BigDecimal.valueOf(3));
        stubFindAll(List.of(exact), List.of(exact, dear, cheap));
        Q q = new Q();
        q.sortBy = "price";
        q.to = TODAY.plusDays(12);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(ids(page)).containsExactly(exact.getId());
        assertThat(similarIds(page)).containsExactly(cheap.getId(), dear.getId());
        // Page exacte triée en SQL, puis vivier du bloc 2 en lignes légères.
        assertThat(reads).extracting(Read::rows).containsExactly(false, true);
        // Tri porté par la spécification (trajets au m³ après ceux au kilo) : Pageable non trié.
        // L'ordre réel est asserté contre la base par AnnouncementBoatSearchIT#priceSort_pivotLeads_gpProBreaksTies_thenId_perM3Last_inBothDirections.
        assertThat(reads.get(0).pageable().getSort().isUnsorted()).isTrue();
    }

    @Test
    @DisplayName("tri par date décroissante dans le bloc 2")
    void manualDateSortDesc_ordersSimilarBlock() {
        UserEntity t = traveler();
        AnnouncementEntity d30 = trip(t, 30);
        AnnouncementEntity d40 = trip(t, 40);
        stubFindAll(List.of(), List.of(d30, d40));
        Q q = new Q();
        q.sortBy = "date";
        q.sortDir = "desc";
        q.to = TODAY.plusDays(12);

        assertThat(similarIds(q.run())).containsExactly(d40.getId(), d30.getId());
    }

    @Test
    @DisplayName("tri par date : les exactes absentes de la page sont relues pour être exclues du bloc 2")
    void manualDateSort_exactNotOnPage_excludedFromSimilar() {
        UserEntity t = traveler();
        AnnouncementEntity e1 = trip(t, 11);
        AnnouncementEntity e2 = trip(t, 11);
        AnnouncementEntity e3 = trip(t, 11);
        AnnouncementEntity offDate = trip(t, 30);
        // Page de taille 2 : e3 n'est pas sur la page.
        stubReads(List.of(
                new PageImpl<>(List.of(e1, e2), PageRequest.of(0, 2), 3),
                new PageImpl<>(List.of(e1, e2, e3)),
                new PageImpl<>(List.of(e1, e2, e3, offDate))));
        Q q = new Q();
        q.sortBy = "date";
        q.to = TODAY.plusDays(12);
        q.pageable = PageRequest.of(0, 2);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getTotalElements()).isEqualTo(3);
        assertThat(similarIds(page)).containsExactly(offDate.getId());
    }

    // ─── Robustesse ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("voyageur sans note, ou introuvable → aucun NPE, écart MIN_RATING")
    void travelerWithoutRating_noNpe() {
        AnnouncementEntity unrated = trip(traveler(), 11);
        UserEntity ghost = new UserEntity();
        setId(ghost, UUID.randomUUID()); // absent du dépôt
        AnnouncementEntity orphan = trip(ghost, 11);
        stubFindAll(List.of(), List.of(unrated, orphan));
        Q q = new Q();
        q.minRating = new BigDecimal("4");

        List<TripSearchPage<AnnouncementSearchResponse>> holder = new ArrayList<>();
        assertThatNoException().isThrownBy(() -> holder.add(q.run()));
        TripSearchPage<AnnouncementSearchResponse> page = holder.get(0);
        assertThat(page.similarAnnouncements()).hasSize(2);
        assertThat(page.similarAnnouncements()).flatExtracting(SimilarAnnouncementResponse::unmet)
                .containsOnly(new UnmetCriterionDto("MIN_RATING", "4", ""));
    }

    @Test
    @DisplayName("includeFull : trajets complets après les réservables, chacun classé par score")
    void includeFull_fullTripsAfterBookable() {
        AnnouncementEntity fullGreat = trip(greatTraveler(), 5);
        fullGreat.setStatus(AnnouncementStatus.FULL);
        AnnouncementEntity bookableBad = trip(badTraveler(), 5);
        AnnouncementEntity bookableGreat = trip(greatTraveler(), 5);
        stubFindAll(List.of(bookableBad, bookableGreat, fullGreat));
        when(announcementRepository.countSeriesGroups(ArgumentMatchers.<Specification<AnnouncementEntity>>any())).thenReturn(2L);
        Q q = new Q();
        q.dep = null;
        q.arr = null;
        q.includeFull = true;

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(ids(page)).containsExactly(bookableGreat.getId(), bookableBad.getId(), fullGreat.getId());
        assertThat(page.bookableElements()).isEqualTo(2L);
        assertThat(page.getTotalElements()).isEqualTo(3);
    }

    @Test
    @DisplayName("includeFull : le bloc 2 ne compte que les réservables exactes et ne contient que des ACTIVE")
    void includeFull_similarBlockBasedOnBookableOnly() {
        UserEntity t = traveler();
        AnnouncementEntity bookable = trip(t, 11);
        AnnouncementEntity offDate = trip(t, 30);
        stubFindAll(List.of(bookable), List.of(bookable, offDate));
        when(announcementRepository.countSeriesGroups(ArgumentMatchers.<Specification<AnnouncementEntity>>any())).thenReturn(1L);
        Q q = new Q();
        q.includeFull = true;
        q.to = TODAY.plusDays(12);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(similarIds(page)).containsExactly(offDate.getId());
        assertThat(page.bookableElements()).isEqualTo(1L);
    }

    @Test
    @DisplayName("sans includeFull : bookableElements absent")
    void withoutIncludeFull_bookableElementsNull() {
        stubFindAll(List.of());
        Q q = new Q();
        q.dep = null;
        q.arr = null;

        assertThat(q.run().bookableElements()).isNull();
    }

    // ─── Appel compteur (size <= 1) ───────────────────────────────────────────

    @Test
    @DisplayName("appel compteur size=1 : chemin SQL simple, ni score ni bloc 2, total exact")
    void counterCall_sizeOne_skipsScoringAndSimilarBlock() {
        UserEntity t = traveler();
        AnnouncementEntity e1 = trip(t, 11);
        when(announcementRepository.findAll(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(e1), PageRequest.of(0, 1), 3));
        when(announcementRepository.countSeriesGroups(ArgumentMatchers.<Specification<AnnouncementEntity>>any()))
                .thenReturn(3L);
        Q q = new Q();
        q.to = TODAY.plusDays(12);
        q.pageable = PageRequest.of(0, 1);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getTotalElements()).isEqualTo(3);
        assertThat(ids(page)).containsExactly(e1.getId());
        assertThat(page.similarAnnouncements()).isEmpty();
        assertThat(page.bookableElements()).isNull();
        // Une seule lecture, de la taille demandée, triée par date en SQL.
        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(announcementRepository, times(1)).findAll(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any(), pageable.capture());
        assertThat(pageable.getValue().getPageSize()).isEqualTo(1);
        assertThat(pageable.getValue().getSort()).extracting(o -> o.getProperty())
                .containsExactly("departureDate", "travelerIsGpPro", "id");
        verify(scoreCalculator, never()).score(any(), ArgumentMatchers.anyBoolean(),
                ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
        verify(scoreCalculator, never()).score(any(), ArgumentMatchers.anyBoolean(),
                ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
        // Seul le voyageur de la ligne servie est lu, jamais un lot de candidats.
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Iterable<UUID>> travelerIds = ArgumentCaptor.forClass(Iterable.class);
        verify(userRepository, atLeastOnce()).findAllById(travelerIds.capture());
        assertThat(travelerIds.getAllValues()).allSatisfy(ids -> assertThat(ids).hasSizeLessThanOrEqualTo(1));
    }

    @Test
    @DisplayName("appel compteur size=1 avec includeFull : bookableElements et total comptés par série, pas de bloc 2")
    void counterCall_includeFull_keepsBookableCount() {
        AnnouncementEntity e1 = trip(traveler(), 11);
        when(announcementRepository.findAll(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(e1), PageRequest.of(0, 1), 4));
        when(announcementRepository.countSeriesGroups(ArgumentMatchers.<Specification<AnnouncementEntity>>any())).thenReturn(2L);
        Q q = new Q();
        q.includeFull = true;
        q.pageable = PageRequest.of(0, 1);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        // Les deux comptages passent par le même stub : total et réservables valent tous deux 2.
        assertThat(page.getTotalElements()).isEqualTo(2);
        assertThat(page.bookableElements()).isEqualTo(2L);
        assertThat(page.similarAnnouncements()).isEmpty();
        verify(announcementRepository, times(1)).findAll(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class));
        verify(scoreCalculator, never()).score(any(), ArgumentMatchers.anyBoolean(),
                ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
        verify(scoreCalculator, never()).score(any(), ArgumentMatchers.anyBoolean(),
                ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
    }

    @Test
    @DisplayName("appel compteur size=1 avec tri par prix : le chemin SQL trié par la spécification est gardé")
    void counterCall_priceSort_keepsSqlPathWithSpecificationSort_pageableUnsorted() {
        stubFindAll(List.of());
        Q q = new Q();
        q.sortBy = "price";
        q.pageable = PageRequest.of(0, 1);

        q.run();

        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(announcementRepository, times(1)).findAll(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any(), pageable.capture());
        // Le tri par prix reste appliqué, porté par la spécification : Pageable non trié
        // (l'ordre réel est asserté par AnnouncementBoatSearchIT#priceSort_pivotLeads_gpProBreaksTies_thenId_perM3Last_inBothDirections).
        assertThat(pageable.getValue().getSort().isUnsorted()).isTrue();
    }

    // ─── Bloc 2 : trajets déjà partis ─────────────────────────────────────────

    @Test
    @DisplayName("le vivier du bloc 2 exclut les trajets déjà partis (départ >= aujourd'hui UTC)")
    void similarBlock_excludesDepartedTrips() {
        stubFindAll(List.of(), List.of());
        Q q = new Q();
        q.to = TODAY.plusDays(10);

        q.run();

        Probe pool = Probe.of(capturedSpecs(2).get(1));
        verify(pool.cb()).greaterThanOrEqualTo(any(Expression.class), eq(TODAY));
    }

    // ─── Bloc 2 : départage GP Pro du tri manuel ──────────────────────────────

    @Test
    @DisplayName("tri manuel du bloc 2 : à date égale, le voyageur GP Pro passe avant (asc et desc)")
    void manualSort_similarBlock_gpProTieBreak() {
        for (String dir : List.of("asc", "desc")) {
            org.mockito.Mockito.reset(announcementRepository);
            stubFindAllById();
            UserEntity t = traveler();
            AnnouncementEntity plain = trip(t, 30);
            reId(plain, new UUID(0, 1));
            AnnouncementEntity gpPro = trip(t, 30);
            reId(gpPro, new UUID(0, 2));
            gpPro.setTravelerIsGpPro(true);
            stubFindAll(List.of(), List.of(plain, gpPro));
            Q q = new Q();
            q.sortBy = "date";
            q.sortDir = dir;
            q.to = TODAY.plusDays(12);

            assertThat(similarIds(q.run())).as(dir).containsExactly(gpPro.getId(), plain.getId());
        }
    }

    // ─── Séries de trajets récurrents : une carte par série ───────────────────

    @Test
    @DisplayName("série : une seule carte, la prochaine date, avec les autres dates par ordre croissant")
    void series_oneCardWithOtherDates() {
        UserEntity pro = traveler();
        AnnouncementEntity d3 = trip(pro, 19);
        AnnouncementEntity d1 = trip(pro, 5);
        AnnouncementEntity d2 = trip(pro, 12);
        AnnouncementEntity other = trip(traveler(), 6);
        stubFindAll(List.of(d1, other, d2, d3));
        Q q = new Q();

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getContent()).hasSize(2);
        assertThat(page.getTotalElements()).isEqualTo(2);
        AnnouncementSearchResponse card = page.getContent().stream()
                .filter(r -> r.id().equals(d1.getId())).findFirst().orElseThrow();
        assertThat(card.otherDates()).extracting(d -> d.announcementId()).containsExactly(d2.getId(), d3.getId());
        assertThat(card.otherDates()).extracting(d -> d.departureDate())
                .containsExactly(TODAY.plusDays(12), TODAY.plusDays(19));
        assertThat(card.otherDates()).extracting(d -> d.status()).containsOnly("ACTIVE");
        AnnouncementSearchResponse single = page.getContent().stream()
                .filter(r -> r.id().equals(other.getId())).findFirst().orElseThrow();
        assertThat(single.otherDates()).isNull();
    }

    @Test
    @DisplayName("série : 30 dates d'un voyageur ne remplissent plus la page, les autres voyageurs restent visibles")
    void series_thirtyDatesDoNotFloodThePage() {
        UserEntity pro = greatTraveler();
        List<AnnouncementEntity> thirty = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            thirty.add(trip(pro, 2 + i));
        }
        AnnouncementEntity awa = trip(traveler(), 3);
        AnnouncementEntity ibra = trip(traveler(), 4);
        List<AnnouncementEntity> all = new ArrayList<>(thirty);
        all.add(awa);
        all.add(ibra);
        stubFindAll(all);
        Q q = new Q();

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getContent()).hasSize(3);
        assertThat(ids(page)).contains(awa.getId(), ibra.getId());
        assertThat(page.getTotalElements()).isEqualTo(3);
        AnnouncementSearchResponse card = page.getContent().stream()
                .filter(r -> r.id().equals(thirty.get(0).getId())).findFirst().orElseThrow();
        assertThat(card.otherDates()).hasSize(29);
    }

    @Test
    @DisplayName("série : la carte prend la place de la meilleure annonce de la série")
    void series_groupKeepsRankOfItsBestMember() {
        UserEntity great = greatTraveler();
        AnnouncementEntity a = trip(great, 5);
        AnnouncementEntity b = trip(great, 6);
        AnnouncementEntity middle = trip(traveler(), 4);
        AnnouncementEntity worst = trip(badTraveler(), 2);
        stubFindAll(List.of(worst, middle, a, b));
        Q q = new Q();

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(ids(page)).containsExactly(a.getId(), middle.getId(), worst.getId());
    }

    @Test
    @DisplayName("regroupement : un autre corridor ou un autre mode du même voyageur reste une carte à part")
    void group_differentCorridorOrMode_staysSeparate() {
        UserEntity t = traveler();
        AnnouncementEntity parisDakar1 = trip(t, 5);
        AnnouncementEntity parisDakar2 = trip(t, 12);
        AnnouncementEntity parisAbidjan = trip(t, 6);
        parisAbidjan.setArrivalCity("Abidjan");
        AnnouncementEntity car = trip(t, 7);
        car.setTransportMode(TransportMode.CAR);
        stubFindAll(List.of(parisDakar1, parisAbidjan, car, parisDakar2));
        Q q = new Q();
        q.dep = null;
        q.arr = null;

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getContent()).hasSize(3);
        assertThat(page.getTotalElements()).isEqualTo(3);
        AnnouncementSearchResponse grouped = page.getContent().stream()
                .filter(r -> r.id().equals(parisDakar1.getId())).findFirst().orElseThrow();
        assertThat(grouped.otherDates()).extracting(d -> d.announcementId()).containsExactly(parisDakar2.getId());
    }

    @Test
    @DisplayName("regroupement : même corridor écrit avec une autre casse ou des espaces = même groupe")
    void group_cityCaseAndSpacesIgnored() {
        UserEntity t = traveler();
        AnnouncementEntity a = trip(t, 5);
        AnnouncementEntity b = trip(t, 9);
        b.setDepartureCity("  PARIS ");
        b.setArrivalCity("dakar");
        stubFindAll(List.of(a, b));

        TripSearchPage<AnnouncementSearchResponse> page = new Q().run();

        assertThat(ids(page)).containsExactly(a.getId());
    }

    @Test
    @DisplayName("regroupement : deux annonces le même jour, kilos et prix différents, forment un groupe")
    void group_sameDayDifferentKilosAndPrice() {
        UserEntity t = traveler();
        AnnouncementEntity big = trip(t, 8);
        AnnouncementEntity small = trip(t, 8);
        small.setAvailableKg(BigDecimal.valueOf(8));
        small.setPricePerKgEur(BigDecimal.valueOf(15));
        stubFindAll(List.of(big, small));

        TripSearchPage<AnnouncementSearchResponse> page = new Q().run();

        assertThat(page.getContent()).hasSize(1);
        assertThat(page.getContent().get(0).otherDates()).hasSize(1);
        assertThat(page.getContent().get(0).otherDates().get(0).availableKg())
                .isIn(BigDecimal.valueOf(8), BigDecimal.valueOf(20));
    }

    @Test
    @DisplayName("série : la carte montre la prochaine date réservable, les complets passent dans les autres dates")
    void series_headIsNextBookableDate_fullGoesToOtherDates() {
        UserEntity t = traveler();
        AnnouncementEntity fullSoon = trip(t, 3);
        fullSoon.setStatus(AnnouncementStatus.FULL);
        AnnouncementEntity bookableLater = trip(t, 10);
        stubFindAll(List.of(fullSoon, bookableLater));
        when(announcementRepository.countSeriesGroups(ArgumentMatchers.<Specification<AnnouncementEntity>>any()))
                .thenReturn(1L);
        Q q = new Q();
        q.includeFull = true;

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(ids(page)).containsExactly(bookableLater.getId());
        assertThat(page.getContent().get(0).otherDates()).extracting(d -> d.status()).containsExactly("FULL");
        assertThat(page.bookableElements()).isEqualTo(1L);
        verify(announcementRepository, never()).count(ArgumentMatchers.<Specification<AnnouncementEntity>>any());
    }

    @Test
    @DisplayName("série : le compteur size=1 compte des séries, pas des annonces")
    void series_counterCallCountsGroups() {
        AnnouncementEntity e1 = trip(traveler(), 11);
        when(announcementRepository.findAll(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(e1), PageRequest.of(0, 1), 31));
        when(announcementRepository.countSeriesGroups(ArgumentMatchers.<Specification<AnnouncementEntity>>any()))
                .thenReturn(2L);
        Q q = new Q();
        q.pageable = PageRequest.of(0, 1);

        assertThat(q.run().getTotalElements()).isEqualTo(2);
    }

    @Test
    @DisplayName("série : les tris manuels date et prix gardent une ligne par annonce")
    void series_manualSortKeepsOneRowPerAnnouncement() {
        UserEntity t = traveler();
        AnnouncementEntity a = trip(t, 5);
        AnnouncementEntity b = trip(t, 6);
        stubFindAll(List.of(a, b));
        Q q = new Q();
        q.sortBy = "date";

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(ids(page)).containsExactly(a.getId(), b.getId());
        assertThat(page.getContent()).allSatisfy(r -> assertThat(r.otherDates()).isNull());
        verify(announcementRepository, never()).countSeriesGroups(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any());
    }

    @Test
    @DisplayName("série : 6 trajets d'une même série comptent pour une seule exacte, le bloc 2 s'ouvre")
    void series_countsAsOneExactForTheSimilarThreshold() {
        UserEntity t = traveler();
        List<AnnouncementEntity> exact = trips(t, 6, 11);
        AnnouncementEntity offDate = trip(traveler(), 20);
        List<AnnouncementEntity> pool = new ArrayList<>(exact);
        pool.add(offDate);
        stubFindAll(exact, pool);
        Q q = new Q();
        q.from = TODAY.plusDays(10);
        q.to = TODAY.plusDays(12);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.getContent()).hasSize(1);
        assertThat(similarIds(page)).containsExactly(offDate.getId());
    }

    @Test
    @DisplayName("série : une série du bloc 2 est aussi une seule carte avec ses autres dates")
    void series_similarBlockGroupsTooAndKeepsOtherDates() {
        UserEntity t = traveler();
        AnnouncementEntity exact = trip(t, 11);
        UserEntity serial = traveler();
        AnnouncementEntity s1 = trip(serial, 20);
        AnnouncementEntity s2 = trip(serial, 27);
        stubFindAll(List.of(exact), List.of(exact, s1, s2));
        Q q = new Q();
        q.from = TODAY.plusDays(10);
        q.to = TODAY.plusDays(12);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(similarIds(page)).containsExactly(s1.getId());
        assertThat(page.similarAnnouncements().get(0).announcement().otherDates())
                .extracting(d -> d.announcementId()).containsExactly(s2.getId());
    }

    @Test
    @DisplayName("withOtherDates conserve les autres champs, et le JSON omet une liste vide")
    void withOtherDates_keepsFields_andJsonOmitsWhenEmpty() throws Exception {
        UserEntity t = traveler();
        AnnouncementEntity a = trip(t, 5);
        AnnouncementEntity b = trip(t, 9);
        stubFindAll(List.of(a, b));
        AnnouncementSearchResponse card = new Q().run().getContent().get(0);
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper()
                .findAndRegisterModules();

        assertThat(mapper.readTree(mapper.writeValueAsString(card)).has("otherDates")).isTrue();
        AnnouncementSearchResponse cleared = card.withOtherDates(List.of());
        assertThat(cleared.id()).isEqualTo(card.id());
        assertThat(cleared.pricePerKg()).isEqualTo(card.pricePerKg());
        assertThat(mapper.readTree(mapper.writeValueAsString(cleared)).has("otherDates")).isFalse();
        // Les copies existantes gardent la liste.
        assertThat(card.withLikes(3, true).otherDates()).isEqualTo(card.otherDates());
        assertThat(card.withUniqueViewerCount(4L).otherDates()).isEqualTo(card.otherDates());
        assertThat(card.withConvertedPrice(BigDecimal.ONE, "EUR", BigDecimal.ONE).otherDates())
                .isEqualTo(card.otherDates());
    }

    // ─── Interrupteur du regroupement (éteint en production) ──────────────────

    /** Reconstruit le service avec l'interrupteur donné (les stubs de base sont reposés). */
    private void withGrouping(boolean on) {
        groupByCorridor = on;
        buildService();
    }

    @Test
    @DisplayName("interrupteur éteint : une ligne par annonce, pas d'autres dates, comptage classique")
    void groupingOff_oneRowPerAnnouncement() {
        withGrouping(false);
        UserEntity t = traveler();
        AnnouncementEntity a = trip(t, 5);
        AnnouncementEntity b = trip(t, 9);
        AnnouncementEntity c = trip(t, 12);
        stubFindAll(List.of(a, b, c));

        TripSearchPage<AnnouncementSearchResponse> page = new Q().run();

        assertThat(page.getContent()).hasSize(3);
        assertThat(page.getTotalElements()).isEqualTo(3);
        assertThat(page.getContent()).allSatisfy(r -> assertThat(r.otherDates()).isNull());
        verify(announcementRepository, never()).countSeriesGroups(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any());
    }

    @Test
    @DisplayName("interrupteur éteint : includeFull compte les réservables avec count(), pas par groupe")
    void groupingOff_includeFullUsesPlainCount() {
        withGrouping(false);
        UserEntity t = traveler();
        AnnouncementEntity a = trip(t, 5);
        AnnouncementEntity b = trip(t, 9);
        stubFindAll(List.of(a, b));
        when(announcementRepository.count(ArgumentMatchers.<Specification<AnnouncementEntity>>any())).thenReturn(2L);
        Q q = new Q();
        q.includeFull = true;

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(page.bookableElements()).isEqualTo(2L);
        verify(announcementRepository, never()).countSeriesGroups(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any());
    }

    @Test
    @DisplayName("interrupteur éteint : le compteur size=1 lit le total de la page SQL")
    void groupingOff_counterCallReadsPageTotal() {
        withGrouping(false);
        AnnouncementEntity e1 = trip(traveler(), 11);
        when(announcementRepository.findAll(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(e1), PageRequest.of(0, 1), 31));
        Q q = new Q();
        q.pageable = PageRequest.of(0, 1);

        assertThat(q.run().getTotalElements()).isEqualTo(31);
        verify(announcementRepository, never()).countSeriesGroups(
                ArgumentMatchers.<Specification<AnnouncementEntity>>any());
    }

    @Test
    @DisplayName("interrupteur éteint : le bloc 2 garde une ligne par annonce")
    void groupingOff_similarBlockOneRowPerAnnouncement() {
        withGrouping(false);
        List<AnnouncementEntity> exact = tripsOfDistinctTravelers(3, 11);
        UserEntity serial = traveler();
        AnnouncementEntity s1 = trip(serial, 20);
        AnnouncementEntity s2 = trip(serial, 27);
        List<AnnouncementEntity> pool = new ArrayList<>(exact);
        pool.add(s1);
        pool.add(s2);
        stubFindAll(exact, pool);
        Q q = new Q();
        q.from = TODAY.plusDays(10);
        q.to = TODAY.plusDays(12);

        TripSearchPage<AnnouncementSearchResponse> page = q.run();

        assertThat(similarIds(page)).containsExactlyInAnyOrder(s1.getId(), s2.getId());
        assertThat(page.similarAnnouncements()).allSatisfy(x -> assertThat(x.announcement().otherDates()).isNull());
    }
}

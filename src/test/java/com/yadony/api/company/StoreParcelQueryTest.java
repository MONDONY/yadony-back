package com.yadony.api.company;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.PageResponse;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessageSourceFactory;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.company.dto.StoreParcelResponse;
import com.yadony.api.company.port.ExternalParcelsAtStore;
import com.yadony.api.company.port.ExternalParcelsAtStore.ExternalAtStore;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.reception.BidRecipientLinkEntity;
import com.yadony.api.matching.reception.BidRecipientLinkRepository;
import com.yadony.api.matching.reception.ReceptionLinkStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Colis du magasin (spec §6 « Prévenir par WhatsApp », §8 Magasinier) : qui peut lire, ce que montre chaque ligne
 * selon le côté du trajet, le lien WhatsApp et les horaires du jour dans le fuseau du magasin.
 */
class StoreParcelQueryTest {

    /** Lundi 30 novembre 2026, 23:30 UTC = mardi 1er décembre, 00:30 à Paris. */
    private static final Instant NOW = Instant.parse("2026-11-30T23:30:00Z");
    private static final String HOURS = "{\"monday\":[{\"open\":\"09:00\",\"close\":\"19:00\"}],"
            + "\"tuesday\":[{\"open\":\"10:00\",\"close\":\"12:30\"},{\"open\":\"14:00\",\"close\":\"18:00\"}]}";

    private final StoreRepository stores = mock(StoreRepository.class);
    private final CompanyMemberRepository members = mock(CompanyMemberRepository.class);
    private final BidRepository bids = mock(BidRepository.class);
    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final MessagesResolver resolver = mock(MessagesResolver.class);
    private final BidRecipientLinkRepository receptionLinks = mock(BidRecipientLinkRepository.class);
    private final AuditService audit = mock(AuditService.class);
    private final ExternalParcelsAtStore external = mock(ExternalParcelsAtStore.class);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private StoreParcelQuery query;
    private UserEntity company;
    private UserEntity keeper;
    private UserEntity sender;
    private StoreEntity departure;
    private StoreEntity arrival;
    private AnnouncementEntity trip;
    private final List<BidEntity> page = new ArrayList<>();
    private final List<BidRecipientLinkEntity> links = new ArrayList<>();

    private static UserEntity user(String first, String last) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
        u.setUsername("u" + u.getId().toString().substring(0, 8));
        u.setFirstName(first);
        u.setLastName(last);
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private static StoreEntity store(UUID companyId, String name, String tz, String hours) {
        StoreEntity s = new StoreEntity(companyId, name, "Rue des Jardins, Cocody", "Abidjan", "CI",
                new BigDecimal("5.359900"), new BigDecimal("-3.987100"), "+2250101010101", tz, hours);
        ReflectionTestUtils.setField(s, "id", UUID.randomUUID());
        return s;
    }

    private BidEntity bid(BidStatus status, String recipientPhone) {
        BidEntity b = new BidEntity();
        ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
        b.setAnnouncementId(trip.getId());
        b.setSenderId(sender.getId());
        b.setRecipientName("Éloïse Traoré");
        b.setRecipientPhone(recipientPhone);
        b.setWeightKg(new BigDecimal("3.50"));
        b.setDescription("Vêtements");
        b.setNegotiatedNetEur(new BigDecimal("42.00"));
        b.setStatus(status);
        b.setTrackingNumber("DNY" + String.format("%09d", page.size() + 1));
        page.add(b);
        when(bids.findById(b.getId())).thenReturn(Optional.of(b));
        return b;
    }

    @BeforeEach
    void setUp() {
        company = user("Kone", "Transports");
        keeper = user("Awa", "Diallo");
        sender = user("Aïssata", "Koné");
        departure = store(company.getId(), "Paris 18e", "Europe/Paris", HOURS);
        arrival = store(company.getId(), "Abidjan Cocody", "Europe/Paris", HOURS);
        trip = new AnnouncementEntity();
        ReflectionTestUtils.setField(trip, "id", UUID.randomUUID());
        trip.setTravelerId(company.getId());
        trip.setDepartureCity("Paris");
        trip.setArrivalCity("Abidjan");
        trip.setDepartureDate(LocalDate.of(2026, 12, 5));
        trip.setDepartureStoreId(departure.getId());
        trip.setArrivalStoreId(arrival.getId());

        for (UserEntity u : List.of(company, keeper, sender)) {
            when(users.findById(u.getId())).thenReturn(Optional.of(u));
        }
        when(users.findAllById(any())).thenReturn(List.of(sender));
        for (StoreEntity s : List.of(departure, arrival)) {
            when(stores.findById(s.getId())).thenReturn(Optional.of(s));
        }
        when(stores.findAllById(any())).thenAnswer(inv -> {
            List<StoreEntity> out = new ArrayList<>();
            for (Object id : (Iterable<?>) inv.getArgument(0)) {
                if (departure.getId().equals(id)) out.add(departure);
                if (arrival.getId().equals(id)) out.add(arrival);
            }
            return out;
        });
        when(stores.findStoreParcelIds(any(), any(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), any(Pageable.class)))
                .thenAnswer(inv -> new PageImpl<>(page.stream().map(BidEntity::getId).toList(),
                        inv.getArgument(8), page.size()));
        when(bids.findAllById(any())).thenAnswer(inv -> new ArrayList<>(page));
        when(announcements.findAllById(any())).thenReturn(List.of(trip));
        when(announcements.findById(trip.getId())).thenReturn(Optional.of(trip));
        when(receptionLinks.findByBidIdIn(any())).thenAnswer(inv -> new ArrayList<>(links));
        when(receptionLinks.findByBidId(any())).thenAnswer(inv -> links.stream()
                .filter(l -> l.getBidId().equals(inv.getArgument(0))).findFirst());
        messages(AppLanguage.FR);
        query = queryWith(CompanyProperties.defaults(false, true));
    }

    private StoreParcelQuery queryWith(CompanyProperties properties) {
        StoreService storeService = new StoreService(stores, users,
                new CompanyPolicy(users, mock(com.yadony.api.gppro.CompanyProofRepository.class)),
                mock(AuditService.class), mock(ApplicationEventPublisher.class), clock, properties, resolver,
                new ObjectMapper());
        return new StoreParcelQuery(stores,
                new StoreReadAccess(stores, new StoreRules(members, stores, properties), users), bids,
                announcements, users, receptionLinks, external, storeService, resolver, audit, clock);
    }

    private void messages(AppLanguage language) {
        when(resolver.forRequest()).thenReturn(new Messages(MessageSourceFactory.create(), language));
    }

    private void keeperOf(StoreEntity store) {
        CompanyMemberEntity link = new CompanyMemberEntity(store.getCompanyId(), keeper.getId(),
                OffsetDateTime.now(ZoneOffset.UTC), CompanyMemberRole.STOREKEEPER, store.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        when(members.findByMemberIdAndRoleAndStatus(keeper.getId(), CompanyMemberRole.STOREKEEPER,
                CompanyMemberStatus.ACCEPTED)).thenReturn(List.of(link));
    }

    private List<StoreParcelResponse> list(UUID caller, StoreEntity store, StoreParcelTab tab) {
        PageResponse<StoreParcelResponse> result = query.list(caller, store.getId(), tab, null, true, 0, 50);
        return result.content();
    }

    /** Destinataire rattaché au colis par son compte, avec sa réponse ({@code null} : PENDING). */
    private UserEntity linkRecipient(BidEntity bid, ReceptionLinkStatus answer, boolean hidePhone) {
        UserEntity recipient = user("Éloïse", "Traoré");
        recipient.setHidePhoneNumber(hidePhone);
        when(users.findById(recipient.getId())).thenReturn(Optional.of(recipient));
        BidRecipientLinkEntity link = new BidRecipientLinkEntity(bid.getId(), recipient.getId());
        if (answer != null) {
            link.respond(answer, OffsetDateTime.now(ZoneOffset.UTC));
        }
        links.add(link);
        return recipient;
    }

    private String notifyLink(UUID caller, StoreEntity store, BidEntity bid) {
        return query.notifyLink(caller, store.getId(), bid.getId()).url();
    }

    private static String decodedText(String url) {
        return URLDecoder.decode(url.substring(url.indexOf("?text=") + 6), StandardCharsets.UTF_8);
    }

    // ── Droits ──────────────────────────────────────────────────────────────

    @Test
    void other_store_storekeeper_403() {
        keeperOf(departure);
        bid(BidStatus.ARRIVED, "+2250707070707");

        assertThatThrownBy(() -> list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("wrong-store");
                });
        verify(stores, never()).findStoreParcelIds(any(), any(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), any(Pageable.class));
    }

    @Test
    void stranger_without_link_403_wrong_store() {
        assertThatThrownBy(() -> list(sender.getId(), arrival, StoreParcelTab.TO_DELIVER))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("wrong-store"));
    }

    @Test
    void storekeeper_link_to_a_store_of_another_company_opens_nothing() {
        // Lien incohérent : le magasin n'appartient pas à la société du lien.
        CompanyMemberEntity link = new CompanyMemberEntity(UUID.randomUUID(), keeper.getId(),
                OffsetDateTime.now(ZoneOffset.UTC), CompanyMemberRole.STOREKEEPER, arrival.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now(ZoneOffset.UTC));
        when(members.findByMemberIdAndRoleAndStatus(keeper.getId(), CompanyMemberRole.STOREKEEPER,
                CompanyMemberStatus.ACCEPTED)).thenReturn(List.of(link));

        assertThatThrownBy(() -> list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("wrong-store"));
    }

    @Test
    void storekeeper_without_verified_kyc_403() {
        keeperOf(arrival);
        keeper.setKycStatus(KycStatus.PENDING);

        assertThatThrownBy(() -> list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("storekeeper-kyc-required");
                });
    }

    @Test
    void archived_store_404() {
        arrival.archive();
        keeperOf(arrival);

        assertThatThrownBy(() -> list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void flag_off_404_even_for_the_company() {
        query = queryWith(CompanyProperties.defaults(false, false));

        assertThatThrownBy(() -> list(company.getId(), arrival, StoreParcelTab.TO_DELIVER))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void company_owner_reads_with_the_same_short_names() {
        bid(BidStatus.ARRIVED, "+2250707070707");

        List<StoreParcelResponse> rows = list(company.getId(), arrival, StoreParcelTab.TO_DELIVER);

        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.senderShortName()).isEqualTo("Aïssata K.");
            assertThat(r.recipientShortName()).isEqualTo("Éloïse T.");
        });
    }

    // ── Contenu des lignes ──────────────────────────────────────────────────

    @Test
    void response_has_no_amount_and_no_raw_phone_fields() {
        List<String> names = Arrays.stream(StoreParcelResponse.class.getRecordComponents())
                .map(RecordComponent::getName).map(n -> n.toLowerCase(Locale.ROOT)).toList();
        assertThat(names).noneMatch(n -> n.contains("phone") || n.contains("amount") || n.contains("price")
                || n.contains("eur") || n.contains("net") || n.contains("gross") || n.contains("fee"));

        keeperOf(arrival);
        bid(BidStatus.ARRIVED, "+2250707070707");
        StoreParcelResponse row = list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER).get(0);
        assertThat(row.toString()).doesNotContain("+2250707070707").doesNotContain("2250707070707")
                .doesNotContain("wa.me").doesNotContain("42.00").doesNotContain("Traoré").doesNotContain("Koné");
        assertThat(names).doesNotContain("notifyrecipienturl").contains("cannotifyrecipient");
    }

    @Test
    void departure_rows_show_sender_initials_never_the_recipient() {
        keeperOf(departure);
        bid(BidStatus.ACCEPTED, "+2250707070707");

        StoreParcelResponse row = list(keeper.getId(), departure, StoreParcelTab.TO_RECEIVE).get(0);

        assertThat(row.senderShortName()).isEqualTo("Aïssata K.");
        assertThat(row.recipientShortName()).isNull();
        assertThat(row.canNotifyRecipient()).isFalse();
        assertThat(row.content()).isEqualTo("Vêtements");
        assertThat(row.weightKg()).isEqualByComparingTo("3.50");
        assertThat(row.routeLabel()).isEqualTo("Paris → Abidjan");
        assertThat(row.departureDate()).isEqualTo(LocalDate.of(2026, 12, 5));
        assertThat(row.status()).isEqualTo("ACCEPTED");
    }

    // ── Colis hors Yadony dans la liste ─────────────────────────────────────

    private ExternalAtStore external(String number, String status, String side, LocalDate departureDate,
                                     UUID announcementId) {
        return new ExternalAtStore(UUID.randomUUID(), number, "CLOTHING", new BigDecimal("2.50"), "Awa D.",
                "Moussa T.", status, announcementId, side, "Paris → Abidjan", departureDate, company.getId(),
                departure.getId(), arrival.getId());
    }

    @Test
    void without_external_parcels_the_page_is_the_sql_page_and_rows_are_kind_app() {
        keeperOf(arrival);
        bid(BidStatus.ARRIVED, "+2250707070707");

        PageResponse<StoreParcelResponse> result = query.list(keeper.getId(), arrival.getId(),
                StoreParcelTab.TO_DELIVER, null, true, 0, 50);

        assertThat(result.content()).singleElement().satisfies(r -> {
            assertThat(r.kind()).isEqualTo("APP");
            assertThat(r.externalParcelId()).isNull();
            assertThat(r.bidId()).isNotNull();
        });
        assertThat(result.totalElements()).isEqualTo(1);
    }

    @Test
    void mixed_list_is_merged_by_departure_date_then_number_with_kind() {
        keeperOf(arrival);
        bid(BidStatus.ARRIVED, "+2250707070707");              // DNY000000001, départ 5 décembre
        bid(BidStatus.ARRIVED, "+2250707070707");              // DNY000000002
        when(external.toDeliver(eq(arrival.getId()), any())).thenReturn(List.of(
                external("DNY000000009", "ARRIVED", "ARRIVAL", LocalDate.of(2026, 12, 4), trip.getId()),
                external("DNY000000000", "ARRIVED", "ARRIVAL", LocalDate.of(2026, 12, 5), trip.getId()),
                external("DNY000000003", "ARRIVED", "ARRIVAL", LocalDate.of(2026, 12, 5), trip.getId())));

        List<StoreParcelResponse> rows = list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER);

        assertThat(rows).extracting(StoreParcelResponse::trackingNumber).containsExactly("DNY000000009",
                "DNY000000000", "DNY000000001", "DNY000000002", "DNY000000003");
        assertThat(rows).extracting(StoreParcelResponse::kind)
                .containsExactly("EXTERNAL", "EXTERNAL", "APP", "APP", "EXTERNAL");
        StoreParcelResponse ext = rows.get(0);
        assertThat(ext.bidId()).isNull();
        assertThat(ext.externalParcelId()).isNotNull();
        assertThat(ext.content()).isEqualTo("CLOTHING");
        assertThat(ext.side()).isEqualTo("ARRIVAL");
        assertThat(ext.recipientShortName()).isEqualTo("Moussa T.");
        assertThat(ext.canNotifyRecipient()).isTrue();
        assertThat(ext.tripParcelCount()).isNull();
    }

    @Test
    void pagination_covers_the_merged_list() {
        keeperOf(arrival);
        bid(BidStatus.ARRIVED, null);       // 1
        bid(BidStatus.ARRIVED, null);       // 2
        when(external.toDeliver(eq(arrival.getId()), any())).thenReturn(List.of(
                external("DNY000000000", "ARRIVED", "ARRIVAL", LocalDate.of(2026, 12, 5), trip.getId()),
                external("DNY000000003", "ARRIVED", "ARRIVAL", LocalDate.of(2026, 12, 5), trip.getId())));

        PageResponse<StoreParcelResponse> first = query.list(keeper.getId(), arrival.getId(),
                StoreParcelTab.TO_DELIVER, null, true, 0, 3);
        PageResponse<StoreParcelResponse> second = query.list(keeper.getId(), arrival.getId(),
                StoreParcelTab.TO_DELIVER, null, true, 1, 3);

        assertThat(first.content()).extracting(StoreParcelResponse::trackingNumber)
                .containsExactly("DNY000000000", "DNY000000001", "DNY000000002");
        assertThat(first.totalElements()).isEqualTo(4);
        assertThat(first.totalPages()).isEqualTo(2);
        assertThat(first.last()).isFalse();
        assertThat(second.content()).extracting(StoreParcelResponse::trackingNumber)
                .containsExactly("DNY000000003");
        assertThat(second.last()).isTrue();
        assertThat(second.page()).isEqualTo(1);
        // Page au-delà de la fin : vide.
        assertThat(query.list(keeper.getId(), arrival.getId(), StoreParcelTab.TO_DELIVER, null, true, 5, 3).content())
                .isEmpty();
    }

    @Test
    void without_include_external_the_port_is_never_read_and_the_page_is_the_sql_page() {
        keeperOf(departure);
        handOverCount(2);
        bid(BidStatus.HANDED_OVER, "+2250707070707");
        // Le port a des colis (drapeau allumé), mais l'app mobile actuelle ne sait pas les traiter : non demandés.
        when(external.toReceive(any(), any())).thenReturn(List.of(
                external("DNY000000000", "AT_DEPARTURE_STORE", "DEPARTURE", LocalDate.of(2026, 12, 5), trip.getId())));
        when(external.countAtDepartureStore(any())).thenReturn(java.util.Map.of(trip.getId(), 3));

        PageResponse<StoreParcelResponse> result = query.list(keeper.getId(), departure.getId(),
                StoreParcelTab.TO_RECEIVE, null, false, 0, 50);

        assertThat(result.content()).singleElement().satisfies(r -> {
            assertThat(r.kind()).isEqualTo("APP");
            assertThat(r.externalParcelId()).isNull();
            // Seulement les colis Yadony : le compte d'avant.
            assertThat(r.tripParcelCount()).isEqualTo(2);
        });
        assertThat(result.totalElements()).isEqualTo(1);
        verify(external, never()).toReceive(any(), any());
        verify(external, never()).toDeliver(any(), any());
        verify(external, never()).countAtDepartureStore(any());
    }

    @Test
    void search_text_is_passed_to_the_external_port() {
        keeperOf(arrival);

        query.list(keeper.getId(), arrival.getId(), StoreParcelTab.TO_RECEIVE, "awa", true, 0, 50);

        verify(external).toReceive(arrival.getId(), "awa");
    }

    @Test
    void departure_external_row_hides_recipient_and_counts_app_and_external_parcels_of_the_trip() {
        keeperOf(departure);
        handOverCount(2);
        bid(BidStatus.HANDED_OVER, "+2250707070707");
        when(external.countAtDepartureStore(any())).thenReturn(java.util.Map.of(trip.getId(), 3));
        when(external.toReceive(eq(departure.getId()), any())).thenReturn(List.of(
                external("DNY000000000", "AT_DEPARTURE_STORE", "DEPARTURE", LocalDate.of(2026, 12, 5),
                        trip.getId())));

        List<StoreParcelResponse> rows = list(keeper.getId(), departure, StoreParcelTab.TO_RECEIVE);

        assertThat(rows).extracting(StoreParcelResponse::kind).containsExactly("EXTERNAL", "APP");
        assertThat(rows).allSatisfy(r -> {
            assertThat(r.side()).isEqualTo("DEPARTURE");
            assertThat(r.recipientShortName()).isNull();
            assertThat(r.canNotifyRecipient()).isFalse();
            assertThat(r.tripParcelCount()).isEqualTo(5);
        });
    }

    @Test
    void departure_yadony_row_counts_external_parcels_even_when_none_matches_the_search() {
        keeperOf(departure);
        when(external.countAtDepartureStore(any())).thenReturn(java.util.Map.of(trip.getId(), 4));
        bid(BidStatus.ACCEPTED, "+2250707070707");

        StoreParcelResponse row = list(keeper.getId(), departure, StoreParcelTab.TO_RECEIVE).get(0);

        assertThat(row.kind()).isEqualTo("APP");
        assertThat(row.tripParcelCount()).isEqualTo(4);
    }

    @Test
    void external_arrival_row_not_arrived_cannot_be_notified() {
        keeperOf(arrival);
        when(external.toReceive(eq(arrival.getId()), any())).thenReturn(List.of(
                external("DNY000000000", "WITH_TRAVELER", "ARRIVAL", LocalDate.of(2026, 12, 5), trip.getId())));

        StoreParcelResponse row = list(keeper.getId(), arrival, StoreParcelTab.TO_RECEIVE).get(0);

        assertThat(row.canNotifyRecipient()).isFalse();
        assertThat(row.recipientShortName()).isEqualTo("Moussa T.");
    }

    @Test
    void external_rows_need_the_same_read_right() {
        when(external.toDeliver(any(), any())).thenReturn(List.of(
                external("DNY000000000", "ARRIVED", "ARRIVAL", LocalDate.of(2026, 12, 5), trip.getId())));

        assertThatThrownBy(() -> list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("wrong-store"));
        verify(external, never()).toDeliver(any(), any());
    }

    // ── Côté du magasin, trajet et lot (correctifs app, point a) ───────────

    private void handOverCount(long count) {
        StoreRepository.TripParcelCount row = new StoreRepository.TripParcelCount() {
            @Override public UUID getAnnouncementId() { return trip.getId(); }
            @Override public long getParcelCount() { return count; }
        };
        when(stores.countParcelsToHandOver(any())).thenReturn(List.of(row));
    }

    @Test
    void departure_handed_over_row_is_departure_side_with_trip_and_batch_count() {
        keeperOf(departure);
        handOverCount(3);
        bid(BidStatus.HANDED_OVER, "+2250707070707");

        StoreParcelResponse row = list(keeper.getId(), departure, StoreParcelTab.TO_RECEIVE).get(0);

        assertThat(row.side()).isEqualTo("DEPARTURE");
        assertThat(row.announcementId()).isEqualTo(trip.getId());
        assertThat(row.tripParcelCount()).isEqualTo(3);
        // Côté départ : jamais le destinataire, même pour un colis remis.
        assertThat(row.recipientShortName()).isNull();
        assertThat(row.canNotifyRecipient()).isFalse();
    }

    @Test
    void departure_accepted_row_carries_the_batch_count_too_zero_when_none() {
        keeperOf(departure);
        bid(BidStatus.ACCEPTED, "+2250707070707");

        StoreParcelResponse row = list(keeper.getId(), departure, StoreParcelTab.TO_RECEIVE).get(0);

        assertThat(row.side()).isEqualTo("DEPARTURE");
        assertThat(row.announcementId()).isEqualTo(trip.getId());
        assertThat(row.tripParcelCount()).isZero();
    }

    @Test
    void arrival_rows_are_arrival_side_without_batch_count() {
        keeperOf(arrival);
        handOverCount(3);
        bid(BidStatus.HANDED_OVER, "+2250707070707");
        bid(BidStatus.IN_TRANSIT, "+2250707070707");

        List<StoreParcelResponse> rows = list(keeper.getId(), arrival, StoreParcelTab.TO_RECEIVE);

        assertThat(rows).hasSize(2).allSatisfy(r -> {
            assertThat(r.side()).isEqualTo("ARRIVAL");
            assertThat(r.announcementId()).isEqualTo(trip.getId());
            assertThat(r.tripParcelCount()).isNull();
            assertThat(r.recipientShortName()).isEqualTo("Éloïse T.");
        });
    }

    @Test
    void can_notify_only_on_to_deliver_and_false_without_phone() {
        keeperOf(arrival);
        BidEntity withPhone = bid(BidStatus.ARRIVED, "+225 07 07 07 07 07");
        bid(BidStatus.ARRIVED, null);
        bid(BidStatus.ARRIVED, "12");

        List<StoreParcelResponse> rows = list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER);

        assertThat(rows.get(0).trackingNumber()).isEqualTo(withPhone.getTrackingNumber());
        assertThat(rows.get(0).canNotifyRecipient()).isTrue();
        assertThat(rows.get(1).canNotifyRecipient()).isFalse();
        assertThat(rows.get(1).recipientShortName()).isEqualTo("Éloïse T.");
        assertThat(rows.get(2).canNotifyRecipient()).isFalse();

        // À recevoir, côté arrivée : le destinataire en initiales, pas encore de notification.
        page.clear();
        bid(BidStatus.IN_TRANSIT, "+2250707070707");
        StoreParcelResponse toReceive = list(keeper.getId(), arrival, StoreParcelTab.TO_RECEIVE).get(0);
        assertThat(toReceive.recipientShortName()).isEqualTo("Éloïse T.");
        assertThat(toReceive.canNotifyRecipient()).isFalse();
    }

    @Test
    void declined_recipient_has_no_name_and_cannot_be_notified() {
        keeperOf(arrival);
        BidEntity declined = bid(BidStatus.ARRIVED, "+2250707070707");
        linkRecipient(declined, ReceptionLinkStatus.DECLINED, false);

        StoreParcelResponse row = list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER).get(0);

        assertThat(row.recipientShortName()).isNull();
        assertThat(row.canNotifyRecipient()).isFalse();
        assertThatThrownBy(() -> notifyLink(keeper.getId(), arrival, declined))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo("recipient-not-notifiable");
                });
        verify(audit, never()).log(any(), any(), any(), any(), any());
    }

    @Test
    void confirmed_recipient_gets_the_push_not_whatsapp_with_or_without_hidden_phone() {
        keeperOf(arrival);
        BidEntity visible = bid(BidStatus.ARRIVED, "+2250707070707");
        linkRecipient(visible, ReceptionLinkStatus.CONFIRMED, false);
        BidEntity hidden = bid(BidStatus.ARRIVED, "+2250707070708");
        linkRecipient(hidden, ReceptionLinkStatus.CONFIRMED, true);

        List<StoreParcelResponse> rows = list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER);

        assertThat(rows).allSatisfy(r -> {
            assertThat(r.recipientShortName()).isEqualTo("Éloïse T.");
            assertThat(r.canNotifyRecipient()).isFalse();
        });
        for (BidEntity b : List.of(visible, hidden)) {
            assertThatThrownBy(() -> notifyLink(keeper.getId(), arrival, b))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("recipient-not-notifiable"));
        }
    }

    @Test
    void pending_link_or_no_link_can_be_notified() {
        keeperOf(arrival);
        BidEntity pending = bid(BidStatus.ARRIVED, "+2250707070707");
        linkRecipient(pending, null, true);
        BidEntity noLink = bid(BidStatus.ARRIVED, "+2250707070708");

        List<StoreParcelResponse> rows = list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER);

        assertThat(rows).allSatisfy(r -> assertThat(r.canNotifyRecipient()).isTrue());
        assertThat(notifyLink(keeper.getId(), arrival, pending)).startsWith("https://wa.me/2250707070707?text=");
        assertThat(notifyLink(keeper.getId(), arrival, noLink)).startsWith("https://wa.me/2250707070708?text=");
    }

    @Test
    void notify_link_returns_the_url_and_audits_without_phone_or_url() {
        keeperOf(arrival);
        BidEntity b = bid(BidStatus.ARRIVED, "+225 07 07 07 07 07");

        String url = notifyLink(keeper.getId(), arrival, b);

        assertThat(url).startsWith("https://wa.me/2250707070707?text=").doesNotContain(" ").doesNotContain("+");
        assertThat(decodedText(url)).contains("Abidjan Cocody").contains(b.getTrackingNumber())
                .contains("Apportez votre code");
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.Map<String, Object>> payload =
                org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        verify(audit).log(eq("BID"), eq(b.getId()), eq("STORE_RECIPIENT_NOTIFY_LINK"), eq(keeper.getId()),
                payload.capture());
        assertThat(payload.getValue()).containsEntry("storeId", arrival.getId().toString());
        assertThat(payload.getValue().toString()).doesNotContain("0707070707").doesNotContain("wa.me");
    }

    @Test
    void notify_link_refused_to_another_store_keeper_and_on_departure_side() {
        BidEntity arrived = bid(BidStatus.ARRIVED, "+2250707070707");
        keeperOf(departure);
        assertThatThrownBy(() -> notifyLink(keeper.getId(), arrival, arrived))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("wrong-store"));
        // Le magasinier de départ, sur son propre magasin : ce colis n'est pas de son côté.
        assertThatThrownBy(() -> notifyLink(keeper.getId(), departure, arrived))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("wrong-store");
                });
        // Colis inconnu : même refus, rien n'est dit de son existence.
        assertThatThrownBy(() -> query.notifyLink(company.getId(), arrival.getId(), UUID.randomUUID()))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("wrong-store"));
        verify(audit, never()).log(any(), any(), any(), any(), any());
    }

    @Test
    void notify_link_refused_before_arrival_and_without_phone() {
        keeperOf(arrival);
        BidEntity inTransit = bid(BidStatus.IN_TRANSIT, "+2250707070707");
        BidEntity noPhone = bid(BidStatus.ARRIVED, null);

        for (BidEntity b : List.of(inTransit, noPhone)) {
            assertThatThrownBy(() -> notifyLink(keeper.getId(), arrival, b))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("recipient-not-notifiable"));
        }
    }

    @Test
    void notify_link_404_when_flag_off() {
        BidEntity b = bid(BidStatus.ARRIVED, "+2250707070707");
        query = queryWith(CompanyProperties.defaults(false, false));

        assertThatThrownBy(() -> notifyLink(company.getId(), arrival, b))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void notify_link_requires_verified_kyc() {
        keeperOf(arrival);
        keeper.setKycStatus(KycStatus.PENDING);
        BidEntity b = bid(BidStatus.ARRIVED, "+2250707070707");

        assertThatThrownBy(() -> notifyLink(keeper.getId(), arrival, b))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("storekeeper-kyc-required"));
    }

    @Test
    void notify_message_uses_today_hours_in_store_time_zone_and_request_language() {
        keeperOf(arrival);
        BidEntity b = bid(BidStatus.ARRIVED, "+2250707070707");

        // 23:30 UTC lundi = mardi 00:30 à Paris : les horaires de mardi, pas ceux de lundi.
        String fr = decodedText(notifyLink(keeper.getId(), arrival, b));
        assertThat(fr).contains("10h-12h30, 14h-18h").doesNotContain("9h");

        messages(AppLanguage.EN);
        String en = decodedText(notifyLink(keeper.getId(), arrival, b));
        assertThat(en).contains("10 AM-12:30 PM, 2 PM-6 PM").contains("Bring your code");
    }

    @Test
    void notify_message_says_closed_today_without_range() {
        StoreEntity closedTuesday = store(company.getId(), "Abidjan Cocody", "Europe/Paris",
                "{\"monday\":[{\"open\":\"09:00\",\"close\":\"19:00\"}]}");
        ReflectionTestUtils.setField(closedTuesday, "id", arrival.getId());
        when(stores.findById(arrival.getId())).thenReturn(Optional.of(closedTuesday));
        BidEntity b = bid(BidStatus.ARRIVED, "+2250707070707");

        assertThat(decodedText(notifyLink(company.getId(), closedTuesday, b))).contains("fermé aujourd'hui");
    }

    @Test
    void search_and_page_are_passed_folded_and_capped() {
        keeperOf(arrival);

        query.list(keeper.getId(), arrival.getId(), StoreParcelTab.TO_RECEIVE, "  Éloïse%_ Traoré ", false, 3, 500);

        verify(stores).findStoreParcelIds(eq(arrival.getId()), eq(company.getId()), eq("TO_RECEIVE"),
                eq("eloise traore"), eq("%ÉLOÏSE TRAORÉ%"), eq("eloise%"), anyString(), anyString(),
                eq(org.springframework.data.domain.PageRequest.of(3, 100)));
    }

    @Test
    void folding_table_covers_upper_case_accents_with_same_length() {
        assertThat(StoreParcelQuery.ACCENTED_BOTH_CASES).hasSameSizeAs(StoreParcelQuery.UNACCENTED_BOTH_CASES)
                .contains("É", "Ï", "é");
        int i = StoreParcelQuery.ACCENTED_BOTH_CASES.indexOf('É');
        assertThat(StoreParcelQuery.UNACCENTED_BOTH_CASES.charAt(i)).isEqualTo('E');
    }

    @Test
    void blank_search_means_no_filter_and_page_size_at_least_one() {
        keeperOf(arrival);

        query.list(keeper.getId(), arrival.getId(), StoreParcelTab.TO_DELIVER, "   ", false, -2, 0);

        verify(stores).findStoreParcelIds(eq(arrival.getId()), eq(company.getId()), eq("TO_DELIVER"),
                eq(""), eq("%"), eq("%"), anyString(), anyString(),
                eq(org.springframework.data.domain.PageRequest.of(0, 1)));
    }
}

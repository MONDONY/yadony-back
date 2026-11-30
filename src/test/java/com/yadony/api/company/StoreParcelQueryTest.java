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
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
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
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private StoreParcelQuery query;
    private UserEntity company;
    private UserEntity keeper;
    private UserEntity sender;
    private StoreEntity departure;
    private StoreEntity arrival;
    private AnnouncementEntity trip;
    private final List<BidEntity> page = new ArrayList<>();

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
        messages(AppLanguage.FR);
        query = queryWith(CompanyProperties.defaults(false, true));
    }

    private StoreParcelQuery queryWith(CompanyProperties properties) {
        StoreService storeService = new StoreService(stores, users,
                new CompanyPolicy(users, mock(com.yadony.api.gppro.CompanyProofRepository.class)),
                mock(AuditService.class), mock(ApplicationEventPublisher.class), clock, properties, resolver,
                new ObjectMapper());
        return new StoreParcelQuery(stores, members, bids, announcements, users, storeService, properties,
                resolver, clock);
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
        PageResponse<StoreParcelResponse> result = query.list(caller, store.getId(), tab, null, 0, 50);
        return result.content();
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
        assertThat(row.toString()).doesNotContain("+2250707070707").doesNotContain("42.00")
                .doesNotContain("Traoré").doesNotContain("Koné");
    }

    @Test
    void departure_rows_show_sender_initials_never_the_recipient() {
        keeperOf(departure);
        bid(BidStatus.ACCEPTED, "+2250707070707");

        StoreParcelResponse row = list(keeper.getId(), departure, StoreParcelTab.TO_RECEIVE).get(0);

        assertThat(row.senderShortName()).isEqualTo("Aïssata K.");
        assertThat(row.recipientShortName()).isNull();
        assertThat(row.notifyRecipientUrl()).isNull();
        assertThat(row.content()).isEqualTo("Vêtements");
        assertThat(row.weightKg()).isEqualByComparingTo("3.50");
        assertThat(row.routeLabel()).isEqualTo("Paris → Abidjan");
        assertThat(row.departureDate()).isEqualTo(LocalDate.of(2026, 12, 5));
        assertThat(row.status()).isEqualTo("ACCEPTED");
    }

    @Test
    void notify_url_only_on_to_deliver_and_null_without_phone() {
        keeperOf(arrival);
        BidEntity withPhone = bid(BidStatus.ARRIVED, "+225 07 07 07 07 07");
        bid(BidStatus.ARRIVED, null);

        List<StoreParcelResponse> rows = list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER);

        StoreParcelResponse first = rows.get(0);
        assertThat(first.trackingNumber()).isEqualTo(withPhone.getTrackingNumber());
        assertThat(first.notifyRecipientUrl()).startsWith("https://wa.me/2250707070707?text=");
        assertThat(first.notifyRecipientUrl()).doesNotContain(" ").doesNotContain("+");
        String text = decodedText(first.notifyRecipientUrl());
        assertThat(text).contains("Abidjan Cocody").contains(withPhone.getTrackingNumber())
                .contains("Apportez votre code");
        assertThat(rows.get(1).notifyRecipientUrl()).isNull();
        assertThat(rows.get(1).recipientShortName()).isEqualTo("Éloïse T.");

        // À recevoir, côté arrivée : le destinataire en initiales, mais pas encore de lien WhatsApp.
        page.clear();
        bid(BidStatus.IN_TRANSIT, "+2250707070707");
        StoreParcelResponse toReceive = list(keeper.getId(), arrival, StoreParcelTab.TO_RECEIVE).get(0);
        assertThat(toReceive.recipientShortName()).isEqualTo("Éloïse T.");
        assertThat(toReceive.notifyRecipientUrl()).isNull();
    }

    @Test
    void notify_message_uses_today_hours_in_store_time_zone_and_request_language() {
        keeperOf(arrival);
        bid(BidStatus.ARRIVED, "+2250707070707");

        // 23:30 UTC lundi = mardi 00:30 à Paris : les horaires de mardi, pas ceux de lundi.
        String fr = decodedText(list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER).get(0).notifyRecipientUrl());
        assertThat(fr).contains("10h-12h30, 14h-18h").doesNotContain("9h");

        messages(AppLanguage.EN);
        String en = decodedText(list(keeper.getId(), arrival, StoreParcelTab.TO_DELIVER).get(0).notifyRecipientUrl());
        assertThat(en).contains("10 AM-12:30 PM, 2 PM-6 PM").contains("Bring your code");
    }

    @Test
    void notify_message_says_closed_today_without_range() {
        StoreEntity closedTuesday = store(company.getId(), "Abidjan Cocody", "Europe/Paris",
                "{\"monday\":[{\"open\":\"09:00\",\"close\":\"19:00\"}]}");
        ReflectionTestUtils.setField(closedTuesday, "id", arrival.getId());
        when(stores.findById(arrival.getId())).thenReturn(Optional.of(closedTuesday));
        bid(BidStatus.ARRIVED, "+2250707070707");

        String text = decodedText(list(company.getId(), arrival, StoreParcelTab.TO_DELIVER).get(0)
                .notifyRecipientUrl());
        assertThat(text).contains("fermé aujourd'hui");
    }

    @Test
    void unusable_phone_gives_no_link() {
        bid(BidStatus.ARRIVED, "12");

        assertThat(list(company.getId(), arrival, StoreParcelTab.TO_DELIVER).get(0).notifyRecipientUrl()).isNull();
    }

    @Test
    void search_and_page_are_passed_folded_and_capped() {
        keeperOf(arrival);

        query.list(keeper.getId(), arrival.getId(), StoreParcelTab.TO_RECEIVE, "  Éloïse%_ Traoré ", 3, 500);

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

        query.list(keeper.getId(), arrival.getId(), StoreParcelTab.TO_DELIVER, "   ", -2, 0);

        verify(stores).findStoreParcelIds(eq(arrival.getId()), eq(company.getId()), eq("TO_DELIVER"),
                eq(""), eq("%"), eq("%"), anyString(), anyString(),
                eq(org.springframework.data.domain.PageRequest.of(0, 1)));
    }
}

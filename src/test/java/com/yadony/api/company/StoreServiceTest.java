package com.yadony.api.company;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessageSourceFactory;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.company.dto.StoreRequest;
import com.yadony.api.company.dto.StoreResponse;
import com.yadony.api.company.dto.StoreView;
import com.yadony.api.company.events.StoreArchivedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StoreServiceTest {

    private static final String PHONE = "+2250707070707";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final StoreRepository repository = mock(StoreRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CompanyPolicy policy = new CompanyPolicy(users, mock(com.yadony.api.gppro.CompanyProofRepository.class));
    private final AuditService audit = mock(AuditService.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final MessagesResolver resolver = mock(MessagesResolver.class);
    // lundi 30 novembre 2026, 10:00 UTC
    private final Instant now = Instant.parse("2026-11-30T10:00:00Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    private final List<StoreEntity> saved = new ArrayList<>();

    private StoreService service;
    private UserEntity company;
    private UserEntity other;
    private UserEntity notCompany;

    private static UserEntity user(boolean company) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
        u.setUsername("u" + u.getId().toString().substring(0, 8));
        if (company) {
            u.setGpPro(true);
            u.setBusinessName("Acme");
            u.setBusinessCountry("FR");
        }
        return u;
    }

    private static JsonNode json(String s) {
        try {
            return MAPPER.readTree(s);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final String HOURS = "{\"monday\":[{\"open\":\"09:00\",\"close\":\"19:00\"}]}";

    private StoreRequest request(String phone) {
        return new StoreRequest("Magasin de Paris 18e", "12 rue Marcadet, 75018 Paris", "Paris", "fr",
                new BigDecimal("48.8912345"), new BigDecimal("2.3456789"), phone, "Europe/Paris", json(HOURS));
    }

    @BeforeEach
    void setUp() {
        company = user(true);
        other = user(true);
        notCompany = user(false);
        for (UserEntity u : List.of(company, other, notCompany)) {
            when(users.findById(u.getId())).thenReturn(Optional.of(u));
        }
        when(repository.save(any())).thenAnswer(inv -> {
            StoreEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                ReflectionTestUtils.setField(e, "id", UUID.randomUUID());
                saved.add(e);
            }
            return e;
        });
        when(repository.findByIdAndCompanyIdAndStatus(any(), any(), any())).thenAnswer(inv ->
                saved.stream().filter(e -> e.getId().equals(inv.getArgument(0))
                        && e.getCompanyId().equals(inv.getArgument(1))
                        && e.getStatus() == inv.getArgument(2)).findFirst());
        when(repository.findByCompanyIdAndStatusOrderByNameAsc(any(), any())).thenAnswer(inv ->
                saved.stream().filter(e -> e.getCompanyId().equals(inv.getArgument(0))
                        && e.getStatus() == inv.getArgument(1)).toList());
        when(repository.countByCompanyIdAndStatus(any(), any())).thenAnswer(inv ->
                saved.stream().filter(e -> e.getCompanyId().equals(inv.getArgument(0))
                        && e.getStatus() == inv.getArgument(1)).count());
        Messages fr = new Messages(MessageSourceFactory.create(), AppLanguage.FR);
        when(resolver.forRequest()).thenReturn(fr);
        service = new StoreService(repository, users, policy, audit, events, clock,
                CompanyProperties.defaults(true, true), resolver, MAPPER);
    }

    private static void assertBusiness(Runnable call, HttpStatus status, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
    }

    @Test
    void non_company_cannot_create_403() {
        assertBusiness(() -> service.create(notCompany.getId(), request(null)), HttpStatus.FORBIDDEN, "company-required");
        verify(repository, never()).save(any());
    }

    @Test
    void non_company_cannot_list_update_or_archive_403() {
        UUID id = UUID.randomUUID();
        assertBusiness(() -> service.listForCompany(notCompany.getId()), HttpStatus.FORBIDDEN, "company-required");
        assertBusiness(() -> service.update(notCompany.getId(), id, request(null)), HttpStatus.FORBIDDEN, "company-required");
        assertBusiness(() -> service.archive(notCompany.getId(), id), HttpStatus.FORBIDDEN, "company-required");
    }

    @Test
    @SuppressWarnings("unchecked")
    void create_ok_and_audited_without_phone_in_audit() {
        StoreResponse created = service.create(company.getId(), request(PHONE));

        assertThat(created.id()).isNotNull();
        assertThat(created.name()).isEqualTo("Magasin de Paris 18e");
        assertThat(created.country()).isEqualTo("FR");
        assertThat(created.lat()).isEqualByComparingTo("48.891235");
        assertThat(created.lng()).isEqualByComparingTo("2.345679");
        assertThat(created.status()).isEqualTo("ACTIVE");
        assertThat(created.phoneE164()).isEqualTo(PHONE);
        assertThat(created.openNow()).isTrue();
        assertThat(created.nextChangeLabel()).isEqualTo("jusqu'à 19h");

        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(audit).log(eq("COMPANY_STORE"), eq(created.id()), eq("STORE_CREATED"), eq(company.getId()), payload.capture());
        assertThat(payload.getValue().toString()).doesNotContain("2250707070707").doesNotContain(PHONE);
        assertThat(payload.getValue().keySet()).noneMatch(k -> k.toLowerCase().contains("phone"));
    }

    @Test
    void create_locks_the_company_row_before_counting() {
        service.create(company.getId(), request(null));
        verify(users).lockForUpdate(company.getId());
    }

    @Test
    void create_blank_phone_is_stored_as_null() {
        assertThat(service.create(company.getId(), request("  ")).phoneE164()).isNull();
    }

    @Test
    void twenty_first_active_store_is_409() {
        for (int i = 0; i < 20; i++) {
            service.create(company.getId(), request(null));
        }
        assertBusiness(() -> service.create(company.getId(), request(null)), HttpStatus.CONFLICT, "store-limit-reached");
        assertThat(saved).hasSize(20);
    }

    @Test
    void archived_stores_do_not_count_toward_the_limit() {
        for (int i = 0; i < 20; i++) {
            service.create(company.getId(), request(null));
        }
        service.archive(company.getId(), saved.get(0).getId());
        assertThat(service.create(company.getId(), request(null)).id()).isNotNull();
    }

    @Test
    void create_rejects_invalid_phone_hours_and_timezone() {
        for (String bad : List.of("0707070707", "+0123456789", "+22507", "+2250707070707070707", "+22507abc0707", "07 07")) {
            assertBusiness(() -> service.create(company.getId(), request(bad)),
                    HttpStatus.UNPROCESSABLE_ENTITY, "store-phone-invalid");
        }
        StoreRequest badHours = new StoreRequest("N", "A", "Paris", "FR", BigDecimal.ONE, BigDecimal.ONE, null,
                "Europe/Paris", json("{\"monday\":[{\"open\":\"19:00\",\"close\":\"09:00\"}]}"));
        assertBusiness(() -> service.create(company.getId(), badHours), HttpStatus.UNPROCESSABLE_ENTITY, "store-hours-invalid");
        StoreRequest noHours = new StoreRequest("N", "A", "Paris", "FR", BigDecimal.ONE, BigDecimal.ONE, null,
                "Europe/Paris", null);
        assertBusiness(() -> service.create(company.getId(), noHours), HttpStatus.UNPROCESSABLE_ENTITY, "store-hours-invalid");
        StoreRequest badZone = new StoreRequest("N", "A", "Paris", "FR", BigDecimal.ONE, BigDecimal.ONE, null,
                "Mars/Olympus", json(HOURS));
        assertBusiness(() -> service.create(company.getId(), badZone), HttpStatus.UNPROCESSABLE_ENTITY, "store-timezone-invalid");
        verify(repository, never()).save(any());
    }

    @Test
    void update_changes_fields_and_is_audited_without_phone() {
        StoreResponse created = service.create(company.getId(), request(PHONE));
        StoreRequest edit = new StoreRequest("Nouveau nom", "1 rue X", "Lyon", "FR", new BigDecimal("45.75"),
                new BigDecimal("4.85"), null, "Europe/Paris", json("{\"tuesday\":[{\"open\":\"10:00\",\"close\":\"12:00\"}]}"));

        StoreResponse updated = service.update(company.getId(), created.id(), edit);

        assertThat(updated.id()).isEqualTo(created.id());
        assertThat(updated.name()).isEqualTo("Nouveau nom");
        assertThat(updated.phoneE164()).isNull();
        assertThat(updated.openNow()).isFalse(); // lundi : fermé
        assertThat(updated.nextChangeLabel()).isEqualTo("ouvre mardi, 10h");
        verify(audit).log(eq("COMPANY_STORE"), eq(created.id()), eq("STORE_UPDATED"), eq(company.getId()), anyMap());
    }

    @Test
    void update_other_company_store_is_404() {
        StoreResponse created = service.create(company.getId(), request(null));
        assertBusiness(() -> service.update(other.getId(), created.id(), request(null)),
                HttpStatus.NOT_FOUND, "store-not-found");
        assertBusiness(() -> service.update(company.getId(), UUID.randomUUID(), request(null)),
                HttpStatus.NOT_FOUND, "store-not-found");
    }

    @Test
    void archive_store_used_by_unfinished_trip_is_409_store_in_use() {
        StoreResponse created = service.create(company.getId(), request(null));
        when(repository.isUsedByUnfinishedTrip(created.id())).thenReturn(true);

        assertBusiness(() -> service.archive(company.getId(), created.id()), HttpStatus.CONFLICT, "store-in-use");

        assertThat(saved.get(0).getStatus()).isEqualTo(StoreStatus.ACTIVE);
        verify(events, never()).publishEvent(any(StoreArchivedEvent.class));
    }

    @Test
    void archive_locks_the_company_row_before_checking_trips() {
        // Même verrou que la sélection d'un magasin sur un trajet (StoreViews#claim) : archivage et création de
        // trajet se sérialisent, l'un voit toujours ce que l'autre a validé.
        StoreResponse created = service.create(company.getId(), request(null));
        org.mockito.Mockito.clearInvocations(users, repository);

        service.archive(company.getId(), created.id());

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(users, repository);
        order.verify(users).lockForUpdate(company.getId());
        order.verify(repository).findByIdAndCompanyIdAndStatus(created.id(), company.getId(), StoreStatus.ACTIVE);
        order.verify(repository).isUsedByUnfinishedTrip(created.id());
    }

    @Test
    void archive_free_store_publishes_StoreArchivedEvent() {
        StoreResponse created = service.create(company.getId(), request(null));
        when(repository.isUsedByUnfinishedTrip(created.id())).thenReturn(false);

        service.archive(company.getId(), created.id());

        assertThat(saved.get(0).getStatus()).isEqualTo(StoreStatus.ARCHIVED);
        verify(events).publishEvent(new StoreArchivedEvent(company.getId(), created.id()));
        verify(audit).log(eq("COMPANY_STORE"), eq(created.id()), eq("STORE_ARCHIVED"), eq(company.getId()), anyMap());
        // archivé : introuvable ensuite
        assertBusiness(() -> service.archive(company.getId(), created.id()), HttpStatus.NOT_FOUND, "store-not-found");
        assertThat(service.listForCompany(company.getId())).isEmpty();
    }

    @Test
    void archive_other_company_store_is_404() {
        StoreResponse created = service.create(company.getId(), request(null));
        assertBusiness(() -> service.archive(other.getId(), created.id()), HttpStatus.NOT_FOUND, "store-not-found");
        verify(events, never()).publishEvent(any(StoreArchivedEvent.class));
    }

    @Test
    void list_returns_only_own_active_stores() {
        service.create(company.getId(), request(PHONE));
        service.create(other.getId(), request(null));
        List<StoreResponse> mine = service.listForCompany(company.getId());
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).phoneE164()).isEqualTo(PHONE);
    }

    @Test
    void findActiveOwned_returns_entity_or_404() {
        StoreResponse created = service.create(company.getId(), request(null));
        assertThat(service.findActiveOwned(company.getId(), created.id()).getId()).isEqualTo(created.id());
        assertBusiness(() -> service.findActiveOwned(other.getId(), created.id()), HttpStatus.NOT_FOUND, "store-not-found");
    }

    @Test
    void view_hides_phone_when_not_requested() {
        StoreResponse created = service.create(company.getId(), request(PHONE));
        StoreEntity entity = saved.get(0);

        StoreView hidden = service.view(entity, now, false);
        StoreView shown = service.view(entity, now, true);

        assertThat(hidden.phoneE164()).isNull();
        assertThat(shown.phoneE164()).isEqualTo(PHONE);
        assertThat(hidden.id()).isEqualTo(created.id());
        assertThat(hidden.openingHours().get("monday").get(0).get("open").asText()).isEqualTo("09:00");
        assertThat(hidden.toString()).doesNotContain("2250707070707");
    }

    @Test
    void view_computes_open_now_in_the_store_timezone() {
        StoreRequest abidjan = new StoreRequest("Magasin d'Abidjan", "Cocody", "Abidjan", "CI",
                new BigDecimal("5.35"), new BigDecimal("-4.0"), null, "Africa/Abidjan",
                json("{\"monday\":[{\"open\":\"09:00\",\"close\":\"19:00\"}]}"));
        service.create(company.getId(), abidjan);
        StoreEntity entity = saved.get(0);

        // 18:30 UTC = 18:30 à Abidjan (ouvert), mais 19:30 à Paris (fermé si on lisait l'heure de Paris)
        StoreView v = service.view(entity, Instant.parse("2026-11-30T18:30:00Z"), false);
        assertThat(v.openNow()).isTrue();
        assertThat(v.nextChangeLabel()).isEqualTo("jusqu'à 19h");
        assertThat(service.view(entity, Instant.parse("2026-11-30T19:00:00Z"), false).openNow()).isFalse();
    }

    @Test
    void view_labels_in_french_and_english() {
        StoreRequest req = new StoreRequest("N", "A", "Paris", "FR", BigDecimal.ONE, BigDecimal.ONE, null, "UTC",
                json("{\"monday\":[{\"open\":\"09:30\",\"close\":\"19:00\"},{\"open\":\"21:00\",\"close\":\"00:00\"}],"
                        + "\"tuesday\":[{\"open\":\"09:00\",\"close\":\"12:00\"}]}"));
        service.create(company.getId(), req);
        StoreEntity e = saved.get(0);
        Messages en = new Messages(MessageSourceFactory.create(), AppLanguage.EN);
        Messages fr = new Messages(MessageSourceFactory.create(), AppLanguage.FR);

        Instant mondayNoon = Instant.parse("2026-11-30T12:00:00Z");
        Instant mondayEarly = Instant.parse("2026-11-30T07:00:00Z");
        Instant mondayLate = Instant.parse("2026-11-30T20:00:00Z");
        Instant mondayNight = Instant.parse("2026-11-30T22:00:00Z");
        Instant mondayAfterMidnight = Instant.parse("2026-12-01T00:30:00Z");

        when(resolver.forRequest()).thenReturn(fr);
        assertThat(service.view(e, mondayNoon, false).nextChangeLabel()).isEqualTo("jusqu'à 19h");
        assertThat(service.view(e, mondayEarly, false).nextChangeLabel()).isEqualTo("ouvre à 9h30");
        assertThat(service.view(e, mondayLate, false).nextChangeLabel()).isEqualTo("ouvre à 21h");
        assertThat(service.view(e, mondayNight, false).nextChangeLabel()).isEqualTo("jusqu'à minuit");
        assertThat(service.view(e, mondayAfterMidnight, false).nextChangeLabel()).isEqualTo("ouvre à 9h");

        when(resolver.forRequest()).thenReturn(en);
        assertThat(service.view(e, mondayNoon, false).nextChangeLabel()).isEqualTo("until 7 PM");
        assertThat(service.view(e, mondayEarly, false).nextChangeLabel()).isEqualTo("opens at 9:30 AM");
        assertThat(service.view(e, mondayNight, false).nextChangeLabel()).isEqualTo("until midnight");
    }

    @Test
    void view_label_for_a_later_day_and_for_never() {
        StoreRequest req = new StoreRequest("N", "A", "Paris", "FR", BigDecimal.ONE, BigDecimal.ONE, null, "UTC",
                json("{\"monday\":[{\"open\":\"09:00\",\"close\":\"19:00\"}]}"));
        service.create(company.getId(), req);
        StoreEntity e = saved.get(0);
        Instant mondayEvening = Instant.parse("2026-11-30T20:00:00Z");

        assertThat(service.view(e, mondayEvening, false).nextChangeLabel()).isEqualTo("ouvre lundi, 9h");
        when(resolver.forRequest()).thenReturn(new Messages(MessageSourceFactory.create(), AppLanguage.EN));
        assertThat(service.view(e, mondayEvening, false).nextChangeLabel()).isEqualTo("opens Monday, 9 AM");

        StoreRequest closed = new StoreRequest("N", "A", "Paris", "FR", BigDecimal.ONE, BigDecimal.ONE, null, "UTC",
                json("{}"));
        service.create(company.getId(), closed);
        StoreView never = service.view(saved.get(1), mondayEvening, false);
        assertThat(never.openNow()).isFalse();
        assertThat(never.nextChangeLabel()).isNull();
    }
}

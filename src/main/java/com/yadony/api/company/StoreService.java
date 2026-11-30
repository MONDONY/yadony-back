package com.yadony.api.company;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.company.dto.StoreRequest;
import com.yadony.api.company.dto.StoreResponse;
import com.yadony.api.company.dto.StoreView;
import com.yadony.api.company.events.StoreArchivedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Magasins d'une société : création, modification, archivage, et vue « ouvert / fermé » calculée dans le fuseau du
 * magasin. Seule une société (voir {@link CompanyPolicy#isCompany(UUID)}) gère ses magasins ; le téléphone n'entre
 * jamais dans l'audit ni dans un message d'erreur.
 */
@Service
public class StoreService {

    private static final Pattern E164 = Pattern.compile("^\\+[1-9]\\d{6,14}$");
    private static final String AUDIT_ENTITY = "COMPANY_STORE";

    private final StoreRepository repository;
    private final UserRepository users;
    private final CompanyPolicy policy;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final CompanyProperties properties;
    private final MessagesResolver messages;
    private final ObjectMapper mapper;

    public StoreService(StoreRepository repository, UserRepository users, CompanyPolicy policy, AuditService audit,
                        ApplicationEventPublisher events, Clock clock, CompanyProperties properties,
                        MessagesResolver messages, ObjectMapper mapper) {
        this.repository = repository;
        this.users = users;
        this.policy = policy;
        this.audit = audit;
        this.events = events;
        this.clock = clock;
        this.properties = properties;
        this.messages = messages;
        this.mapper = mapper;
    }

    @Transactional
    public StoreResponse create(UUID companyId, StoreRequest request) {
        // Verrou de la ligne de la société (UPDATE neutre, exécutable sous H2 comme sous Postgres) : deux créations
        // simultanées ne dépassent pas le plafond.
        users.lockForUpdate(companyId);
        UserEntity company = users.findById(companyId).orElse(null);
        if (!policy.isCompany(company)) {
            throw companyRequired();
        }
        Prepared p = prepare(request);
        int max = properties.maxActiveStores();
        if (repository.countByCompanyIdAndStatus(companyId, StoreStatus.ACTIVE) >= max) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "store-limit-reached",
                    "problem.store-limit-reached", max);
        }
        StoreEntity store = repository.save(new StoreEntity(companyId, p.name, p.addressLabel, p.city, p.country,
                p.lat, p.lng, p.phone, p.timezone, p.hours));
        audit.log(AUDIT_ENTITY, store.getId(), "STORE_CREATED", companyId, auditPayload(companyId));
        return response(store);
    }

    @Transactional
    public StoreResponse update(UUID companyId, UUID storeId, StoreRequest request) {
        requireCompany(companyId);
        StoreEntity store = findActiveOwned(companyId, storeId);
        Prepared p = prepare(request);
        store.edit(p.name, p.addressLabel, p.city, p.country, p.lat, p.lng, p.phone, p.timezone, p.hours);
        repository.save(store);
        audit.log(AUDIT_ENTITY, storeId, "STORE_UPDATED", companyId, auditPayload(companyId));
        return response(store);
    }

    /**
     * Archive le magasin : refusé (409 {@code store-in-use}) s'il est le magasin de départ ou d'arrivée d'un trajet
     * non terminé. Publie {@link StoreArchivedEvent} (les magasiniers rattachés en sont détachés ailleurs).
     */
    @Transactional
    public void archive(UUID companyId, UUID storeId) {
        requireCompany(companyId);
        // Même verrou que le choix d'un magasin sur un trajet (StoreViews#claim) : un trajet en cours de création
        // avec ce magasin est validé avant que l'on regarde s'il l'utilise, ou il ne trouvera plus le magasin.
        users.lockForUpdate(companyId);
        StoreEntity store = findActiveOwned(companyId, storeId);
        if (repository.isUsedByUnfinishedTrip(storeId)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "store-in-use", "problem.store-in-use");
        }
        store.archive();
        repository.save(store);
        audit.log(AUDIT_ENTITY, storeId, "STORE_ARCHIVED", companyId, auditPayload(companyId));
        events.publishEvent(new StoreArchivedEvent(companyId, storeId));
    }

    @Transactional(readOnly = true)
    public List<StoreResponse> listForCompany(UUID companyId) {
        requireCompany(companyId);
        return repository.findByCompanyIdAndStatusOrderByNameAsc(companyId, StoreStatus.ACTIVE).stream()
                .map(this::response).toList();
    }

    /** Le magasin ACTIVE de cette société ; 404 {@code store-not-found} sinon (autre société, archivé, inconnu). */
    @Transactional(readOnly = true)
    public StoreEntity findActiveOwned(UUID companyId, UUID storeId) {
        return repository.findByIdAndCompanyIdAndStatus(storeId, companyId, StoreStatus.ACTIVE)
                .orElseThrow(StoreService::notFound);
    }

    /**
     * Le magasin tel qu'on le montre : ouvert ou fermé et prochain changement, dans le fuseau du magasin et la langue
     * de la requête. Le téléphone n'est inclus que si {@code withPhone}.
     */
    public StoreView view(StoreEntity store, Instant now, boolean withPhone) {
        StoreHours hours = StoreHours.parse(readJson(store.getOpeningHours()));
        ZonedDateTime local = now.atZone(ZoneId.of(store.getTimezone()));
        Messages m = messages.forRequest();
        String label = hours.nextChange(local).map(change -> nextChangeLabel(change, local, m)).orElse(null);
        return new StoreView(store.getId(), store.getName(), store.getAddressLabel(), store.getCity(),
                store.getCountry(), store.getLat(), store.getLng(), store.getTimezone(), hours.toJson(),
                hours.openAt(local), label, withPhone ? store.getPhoneE164() : null);
    }

    /**
     * Plages du jour d'un magasin, lues sur sa vue ({@link #view}) : le jour est celui de {@code now} dans le fuseau
     * du magasin ({@link StoreView#timezone()}), jamais en UTC. « 10h-12h30, 14h-18h » en français, « 10 AM-12:30 PM,
     * 2 PM-6 PM » en anglais ; {@code null} si le magasin est fermé ce jour-là.
     */
    static String todayHours(StoreView view, Instant now, Messages m) {
        DayOfWeek today = now.atZone(ZoneId.of(view.timezone())).getDayOfWeek();
        JsonNode ranges = view.openingHours() == null ? null : view.openingHours().get(dayKey(today));
        if (ranges == null || !ranges.isArray() || ranges.isEmpty()) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        for (JsonNode range : ranges) {
            if (!out.isEmpty()) {
                out.append(", ");
            }
            out.append(timeText(LocalTime.parse(range.get("open").asText()), m)).append('-')
                    .append(timeText(LocalTime.parse(range.get("close").asText()), m));
        }
        return out.toString();
    }

    private StoreResponse response(StoreEntity store) {
        StoreView v = view(store, clock.instant(), true);
        return new StoreResponse(v.id(), v.name(), v.addressLabel(), v.city(), v.country(), v.lat(), v.lng(),
                v.phoneE164(), v.timezone(), v.openingHours(), store.getStatus().name(), v.openNow(),
                v.nextChangeLabel());
    }

    private void requireCompany(UUID companyId) {
        if (!policy.isCompany(companyId)) {
            throw companyRequired();
        }
    }

    private Prepared prepare(StoreRequest r) {
        StoreHours hours = StoreHours.parse(r.openingHours());
        String phone = r.phoneE164() == null || r.phoneE164().isBlank() ? null : r.phoneE164().trim();
        if (phone != null && !E164.matcher(phone).matches()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "store-phone-invalid",
                    "problem.store-phone-invalid");
        }
        String timezone = r.timezone() == null ? "" : r.timezone().trim();
        if (!ZoneId.getAvailableZoneIds().contains(timezone)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "store-timezone-invalid",
                    "problem.store-timezone-invalid");
        }
        return new Prepared(r.name().trim(), r.addressLabel().trim(), r.city().trim(),
                r.country().trim().toUpperCase(Locale.ROOT), r.lat().setScale(6, RoundingMode.HALF_UP),
                r.lng().setScale(6, RoundingMode.HALF_UP), phone, timezone,
                writeJson(hours.toJson()));
    }

    private record Prepared(String name, String addressLabel, String city, String country, BigDecimal lat,
                            BigDecimal lng, String phone, String timezone, String hours) {}

    private static String nextChangeLabel(StoreHours.Change change, ZonedDateTime now, Messages m) {
        String time = timeText(change.at(), m);
        if (!change.opens()) {
            return m.get("store.next-change.until", time);
        }
        if (change.day() == now.getDayOfWeek() && change.at().isAfter(now.toLocalTime())) {
            return m.get("store.next-change.opens-today", time);
        }
        return m.get("store.next-change.opens", m.get("store.day." + dayKey(change.day())), time);
    }

    private static String dayKey(DayOfWeek day) {
        return day.name().toLowerCase(Locale.ROOT);
    }

    /** « 19h », « 9h30 » en français ; « 7 PM », « 9:30 AM » en anglais ; minuit dit « minuit » / « midnight ». */
    private static String timeText(LocalTime t, Messages m) {
        if (LocalTime.MIDNIGHT.equals(t)) {
            return m.get("store.time.midnight");
        }
        if (m.language() == AppLanguage.FR) {
            return t.getMinute() == 0 ? t.getHour() + "h" : t.getHour() + "h" + String.format("%02d", t.getMinute());
        }
        int hour12 = t.getHour() % 12 == 0 ? 12 : t.getHour() % 12;
        String suffix = t.getHour() < 12 ? "AM" : "PM";
        return t.getMinute() == 0 ? hour12 + " " + suffix : hour12 + ":" + String.format("%02d", t.getMinute()) + " " + suffix;
    }

    /** Lit le jsonb ; sous H2 la valeur revient en chaîne JSON enveloppée, qu'on déballe (sans effet sous Postgres). */
    private JsonNode readJson(String json) {
        try {
            JsonNode node = mapper.readTree(json);
            return node.isTextual() ? mapper.readTree(node.asText()) : node;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Horaires de magasin illisibles", e);
        }
    }

    private String writeJson(JsonNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Horaires de magasin non sérialisables", e);
        }
    }

    /** Jamais le téléphone, ni le nom ni l'adresse : l'audit est immuable. */
    private static Map<String, Object> auditPayload(UUID companyId) {
        return Map.of("companyId", companyId.toString());
    }

    private static YadonyBusinessException companyRequired() {
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "company-required",
                "problem.store-company-required");
    }

    private static YadonyBusinessException notFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "store-not-found",
                "problem.store-not-found");
    }

    /** Même réponse qu'un magasin introuvable : utilisé par le contrôleur quand le drapeau est éteint. */
    static YadonyBusinessException disabled() {
        return notFound();
    }
}

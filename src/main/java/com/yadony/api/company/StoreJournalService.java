package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.company.dto.StoreJournalEntry;
import com.yadony.api.company.port.BidEventsAtStore;
import com.yadony.api.company.port.BidEventsAtStore.BidEventLine;
import com.yadony.api.company.port.ExternalParcelsAtStore;
import com.yadony.api.company.port.ExternalParcelsAtStore.JournalLine;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Journal du jour d'un magasin ({@code GET /company/stores/{storeId}/journal?date=YYYY-MM-DD}) : les gestes faits à ce
 * magasin ce jour-là, colis Yadony (étapes du suivi dont le {@code store_id} est ce magasin) et colis hors Yadony
 * (étapes dont le {@code store_id} est ce magasin), du plus récent au plus ancien, {@value #MAX_ENTRIES} lignes au plus.
 *
 * <p>Le jour est celui du fuseau du magasin ({@code company_stores.timezone}), de minuit à minuit local : un geste de
 * 23:30 UTC à Paris appartient au lendemain. Sans {@code date} : aujourd'hui dans ce fuseau. Fuseau illisible : UTC. Les
 * droits de lecture sont ceux de « Colis du magasin » ({@link StoreReadAccess}) ; drapeau des colis hors Yadony
 * éteint : seulement des colis Yadony. Chaque ligne ne porte que le numéro de suivi, l'étape, l'heure et le prénom de
 * l'auteur (jamais de nom complet, de téléphone ni de montant).
 */
@Service
public class StoreJournalService {

    static final int MAX_ENTRIES = 500;

    private static final String APP = "APP";
    private static final String EXTERNAL = "EXTERNAL";

    private final StoreReadAccess access;
    private final BidEventsAtStore bidEvents;
    private final ExternalParcelsAtStore external;
    private final UserRepository users;
    private final MessagesResolver messages;
    private final Clock clock;

    public StoreJournalService(StoreReadAccess access, BidEventsAtStore bidEvents, ExternalParcelsAtStore external,
                               UserRepository users, MessagesResolver messages, Clock clock) {
        this.access = access;
        this.bidEvents = bidEvents;
        this.external = external;
        this.users = users;
        this.messages = messages;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<StoreJournalEntry> journal(UUID callerId, UUID storeId, LocalDate date) {
        StoreEntity store = access.readableStore(callerId, storeId);
        ZoneId zone = zoneOf(store);
        LocalDate day = date != null ? date : LocalDate.ofInstant(clock.instant(), zone);
        Instant from = day.atStartOfDay(zone).toInstant();
        Instant to = day.plusDays(1).atStartOfDay(zone).toInstant();

        List<BidEventLine> app = bidEvents.eventsAtStore(store.getId(), from, to);
        List<JournalLine> outside = external.journal(store.getId(), from, to);
        Map<UUID, String> firstNames = firstNames(app, outside);
        Messages m = messages.forRequest();

        List<StoreJournalEntry> entries = new ArrayList<>(app.size() + outside.size());
        for (BidEventLine e : app) {
            entries.add(new StoreJournalEntry(e.at(), APP, e.bidId(), null, e.trackingNumber(), e.step(),
                    label(m, "app", e.step()), firstName(firstNames, e.actorId())));
        }
        for (JournalLine e : outside) {
            entries.add(new StoreJournalEntry(e.at(), EXTERNAL, null, e.parcelId(), e.trackingNumber(), e.step(),
                    label(m, "external", e.step()), firstName(firstNames, e.actorId())));
        }
        entries.sort(Comparator.comparing(StoreJournalEntry::at).reversed());
        return entries.size() > MAX_ENTRIES ? new ArrayList<>(entries.subList(0, MAX_ENTRIES)) : entries;
    }

    private static String firstName(Map<UUID, String> firstNames, UUID actorId) {
        return actorId == null ? null : firstNames.get(actorId);
    }

    private static ZoneId zoneOf(StoreEntity store) {
        try {
            return ZoneId.of(store.getTimezone());
        } catch (DateTimeException | NullPointerException e) {
            return ZoneOffset.UTC;
        }
    }

    /** Libellé de l'étape ({@code store.journal.<type>.<étape>}) ; à défaut, le type de l'étape lui-même. */
    private static String label(Messages m, String type, String step) {
        return m.find("store.journal." + type + "." + step).orElse(step);
    }

    /** Prénoms des auteurs, lus en une fois ; un auteur inconnu ou sans prénom n'a pas d'entrée. */
    private Map<UUID, String> firstNames(List<BidEventLine> app, List<JournalLine> outside) {
        List<UUID> ids = new ArrayList<>();
        app.stream().map(BidEventLine::actorId).filter(Objects::nonNull).forEach(ids::add);
        outside.stream().map(JournalLine::actorId).filter(Objects::nonNull).forEach(ids::add);
        List<UUID> distinct = ids.stream().distinct().toList();
        if (distinct.isEmpty()) {
            return Map.of();
        }
        return users.findAllById(distinct).stream()
                .filter(u -> u.getFirstName() != null && !u.getFirstName().isBlank())
                .collect(Collectors.toMap(UserEntity::getId, u -> u.getFirstName().trim(), (a, b) -> a));
    }
}

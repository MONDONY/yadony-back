package com.yadony.api.externalparcels;

import com.yadony.api.common.AccentFolding;
import com.yadony.api.common.PublicNameFormatter;
import com.yadony.api.common.tracking.TrackingNumbers;
import com.yadony.api.company.port.ExternalParcelsAtStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Les colis hors Yadony du guichet d'un magasin ({@link ExternalParcelsAtStore}, défini dans {@code company/}) : lecture
 * seule, par les dépôts de ce paquet. Drapeau éteint : vide, aucune lecture. Chaque liste est bornée ({@link #MAX_ROWS}
 * par côté) ; les noms sont chiffrés en base, la recherche {@code q} se fait donc sur les colis lus, pas en SQL.
 */
@Component
public class ExternalParcelsAtStoreAdapter implements ExternalParcelsAtStore {

    private static final Logger log = LoggerFactory.getLogger(ExternalParcelsAtStoreAdapter.class);

    /** Colis lus au plus par côté et par liste : un magasin en garde bien moins à la fois. */
    static final int MAX_ROWS = 500;

    private final ExternalParcelRepository parcels;
    private final ExternalParcelEventRepository events;
    private final ExternalParcelsProperties properties;

    ExternalParcelsAtStoreAdapter(ExternalParcelRepository parcels, ExternalParcelEventRepository events,
                                  ExternalParcelsProperties properties) {
        this.parcels = parcels;
        this.events = events;
        this.properties = properties;
    }

    @Override
    @Transactional(readOnly = true)
    public List<ExternalAtStore> toReceive(UUID storeId, String q) {
        if (!properties.enabled() || storeId == null) {
            return List.of();
        }
        PageRequest limit = PageRequest.of(0, MAX_ROWS);
        String number = exactNumber(q);
        List<ExternalAtStore> out = new java.util.ArrayList<>(build(warnIfCut(storeId, ARRIVAL,
                parcels.findAtArrivalStore(storeId, ExternalParcelStatus.WITH_TRAVELER, number, limit)), ARRIVAL, q));
        out.addAll(build(warnIfCut(storeId, DEPARTURE,
                parcels.findAtDepartureStore(storeId, ExternalParcelStatus.AT_DEPARTURE_STORE, number, limit)),
                DEPARTURE, q));
        out.sort(ORDER);
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public List<ExternalAtStore> toDeliver(UUID storeId, String q) {
        if (!properties.enabled() || storeId == null) {
            return List.of();
        }
        return build(warnIfCut(storeId, ARRIVAL, parcels.findAtArrivalStore(storeId, ExternalParcelStatus.ARRIVED,
                exactNumber(q), PageRequest.of(0, MAX_ROWS))), ARRIVAL, q);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ExternalAtStore> byTrackingNumber(String normalized) {
        if (!properties.enabled() || normalized == null || normalized.isBlank()) {
            return Optional.empty();
        }
        return parcels.findByTrackingNumber(normalized).flatMap(p -> single(p.getId()));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ExternalAtStore> byPublicToken(String token) {
        if (!properties.enabled() || !ExternalParcelTokens.isWellFormed(token)) {
            return Optional.empty();
        }
        return parcels.findByPublicTokenHash(ExternalParcelTokens.hash(token)).flatMap(p -> single(p.getId()));
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Integer> countAtDepartureStore(Collection<UUID> announcementIds) {
        if (!properties.enabled() || announcementIds == null || announcementIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Integer> counts = new HashMap<>();
        for (ExternalParcelRepository.TripCount c : parcels.countByAnnouncementIdInAndStatus(announcementIds,
                ExternalParcelStatus.AT_DEPARTURE_STORE)) {
            counts.merge(c.getAnnouncementId(), Math.toIntExact(c.getParcelCount()), Integer::sum);
        }
        return counts;
    }

    @Override
    @Transactional(readOnly = true)
    public List<JournalLine> journal(UUID storeId, Instant from, Instant to) {
        if (!properties.enabled() || storeId == null) {
            return List.of();
        }
        return events.findJournal(storeId, LocalDateTime.ofInstant(from, ZoneOffset.UTC),
                        LocalDateTime.ofInstant(to, ZoneOffset.UTC), PageRequest.of(0, MAX_ROWS)).stream()
                .map(r -> new JournalLine(r.getOccurredAt().toInstant(ZoneOffset.UTC), r.getParcelId(),
                        r.getTrackingNumber(), r.getType().name(), r.getActorId()))
                .toList();
    }

    /** Le numéro de suivi exact de la saisie, filtré en SQL ; vide si la saisie n'est pas un numéro complet. */
    private static String exactNumber(String q) {
        return TrackingNumbers.normalize(q).orElse("");
    }

    /**
     * Borne atteinte : les colis au-delà ne sont pas listés, sans que rien ne le dise. Une alerte dans les journaux, avec
     * le magasin et le côté seulement (jamais un nom, un numéro ou un téléphone).
     */
    private static List<ExternalParcelRepository.StoreRow> warnIfCut(UUID storeId, String side,
                                                                      List<ExternalParcelRepository.StoreRow> rows) {
        if (rows.size() >= MAX_ROWS) {
            log.warn("Colis hors Yadony du guichet tronqués à {} : magasin {}, côté {}", MAX_ROWS, storeId, side);
        }
        return rows;
    }

    private Optional<ExternalAtStore> single(UUID id) {
        return parcels.findStoreRowById(id).flatMap(row -> build(List.of(row), null, null).stream().findFirst());
    }

    /** Date de départ, puis numéro : la clé de tri des colis Yadony du magasin. */
    private static final Comparator<ExternalAtStore> ORDER = Comparator
            .comparing(ExternalAtStore::departureDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ExternalAtStore::trackingNumber);

    /**
     * Les lignes lues, avec les noms déchiffrés, filtrées par {@code q} (le prénom du destinataire n'est cherchable que
     * côté arrivée : on n'y voit pas son nom côté départ). {@code side} nul : une recherche, sans filtre.
     */
    private List<ExternalAtStore> build(List<ExternalParcelRepository.StoreRow> rows, String side, String q) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<UUID, ExternalParcelEntity> byId = parcels.findAllById(rows.stream()
                        .map(ExternalParcelRepository.StoreRow::getId).toList()).stream()
                .collect(Collectors.toMap(ExternalParcelEntity::getId, Function.identity(), (a, b) -> a));
        Search search = Search.of(q);
        return rows.stream().map(row -> {
            ExternalParcelEntity p = byId.get(row.getId());
            if (p == null) {
                return null;
            }
            String sender = shortName(p.getSenderName());
            String recipient = shortName(p.getRecipientName());
            if (side != null && !search.matches(p.getTrackingNumber(), sender,
                    ARRIVAL.equals(side) ? recipient : null)) {
                return null;
            }
            return new ExternalAtStore(p.getId(), p.getTrackingNumber(), p.getContentCategory(), p.getWeightKg(),
                    sender, recipient, p.getStatus().name(), row.getAnnouncementId(), side,
                    row.getDepartureCity() + " → " + row.getArrivalCity(), row.getDepartureDate(),
                    row.getCompanyId(), row.getDepartureStoreId(), row.getArrivalStoreId());
        }).filter(java.util.Objects::nonNull).toList();
    }

    /** Prénom et initiale ; {@code null} pour un colis anonymisé ou sans nom. */
    private static String shortName(String fullName) {
        return fullName == null || fullName.isBlank() ? null : PublicNameFormatter.shortName(fullName);
    }

    /**
     * Saisie de recherche, mêmes règles que « Colis du magasin » côté Yadony : numéro contenant la saisie (majuscules),
     * ou prénom commençant par son premier mot (sans casse ni accent). Le nom de famille n'est jamais montré qu'en
     * initiale : on ne cherche que sur le prénom.
     */
    private record Search(String number, String firstWord) {

        static Search of(String q) {
            String cleaned = q == null ? "" : q.trim().replaceAll("\\s+", " ");
            if (cleaned.isEmpty()) {
                return new Search("", "");
            }
            // Un numéro saisi à la façon d'un lecteur (« don 77b1mn3p ») se compare sous sa forme enregistrée.
            String number = TrackingNumbers.normalize(cleaned).orElse(cleaned.toUpperCase(Locale.ROOT));
            return new Search(number, AccentFolding.fold(cleaned).split(" ")[0]);
        }

        boolean matches(String trackingNumber, String senderShortName, String recipientShortName) {
            if (number.isEmpty()) {
                return true;
            }
            return trackingNumber.toUpperCase(Locale.ROOT).contains(number)
                    || startsWithFirstWord(senderShortName) || startsWithFirstWord(recipientShortName);
        }

        private boolean startsWithFirstWord(String shortName) {
            return shortName != null && AccentFolding.fold(shortName).startsWith(firstWord);
        }
    }
}

package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AccentFolding;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.Msisdn;
import com.yadony.api.common.PageResponse;
import com.yadony.api.common.PublicNameFormatter;
import com.yadony.api.common.PublicTextSanitizer;
import com.yadony.api.common.WhatsAppLinks;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.company.dto.StoreParcelResponse;
import com.yadony.api.company.port.ExternalParcelsAtStore;
import com.yadony.api.company.port.ExternalParcelsAtStore.ExternalAtStore;
import com.yadony.api.company.dto.StoreView;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.reception.BidRecipientLinkEntity;
import com.yadony.api.matching.reception.BidRecipientLinkRepository;
import com.yadony.api.matching.reception.ReceptionLinkStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * « Colis du magasin » (spec §6 « Prévenir par WhatsApp », §8 Magasinier, écran 31) : les colis à recevoir et à
 * livrer d'un magasin, pour son magasinier ou pour la société.
 *
 * <p>Droit de lecture : la société propriétaire du magasin, ou un magasinier dont le lien ACCEPTED de rôle STOREKEEPER
 * désigne ce magasin, magasin ACTIVE et appartenant à la société du lien (même cohérence que
 * {@code TrackingActorPolicy}, relue ici par les dépôts de {@code company/}), KYC VERIFIED vérifié à chaque appel.
 * Sinon 403 {@code wrong-store}. Drapeau {@code yadony.company.stores.enabled} éteint, magasin inconnu ou archivé :
 * 404 {@code store-not-found}.
 *
 * <p>Ce que montre une ligne (décision de relecture tour 1, T4) : jamais de montant ni de téléphone en clair ;
 * l'expéditeur en prénom + initiale partout ; le destinataire en prénom + initiale seulement sur les lignes du côté
 * arrivée, jamais s'il a refusé le colis (lien de réception DECLINED, même règle que le voyageur) ; la liste dit
 * seulement si on peut le prévenir ({@code canNotifyRecipient}), le lien WhatsApp s'obtient colis par colis
 * ({@link #notifyLink}), tracé.
 */
@Service
public class StoreParcelQuery {

    static final int MAX_PAGE_SIZE = 100;

    /**
     * Table de {@link AccentFolding} en minuscules puis en majuscules, appliquée en SQL avant {@code lower()} : une
     * base en locale C ne met pas « É » en minuscule, « Éloïse » ne se trouverait pas en cherchant « eloise ».
     */
    static final String ACCENTED_BOTH_CASES = AccentFolding.ACCENTED + AccentFolding.ACCENTED.toUpperCase(Locale.ROOT);
    static final String UNACCENTED_BOTH_CASES =
            AccentFolding.UNACCENTED + AccentFolding.UNACCENTED.toUpperCase(Locale.ROOT);

    /** Statuts d'un colis attendu ou présent au magasin d'arrivée : la ligne est « côté arrivée ». */
    private static final Set<BidStatus> ARRIVAL_SIDE = EnumSet.of(BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT,
            BidStatus.ARRIVED);

    /** Statuts d'un colis attendu ou reçu au magasin de départ, pas encore remis au voyageur : « côté départ ». */
    private static final Set<BidStatus> DEPARTURE_SIDE = EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER);

    /** Valeurs de {@link StoreParcelResponse#side()}. */
    static final String SIDE_DEPARTURE = "DEPARTURE";
    static final String SIDE_ARRIVAL = "ARRIVAL";

    private final StoreRepository stores;
    private final StoreReadAccess access;
    private final BidRepository bids;
    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final BidRecipientLinkRepository receptionLinks;
    private final ExternalParcelsAtStore external;
    private final StoreService storeService;
    private final MessagesResolver messages;
    private final AuditService audit;
    private final Clock clock;

    public StoreParcelQuery(StoreRepository stores, StoreReadAccess access, BidRepository bids,
                            AnnouncementRepository announcements, UserRepository users,
                            BidRecipientLinkRepository receptionLinks, ExternalParcelsAtStore external,
                            StoreService storeService, MessagesResolver messages, AuditService audit, Clock clock) {
        this.stores = stores;
        this.access = access;
        this.external = external;
        this.bids = bids;
        this.announcements = announcements;
        this.users = users;
        this.receptionLinks = receptionLinks;
        this.storeService = storeService;
        this.messages = messages;
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * Colis du magasin. Les colis hors Yadony n'y figurent que sur demande ({@code includeExternal}, faux par défaut :
     * l'app mobile ne sait pas traiter une ligne {@code EXTERNAL}) ; sans elle, ni ligne hors Yadony ni compte de ces
     * colis dans {@code tripParcelCount}, comme avant. Sans colis hors Yadony (non demandés, drapeau éteint, ou aucun ne correspond), la page est
     * celle de la requête SQL, comme avant. Sinon la page porte sur la liste fusionnée : même clé de tri (date de départ,
     * puis numéro), et pour lire la page {@code p} on prend les {@code (p+1) * size} premiers colis Yadony et tous les
     * colis hors Yadony (bornés par le port), on les fusionne dans l'ordre de chaque liste, puis on découpe.
     */
    @Transactional(readOnly = true)
    public PageResponse<StoreParcelResponse> list(UUID callerId, UUID storeId, StoreParcelTab tab, String q,
                                                  boolean includeExternal, int page, int size) {
        StoreEntity store = readableStore(callerId, storeId);

        Search search = Search.of(q);
        int pageNo = Math.max(page, 0);
        int pageSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        List<ExternalAtStore> externalParcels = !includeExternal ? List.of()
                : tab == StoreParcelTab.TO_RECEIVE ? external.toReceive(store.getId(), q)
                : external.toDeliver(store.getId(), q);
        if (externalParcels == null || externalParcels.isEmpty()) {
            Page<UUID> ids = stores.findStoreParcelIds(store.getId(), store.getCompanyId(), tab.name(),
                    search.folded(), search.numberPattern(), search.namePrefix(), ACCENTED_BOTH_CASES,
                    UNACCENTED_BOTH_CASES, PageRequest.of(pageNo, pageSize));
            List<StoreParcelResponse> rows = rows(ids.getContent(), store, includeExternal);
            return new PageResponse<>(rows, ids.getNumber(), ids.getSize(), ids.getTotalElements(),
                    ids.getTotalPages(), ids.isLast());
        }
        int wanted = (int) Math.min((long) (pageNo + 1) * pageSize, Integer.MAX_VALUE);
        Page<UUID> ids = stores.findStoreParcelIds(store.getId(), store.getCompanyId(), tab.name(), search.folded(),
                search.numberPattern(), search.namePrefix(), ACCENTED_BOTH_CASES, UNACCENTED_BOTH_CASES,
                PageRequest.of(0, wanted));
        List<StoreParcelResponse> merged = merge(rows(ids.getContent(), store, true), externalRows(externalParcels));
        long total = ids.getTotalElements() + externalParcels.size();
        int from = (int) Math.min((long) pageNo * pageSize, merged.size());
        int to = Math.min(from + pageSize, merged.size());
        int totalPages = (int) ((total + pageSize - 1) / pageSize);
        return new PageResponse<>(merged.subList(from, to), pageNo, pageSize, total, totalPages,
                pageNo + 1 >= totalPages);
    }

    /** Date de départ (sans date en dernier), puis numéro : la clé de tri de la liste. */
    private static final Comparator<StoreParcelResponse> ROW_ORDER = Comparator
            .comparing(StoreParcelResponse::departureDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(StoreParcelResponse::trackingNumber, Comparator.nullsLast(Comparator.naturalOrder()));

    /**
     * Fusion de deux listes déjà triées, chacune gardant son ordre (le tri SQL des colis Yadony n'est jamais refait en
     * Java : la collation de la base peut différer de l'ordre des chaînes).
     */
    private static List<StoreParcelResponse> merge(List<StoreParcelResponse> a, List<StoreParcelResponse> b) {
        List<StoreParcelResponse> out = new ArrayList<>(a.size() + b.size());
        int i = 0;
        int j = 0;
        while (i < a.size() && j < b.size()) {
            out.add(ROW_ORDER.compare(a.get(i), b.get(j)) <= 0 ? a.get(i++) : b.get(j++));
        }
        out.addAll(a.subList(i, a.size()));
        out.addAll(b.subList(j, b.size()));
        return out;
    }

    /** Lignes des colis hors Yadony : jamais de téléphone ni de montant, destinataire côté arrivée seulement. */
    private List<StoreParcelResponse> externalRows(List<ExternalAtStore> parcels) {
        Map<UUID, Integer> counts = tripParcelCounts(parcels.stream()
                .filter(p -> ExternalParcelsAtStore.DEPARTURE.equals(p.side()))
                .map(ExternalAtStore::announcementId).distinct().toList(), true);
        return parcels.stream().map(p -> {
            boolean departure = ExternalParcelsAtStore.DEPARTURE.equals(p.side());
            boolean arrived = !departure && "ARRIVED".equals(p.status());
            return new StoreParcelResponse(null, p.trackingNumber(), p.contentCategory(), p.weightKg(),
                    p.senderShortName(), departure ? null : p.recipientShortName(), p.status(), p.departureDate(),
                    p.routeLabel(), arrived, p.side(), p.announcementId(),
                    departure ? counts.getOrDefault(p.announcementId(), 0) : null,
                    StoreParcelResponse.KIND_EXTERNAL, p.id());
        }).toList();
    }

    /**
     * Lien « Prévenir par WhatsApp » d'un colis (spec §6, écran 18), demandé au moment de l'ouvrir : mêmes droits que
     * la liste ; le colis doit être un colis du côté arrivée de ce magasin (sinon 403 {@code wrong-store}, sans rien
     * dire de son existence), ARRIVED et notifiable ({@link #notifiable}, sinon 422 {@code recipient-not-notifiable}).
     * Chaque lien remis est tracé ({@code STORE_RECIPIENT_NOTIFY_LINK}), jamais avec le numéro ni l'URL.
     */
    @Transactional
    public NotifyLink notifyLink(UUID callerId, UUID storeId, UUID bidId) {
        StoreEntity store = readableStore(callerId, storeId);
        BidEntity bid = bids.findById(bidId).orElseThrow(StoreReadAccess::wrongStore);
        AnnouncementEntity trip = announcements.findById(bid.getAnnouncementId())
                .filter(t -> arrivalTripOf(t, store))
                .orElseThrow(StoreReadAccess::wrongStore);
        BidRecipientLinkEntity link = receptionLinks.findByBidId(bid.getId()).orElse(null);
        if (!canNotify(bid, trip, store, link)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "recipient-not-notifiable",
                    "problem.recipient-not-notifiable");
        }
        String url = notice(store, messages.forRequest()).url(bid, phoneDigits(bid));
        audit.log("BID", bid.getId(), "STORE_RECIPIENT_NOTIFY_LINK", callerId,
                Map.of("storeId", store.getId().toString()));
        return new NotifyLink(url);
    }

    /** Réponse de {@link #notifyLink}. */
    public record NotifyLink(String url) {}

    /**
     * Le destinataire se prévient par WhatsApp seulement s'il n'a pas de compte rattaché qui a répondu (spec §6) :
     * pas de lien ou lien PENDING. CONFIRMED : il reçoit le push {@code PICKUP_UPDATED} dans l'app (et son numéro
     * peut être masqué). DECLINED : ce colis n'est pas pour lui ({@code hidesRecipientFromTraveler}).
     */
    private static boolean notifiable(BidRecipientLinkEntity link) {
        return link == null || link.getStatus() == ReceptionLinkStatus.PENDING;
    }

    /**
     * Seule règle « peut-on prévenir ce destinataire depuis ce magasin ? », lue par la liste
     * ({@code canNotifyRecipient}) ET par {@link #notifyLink} : trajet de la société dont c'est le magasin
     * d'arrivée, colis ARRIVED, destinataire notifiable ({@link #notifiable}), numéro exploitable.
     */
    static boolean canNotify(BidEntity bid, AnnouncementEntity trip, StoreEntity store,
                             BidRecipientLinkEntity link) {
        return trip != null && arrivalTripOf(trip, store) && bid.getStatus() == BidStatus.ARRIVED
                && notifiable(link) && phoneDigits(bid) != null;
    }

    /** Trajet créé par la société du magasin, dont ce magasin est le magasin d'arrivée. */
    private static boolean arrivalTripOf(AnnouncementEntity trip, StoreEntity store) {
        return store.getCompanyId().equals(trip.getTravelerId()) && store.getId().equals(trip.getArrivalStoreId());
    }

    /** Magasin ACTIVE lisible par l'appelant ({@link StoreReadAccess}). */
    private StoreEntity readableStore(UUID callerId, UUID storeId) {
        return access.readableStore(callerId, storeId);
    }

    private List<StoreParcelResponse> rows(List<UUID> ids, StoreEntity store, boolean includeExternal) {
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<UUID, BidEntity> byId = bids.findAllById(ids).stream()
                .collect(Collectors.toMap(BidEntity::getId, Function.identity(), (a, b) -> a));
        Map<UUID, AnnouncementEntity> trips = announcements.findAllById(byId.values().stream()
                        .map(BidEntity::getAnnouncementId).distinct().toList()).stream()
                .collect(Collectors.toMap(AnnouncementEntity::getId, Function.identity(), (a, b) -> a));
        Map<UUID, UserEntity> senders = users.findAllById(byId.values().stream().map(BidEntity::getSenderId)
                        .distinct().toList()).stream()
                .collect(Collectors.toMap(UserEntity::getId, Function.identity(), (a, b) -> a));
        Map<UUID, BidRecipientLinkEntity> links = receptionLinks.findByBidIdIn(byId.keySet()).stream()
                .collect(Collectors.toMap(BidRecipientLinkEntity::getBidId, Function.identity(), (a, b) -> a));
        Map<UUID, Integer> toHandOver = tripParcelCounts(trips.values().stream()
                .filter(t -> store.getId().equals(t.getDepartureStoreId())).map(AnnouncementEntity::getId).toList(),
                includeExternal);

        return ids.stream().map(byId::get).filter(java.util.Objects::nonNull).map(bid -> {
            AnnouncementEntity trip = trips.get(bid.getAnnouncementId());
            boolean departureSide = departureSide(bid, trip, store);
            boolean arrivalSide = !departureSide && trip != null && store.getId().equals(trip.getArrivalStoreId())
                    && ARRIVAL_SIDE.contains(bid.getStatus());
            BidRecipientLinkEntity link = links.get(bid.getId());
            boolean declined = link != null && link.getStatus().hidesRecipientFromTraveler();
            String recipient = arrivalSide && !declined && bid.getRecipientName() != null
                    ? PublicNameFormatter.shortName(bid.getRecipientName()) : null;
            boolean canNotify = canNotify(bid, trip, store, link);
            return new StoreParcelResponse(bid.getId(), bid.getTrackingNumber(), content(bid), bid.getWeightKg(),
                    senderShortName(senders.get(bid.getSenderId())), recipient, bid.getStatus().name(),
                    trip == null ? null : trip.getDepartureDate(),
                    trip == null ? null : trip.getDepartureCity() + " → " + trip.getArrivalCity(),
                    canNotify, departureSide ? SIDE_DEPARTURE : arrivalSide ? SIDE_ARRIVAL : null,
                    bid.getAnnouncementId(),
                    departureSide ? toHandOver.getOrDefault(bid.getAnnouncementId(), 0) : null,
                    StoreParcelResponse.KIND_APP, null);
        }).toList();
    }

    /**
     * Ligne du côté départ : trajet dont ce magasin est le magasin de départ, colis attendu (ACCEPTED) ou reçu et pas
     * encore remis au voyageur (HANDED_OVER, la liste écarte ceux qui ont une étape TRANSIT). Prime sur le côté
     * arrivée si un trajet avait le même magasin aux deux bouts.
     */
    private static boolean departureSide(BidEntity bid, AnnouncementEntity trip, StoreEntity store) {
        return trip != null && store.getId().equals(trip.getDepartureStoreId())
                && DEPARTURE_SIDE.contains(bid.getStatus());
    }

    /**
     * Colis de chaque trajet encore au magasin de départ, ceux que remet le lot « Remettre les N colis » : colis Yadony
     * ({@link StoreRepository#countParcelsToHandOver}) et colis hors Yadony ({@link ExternalParcelsAtStore#countAtDepartureStore}),
     * pour les seuls trajets dont ce magasin est le départ. Trajet absent de la table : 0.
     */
    private Map<UUID, Integer> tripParcelCounts(Collection<UUID> departureTripIds, boolean includeExternal) {
        if (departureTripIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Integer> counts = new HashMap<>();
        List<StoreRepository.TripParcelCount> app = stores.countParcelsToHandOver(departureTripIds);
        if (app != null) {
            app.forEach(c -> counts.merge(c.getAnnouncementId(), Math.toIntExact(c.getParcelCount()), Integer::sum));
        }
        Map<UUID, Integer> ext = includeExternal ? external.countAtDepartureStore(departureTripIds) : null;
        if (ext != null) {
            ext.forEach((id, n) -> counts.merge(id, n, Integer::sum));
        }
        return counts;
    }

    /** Description (contacts masqués), sinon les catégories : ce que le guichet doit reconnaître. */
    static String content(BidEntity bid) {
        String description = bid.getDescription();
        if (description != null && !description.isBlank()) {
            return PublicTextSanitizer.maskContacts(description.trim());
        }
        String categories = bid.getContentCategory();
        return categories == null || categories.isBlank() ? null : categories.trim();
    }

    /** Prénom et initiale ({@link UserEntity#publicDisplayName()}), jamais le nom complet. */
    private static String senderShortName(UserEntity sender) {
        if (sender == null) {
            return PublicNameFormatter.UNKNOWN;
        }
        return sender.publicDisplayName();
    }

    /**
     * Message « Prévenir par WhatsApp » (spec §6, écran 18) : nom du magasin, horaires du jour dans son fuseau,
     * « apportez votre code », dans la langue de la requête. Le numéro du colis est ajouté ligne par ligne.
     */
    private Notice notice(StoreEntity store, Messages m) {
        Instant now = clock.instant();
        StoreView view = storeService.view(store, now, false);
        String hours = StoreService.todayHours(view, now, m);
        String hoursSentence = hours == null ? m.get("store.parcels.notify.closed-today")
                : m.get("store.parcels.notify.hours-today", hours);
        return new Notice(view.name(), hoursSentence, m);
    }

    private record Notice(String storeName, String hoursSentence, Messages m) {

        /** {@code https://wa.me/<chiffres>?text=<message>}. */
        String url(BidEntity bid, String digits) {
            String text = m.get("store.parcels.notify.message", bid.getTrackingNumber(), storeName, hoursSentence);
            return WhatsAppLinks.waMe(digits, text);
        }
    }

    /** Numéro du destinataire en chiffres pour {@code wa.me} ; {@code null} absent ou inexploitable. */
    private static String phoneDigits(BidEntity bid) {
        String phone = bid.getRecipientPhone();
        if (phone == null || phone.isBlank()) {
            return null;
        }
        try {
            return Msisdn.normalize(phone);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Saisie de recherche : sans {@code %}, {@code _} ni {@code \} (jokers de LIKE), espaces resserrés.
     * {@code folded} (minuscules sans accent) est vide sans recherche ; {@code numberPattern} cherche dans le numéro ;
     * {@code namePrefix} est le début d'un prénom (premier mot seulement : le nom de famille n'est jamais montré
     * qu'en initiale, il ne doit pas pouvoir se deviner en cherchant).
     */
    record Search(String folded, String numberPattern, String namePrefix) {

        static Search of(String q) {
            String cleaned = q == null ? "" : q.replaceAll("[%_\\\\]", "").trim().replaceAll("\\s+", " ");
            if (cleaned.isEmpty()) {
                return new Search("", "%", "%");
            }
            String folded = AccentFolding.fold(cleaned);
            String firstWord = folded.split(" ")[0];
            return new Search(folded, "%" + cleaned.toUpperCase(Locale.ROOT) + "%", firstWord + "%");
        }
    }
}

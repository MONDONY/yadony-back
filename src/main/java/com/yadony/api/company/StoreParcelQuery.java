package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AccentFolding;
import com.yadony.api.common.Msisdn;
import com.yadony.api.common.PageResponse;
import com.yadony.api.common.PublicNameFormatter;
import com.yadony.api.common.PublicTextSanitizer;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.company.dto.StoreParcelResponse;
import com.yadony.api.company.dto.StoreView;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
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
 * arrivée ; le lien WhatsApp vers le destinataire seulement sur « À livrer ».
 */
@Service
public class StoreParcelQuery {

    static final int MAX_PAGE_SIZE = 100;
    private static final String WRONG_STORE = "wrong-store";
    private static final String WA_ME = "https://wa.me/";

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

    private final StoreRepository stores;
    private final CompanyMemberRepository members;
    private final BidRepository bids;
    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final StoreService storeService;
    private final CompanyProperties properties;
    private final MessagesResolver messages;
    private final Clock clock;

    public StoreParcelQuery(StoreRepository stores, CompanyMemberRepository members, BidRepository bids,
                            AnnouncementRepository announcements, UserRepository users, StoreService storeService,
                            CompanyProperties properties, MessagesResolver messages, Clock clock) {
        this.stores = stores;
        this.members = members;
        this.bids = bids;
        this.announcements = announcements;
        this.users = users;
        this.storeService = storeService;
        this.properties = properties;
        this.messages = messages;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public PageResponse<StoreParcelResponse> list(UUID callerId, UUID storeId, StoreParcelTab tab, String q,
                                                  int page, int size) {
        if (!properties.storesEnabled()) {
            throw StoreService.disabled();
        }
        StoreEntity store = stores.findById(storeId).filter(s -> s.getStatus() == StoreStatus.ACTIVE)
                .orElseThrow(StoreService::disabled);
        requireReader(callerId, store);

        Search search = Search.of(q);
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE));
        Page<UUID> ids = stores.findStoreParcelIds(store.getId(), store.getCompanyId(), tab.name(), search.folded(),
                search.numberPattern(), search.namePrefix(), ACCENTED_BOTH_CASES, UNACCENTED_BOTH_CASES, pageable);
        List<StoreParcelResponse> rows = rows(ids.getContent(), store, tab);
        return new PageResponse<>(rows, ids.getNumber(), ids.getSize(), ids.getTotalElements(), ids.getTotalPages(),
                ids.isLast());
    }

    /** La société du magasin, ou un de ses magasiniers (lien cohérent, KYC vérifié) ; 403 {@code wrong-store} sinon. */
    private void requireReader(UUID callerId, StoreEntity store) {
        if (store.getCompanyId().equals(callerId)) {
            return;
        }
        boolean keeper = members.findByMemberIdAndRoleAndStatus(callerId, CompanyMemberRole.STOREKEEPER,
                        CompanyMemberStatus.ACCEPTED).stream()
                .anyMatch(l -> store.getId().equals(l.getStoreId()) && store.getCompanyId().equals(l.getCompanyId()));
        if (!keeper) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, WRONG_STORE,
                    "problem.wrong-store.parcels");
        }
        UserEntity caller = users.findById(callerId).orElse(null);
        if (caller == null || caller.getKycStatus() != KycStatus.VERIFIED) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "storekeeper-kyc-required",
                    "problem.storekeeper-kyc-required");
        }
    }

    private List<StoreParcelResponse> rows(List<UUID> ids, StoreEntity store, StoreParcelTab tab) {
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
        Messages m = messages.forRequest();
        Notice notice = tab == StoreParcelTab.TO_DELIVER ? notice(store, m) : null;

        return ids.stream().map(byId::get).filter(java.util.Objects::nonNull).map(bid -> {
            AnnouncementEntity trip = trips.get(bid.getAnnouncementId());
            boolean arrivalSide = trip != null && store.getId().equals(trip.getArrivalStoreId())
                    && ARRIVAL_SIDE.contains(bid.getStatus());
            String recipient = arrivalSide && bid.getRecipientName() != null
                    ? PublicNameFormatter.shortName(bid.getRecipientName()) : null;
            String notifyUrl = notice != null && arrivalSide && bid.getStatus() == BidStatus.ARRIVED
                    ? notice.url(bid) : null;
            return new StoreParcelResponse(bid.getId(), bid.getTrackingNumber(), content(bid), bid.getWeightKg(),
                    senderShortName(senders.get(bid.getSenderId())), recipient, bid.getStatus().name(),
                    trip == null ? null : trip.getDepartureDate(),
                    trip == null ? null : trip.getDepartureCity() + " → " + trip.getArrivalCity(),
                    notifyUrl);
        }).toList();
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

    /** Prénom et initiale ({@link PublicNameFormatter#shortName}), jamais le nom complet. */
    private static String senderShortName(UserEntity sender) {
        if (sender == null) {
            return PublicNameFormatter.UNKNOWN;
        }
        String first = sender.getFirstName();
        if (first == null || first.isBlank()) {
            return PublicNameFormatter.shortName(sender.getUsername());
        }
        String last = sender.getLastName();
        return PublicNameFormatter.shortName(last == null ? first : first + " " + last);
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

        /** {@code https://wa.me/<chiffres>?text=<message>} ; {@code null} sans numéro exploitable. */
        String url(BidEntity bid) {
            String phone = bid.getRecipientPhone();
            if (phone == null || phone.isBlank()) {
                return null;
            }
            String digits;
            try {
                digits = Msisdn.normalize(phone);
            } catch (IllegalArgumentException e) {
                return null;
            }
            String text = m.get("store.parcels.notify.message", bid.getTrackingNumber(), storeName, hoursSentence);
            return WA_ME + digits + "?text=" + URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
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
            String folded = fold(cleaned);
            String firstWord = folded.split(" ")[0];
            return new Search(folded, "%" + cleaned.toUpperCase(Locale.ROOT) + "%", firstWord + "%");
        }

        private static String fold(String s) {
            String lower = s.toLowerCase(Locale.ROOT);
            StringBuilder out = new StringBuilder(lower.length());
            for (char c : lower.toCharArray()) {
                int i = AccentFolding.ACCENTED.indexOf(c);
                out.append(i >= 0 ? AccentFolding.UNACCENTED.charAt(i) : c);
            }
            return out.toString();
        }
    }
}

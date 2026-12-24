package com.yadony.api.admin;

import com.yadony.api.admin.dto.*;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.MatchingTextUtil;
import com.yadony.api.matching.*;
import com.yadony.api.payments.cash.PaymentMethod;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@RestController
@PreAuthorize("hasRole('ADMIN') and hasAuthority('BID_VIEW')")
public class AdminBidsController {

    private final BidRepository bidRepo;
    private final AnnouncementRepository announcementRepo;
    private final UserRepository userRepo;
    private final com.yadony.api.matching.BidGridItemRepository bidGridItemRepo;
    private final AdminBidDetailAssembler detailAssembler;
    private final AdminBidPhotoAssembler photoAssembler;
    private final AdminBidShoppingAssembler shoppingAssembler;
    private final Clock clock;

    public AdminBidsController(BidRepository bidRepo, AnnouncementRepository announcementRepo,
            UserRepository userRepo,
            com.yadony.api.matching.BidGridItemRepository bidGridItemRepo,
            AdminBidDetailAssembler detailAssembler, AdminBidPhotoAssembler photoAssembler,
            AdminBidShoppingAssembler shoppingAssembler, Clock clock) {
        this.bidRepo = bidRepo;
        this.announcementRepo = announcementRepo;
        this.userRepo = userRepo;
        this.bidGridItemRepo = bidGridItemRepo;
        this.detailAssembler = detailAssembler;
        this.photoAssembler = photoAssembler;
        this.shoppingAssembler = shoppingAssembler;
        this.clock = clock;
    }

    @GetMapping("/admin/bids")
    public ResponseEntity<Page<AdminBidListItemResponse>> listBids(
            @RequestParam(required = false) AdminBidView view,
            @RequestParam(required = false) BidStatus status,
            @RequestParam(required = false) UUID announcementId,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) AdminBidScope scope,
            @RequestParam(required = false) PaymentMethod paymentMethod,
            @RequestParam(required = false) String content,
            @RequestParam(required = false) AdminBidAlert alert,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime dateTo,
            @RequestParam(required = false) ParcelKind parcelKind,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            Authentication authentication) {

        // Le téléphone du destinataire n'est cherchable qu'avec USER_VIEW (jamais affiché en clair).
        boolean withRecipientPhone = AdminBidDetailAssembler.Access.of(authentication).users();
        LocalDateTime now = LocalDateTime.now(clock);
        Page<BidEntity> bidsPage = bidRepo.searchAdmin(
                AdminBidQuery.of(view, status, announcementId, query, scope, withRecipientPhone,
                        paymentMethod, content, alert, dateFrom, dateTo, now).withParcelKind(parcelKind),
                PageRequest.of(page, size));

        // Batch load announcements to avoid N+1
        Set<UUID> annIds = bidsPage.stream()
                .map(BidEntity::getAnnouncementId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, AnnouncementEntity> annMap = announcementRepo.findAllById(annIds).stream()
                .collect(Collectors.toMap(a -> a.getId(), a -> a));

        // Batch load users (senders + travelers)
        Set<UUID> userIds = new HashSet<>();
        bidsPage.forEach(b -> {
            if (b.getSenderId() != null) userIds.add(b.getSenderId());
        });
        annMap.values().forEach(a -> {
            if (a.getTravelerId() != null) userIds.add(a.getTravelerId());
        });
        Map<UUID, String> userNames = loadUserNames(userIds);

        Map<UUID, java.math.BigDecimal> gridNetByBid = gridNetByBid(
                bidsPage.stream().map(BidEntity::getId).filter(java.util.Objects::nonNull).toList());
        // Alerte de la page : calculée en SQL (une seule règle), jamais recalculée ici.
        Map<UUID, String> alerts = new HashMap<>();
        bidRepo.alertRanks(bidsPage.stream().map(BidEntity::getId).filter(Objects::nonNull).toList(),
                now, AdminBidQuery.lateBefore(now))
                .forEach(r -> AdminBidAlert.ofRank(r.getRank()).ifPresent(a -> alerts.put(r.getBidId(), a.name())));
        Page<AdminBidListItemResponse> result = bidsPage.map(b ->
                toBidListItem(b, annMap.get(b.getAnnouncementId()), userNames,
                        b.getId() != null ? gridNetByBid.get(b.getId()) : null,
                        b.getId() != null ? alerts.get(b.getId()) : null));
        return ResponseEntity.ok(result);
    }

    /** Nombres par vue : mêmes recherche et filtres que la liste, hors vue, statut, alerte et pagination. */
    @GetMapping("/admin/bids/counts")
    public ResponseEntity<AdminBidCountsResponse> countBids(
            @RequestParam(required = false) UUID announcementId,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) AdminBidScope scope,
            @RequestParam(required = false) PaymentMethod paymentMethod,
            @RequestParam(required = false) String content,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime dateTo,
            @RequestParam(required = false) ParcelKind parcelKind,
            Authentication authentication) {
        boolean withRecipientPhone = AdminBidDetailAssembler.Access.of(authentication).users();
        BidRepository.AdminCountsRow row = bidRepo.countAdmin(
                AdminBidQuery.of(null, null, announcementId, query, scope, withRecipientPhone,
                        paymentMethod, content, null, dateFrom, dateTo, LocalDateTime.now(clock))
                        .withParcelKind(parcelKind));
        return ResponseEntity.ok(AdminBidCountsResponse.of(row));
    }

    /**
     * Suggestions de la barre de recherche : cinq propositions au plus par groupe (expéditeurs,
     * voyageurs, destinataires, trajets, colis), mêmes colonnes repliées que la liste. Sous deux
     * caractères : groupes vides. Aucun téléphone dans la réponse.
     */
    @GetMapping("/admin/bids/suggest")
    public ResponseEntity<AdminBidSuggestResponse> suggest(@RequestParam(required = false) String q) {
        if (q == null || q.strip().length() < MIN_SUGGEST_CHARS) {
            return ResponseEntity.ok(AdminBidSuggestResponse.empty());
        }
        List<String> t = AdminBidQuery.tokensOf(q);
        String t1 = at(t, 0), t2 = at(t, 1), t3 = at(t, 2), t4 = at(t, 3);

        List<BidRepository.PersonCountRow> senders = bidRepo.suggestSenders(t1, t2, t3, t4);
        List<BidRepository.PersonCountRow> travelers = bidRepo.suggestTravelers(t1, t2, t3, t4);
        Set<UUID> ids = new HashSet<>();
        senders.forEach(r -> ids.add(r.getId()));
        travelers.forEach(r -> ids.add(r.getId()));
        Map<UUID, String> names = loadUserNames(ids);

        return ResponseEntity.ok(new AdminBidSuggestResponse(
                senders.stream().map(r -> person(r, names)).toList(),
                travelers.stream().map(r -> person(r, names)).toList(),
                bidRepo.suggestRecipients(t1, t2, t3, t4).stream()
                        .map(r -> new AdminBidSuggestResponse.Recipient(r.getName(), n(r.getTotal()))).toList(),
                bidRepo.suggestTrips(t1, t2, t3, t4).stream()
                        .map(r -> new AdminBidSuggestResponse.Trip(
                                MatchingTextUtil.corridorLabel(r.getDepartureCity(), r.getArrivalCity()),
                                r.getDepartureCity(), r.getArrivalCity(), n(r.getTotal()))).toList(),
                bidRepo.suggestParcels(t1, t2, t3, t4).stream()
                        .map(r -> new AdminBidSuggestResponse.Parcel(
                                r.getBidId(), r.getTrackingNumber(), r.getStatus(), r.getContent())).toList()));
    }

    private static final int MIN_SUGGEST_CHARS = 2;

    private static String at(List<String> tokens, int i) {
        return i < tokens.size() ? tokens.get(i) : null;
    }

    private static long n(Long value) {
        return value == null ? 0 : value;
    }

    private static AdminBidSuggestResponse.Person person(BidRepository.PersonCountRow r, Map<UUID, String> names) {
        return new AdminBidSuggestResponse.Person(r.getId(), names.get(r.getId()), n(r.getTotal()));
    }

    @GetMapping("/admin/bids/{id}")
    public ResponseEntity<AdminBidDetailResponse> getBid(@PathVariable UUID id, Authentication authentication) {
        BidEntity bid = bidRepo.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.parcel"));

        AnnouncementEntity ann = bid.getAnnouncementId() != null
                ? announcementRepo.findById(bid.getAnnouncementId()).orElse(null) : null;

        Set<UUID> userIds = new HashSet<>();
        if (bid.getSenderId() != null) userIds.add(bid.getSenderId());
        if (ann != null && ann.getTravelerId() != null) userIds.add(ann.getTravelerId());
        Map<UUID, String> userNames = loadUserNames(userIds);

        // Alerte : même règle SQL que la liste, pour ce seul colis.
        LocalDateTime now = LocalDateTime.now(clock);
        String alert = bidRepo.alertRanks(List.of(id), now, AdminBidQuery.lateBefore(now)).stream()
                .findFirst().flatMap(r -> AdminBidAlert.ofRank(r.getRank())).map(Enum::name).orElse(null);

        return ResponseEntity.ok(toBidDetail(bid, ann, userNames, AdminBidDetailAssembler.Access.of(authentication), alert));
    }

    @GetMapping("/admin/bids/{id}/timeline")
    public ResponseEntity<AdminBidTimelineResponse> getTimeline(@PathVariable UUID id, Authentication authentication) {
        BidEntity bid = bidRepo.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.parcel"));

        // Scans, journal d'audit du colis et de ses entités liées, vie du paiement : un colis
        // accepté mais pas encore remis n'a aucun scan : avec les seuls scans, sa chronologie restait vide.
        List<AdminBidTimelineResponse.Entry> entries = detailAssembler.timeline(bid,
                AdminBidDetailAssembler.Access.of(authentication));

        return ResponseEntity.ok(new AdminBidTimelineResponse(id, entries));
    }

    /** Photos du colis par étape, URL signées à la demande ; images de conversation sous conditions. */
    @GetMapping("/admin/bids/{id}/photos")
    public ResponseEntity<AdminBidPhotosResponse> getPhotos(@PathVariable UUID id, Authentication authentication) {
        BidEntity bid = bidRepo.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.parcel"));
        return ResponseEntity.ok(new AdminBidPhotosResponse(id,
                photoAssembler.photos(bid, AdminBidDetailAssembler.Access.of(authentication))));
    }

    @GetMapping("/admin/announcements")
    public ResponseEntity<Page<AdminAnnouncementListItemResponse>> listAnnouncements(
            @RequestParam(required = false) UUID id,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) String transportMode,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        // ?id= : l'annonce d'un colis (lien « Voir l'annonce » de la fiche colis), seule.
        // ?query= : recherche globale de l'admin (ville ou nom du voyageur, ou identifiant).
        // ?transportMode= : PLANE, BOAT, CAR (avec BUS)… ; ANY ou absent : tous. Ignoré avec ?id=.
        // Valeur inconnue : 422 invalid-transport-mode.
        AdminTransportModeFilter modeFilter = AdminTransportModeFilter.parse(transportMode);
        TransportMode mode = modeFilter != null && !modeFilter.any() ? modeFilter.mode() : null;
        Page<AnnouncementEntity> annPage;
        UUID queryId = AdminSearchTerms.uuid(query);
        if (queryId != null && id == null) {
            id = queryId;
        }
        String like = AdminSearchTerms.like(query);
        if (id == null && like != null) {
            annPage = mode != null
                    ? announcementRepo.searchAdminByModes(like, TransportMode.acceptedBy(mode), PageRequest.of(page, size))
                    : announcementRepo.searchAdmin(like, PageRequest.of(page, size));
        } else if (id != null) {
            List<AnnouncementEntity> one = announcementRepo.findById(id).map(List::of).orElse(List.of());
            annPage = new org.springframework.data.domain.PageImpl<>(one, PageRequest.of(0, Math.max(1, size)), one.size());
        } else if (mode != null) {
            annPage = announcementRepo.findAll(AnnouncementSpecification.hasTransportMode(mode),
                    PageRequest.of(page, size, Sort.by("createdAt").descending()));
        } else {
            annPage = announcementRepo.findAll(PageRequest.of(page, size, Sort.by("createdAt").descending()));
        }

        // Batch load traveler names
        Set<UUID> travelerIds = annPage.stream()
                .map(AnnouncementEntity::getTravelerId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, String> userNames = loadUserNames(travelerIds);

        // Voyages à plusieurs étapes (FLUTTER-4D) : nombre d'étapes par voyage, en une requête.
        Set<UUID> groupIds = annPage.stream()
                .map(AnnouncementEntity::getTripGroupId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, Integer> legCounts = groupIds.isEmpty() ? Map.of()
                : announcementRepo.findByTripGroupIdIn(groupIds).stream()
                        .collect(Collectors.groupingBy(AnnouncementEntity::getTripGroupId,
                                Collectors.summingInt(x -> 1)));

        Page<AdminAnnouncementListItemResponse> result = annPage.map(a ->
                toAnnouncementListItem(a, userNames, legCounts));
        return ResponseEntity.ok(result);
    }

    // --- mapping helpers ---

    /** Somme des articles de grille par bid, en une requête pour toute la page. */
    private Map<UUID, java.math.BigDecimal> gridNetByBid(java.util.Collection<UUID> bidIds) {
        if (bidIds.isEmpty()) return Map.of();
        return AdminBidAmounts.gridNetByBid(bidGridItemRepo.findByBidIdIn(bidIds));
    }

    private AdminBidListItemResponse toBidListItem(BidEntity b, AnnouncementEntity ann,
            Map<UUID, String> userNames, java.math.BigDecimal gridNet, String alert) {
        String senderName = b.getSenderId() != null ? userNames.get(b.getSenderId()) : null;
        String travelerName = ann != null && ann.getTravelerId() != null
                ? userNames.get(ann.getTravelerId()) : null;
        String corridor = ann != null
                ? MatchingTextUtil.corridorLabel(ann.getDepartureCity(), ann.getArrivalCity()) : "";
        String paymentMethod = b.getPaymentMethod() != null ? b.getPaymentMethod().name() : null;
        String commissionStatus = b.getCommissionStatus() != null ? b.getCommissionStatus().name() : null;
        String currency = b.getCurrency() != null ? b.getCurrency().toUpperCase(java.util.Locale.ROOT) : null;
        return new AdminBidListItemResponse(
                b.getId(), b.getStatus().name(), b.getAnnouncementId(),
                senderName, travelerName, corridor,
                b.getWeightKg(), AdminBidAmounts.netOf(b, ann, gridNet),
                paymentMethod, b.getCreatedAt(), commissionStatus, currency, b.getTrackingNumber(),
                b.getSenderId(), ann != null ? ann.getTravelerId() : null, b.getRecipientName(),
                ann != null ? ann.getDepartureDate() : null, b.getUpdatedAt(), alert, b.getContentCategory(),
                b.getParcelKind() != null ? b.getParcelKind().name() : null);
    }

    private AdminBidDetailResponse toBidDetail(BidEntity b, AnnouncementEntity ann,
            Map<UUID, String> userNames, AdminBidDetailAssembler.Access access, String alert) {
        java.math.BigDecimal gridNet = b.getId() != null
                ? gridNetByBid(List.of(b.getId())).get(b.getId()) : null;
        AdminBidListItemResponse item = toBidListItem(b, ann, userNames, gridNet, null);
        AdminBidDetailAssembler.Extras x = detailAssembler.extras(b, ann, access);
        return new AdminBidDetailResponse(
                item.id(), item.status(), item.announcementId(),
                item.senderName(), item.travelerName(), item.corridor(),
                item.weightKg(), item.netEur(), item.paymentMethod(), item.createdAt(),
                b.getContentCategory(), b.getRecipientName(),
                b.getTrackingNumber(), b.getCommissionRate(), b.getRefusalReason(),
                item.currency(),
                b.getDescription(), x.trip(), x.sender(), x.traveler(), x.recipient(), x.money(), x.links(),
                x.confirmationCodePresent(), x.photoUrls(), x.milestones(), x.incidents(), alert,
                b.getVolumeM3(), shoppingAssembler.shoppingOf(b, access));
    }

    private AdminAnnouncementListItemResponse toAnnouncementListItem(AnnouncementEntity a,
            Map<UUID, String> userNames, Map<UUID, Integer> legCounts) {
        String travelerName = a.getTravelerId() != null ? userNames.get(a.getTravelerId()) : null;
        Integer legCount = a.getTripGroupId() != null ? legCounts.get(a.getTripGroupId()) : null;
        return AdminAnnouncementListItemResponse.of(a, travelerName, legCount);
    }

    private Map<UUID, String> loadUserNames(Set<UUID> userIds) {
        if (userIds.isEmpty()) return Map.of();
        return userRepo.findAllById(userIds).stream()
                .collect(Collectors.toMap(
                        UserEntity::getId,
                        MatchingTextUtil::buildName));
    }
}

package com.yadony.api.shopping;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.MessagingMediaRetentionHold;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.media.PhotoPurgeOutcome;
import com.yadony.api.common.media.PhotoPurgeParticipant;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidMediaRetention;
import com.yadony.api.matching.BidRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Fichiers d'un colis achat en ligne : photos de réception ({@code received_photo_keys}), photos du carton arrivé après
 * l'annulation ({@code stray_photo_keys}), capture du panier ({@code cart_capture_key}), photos des articles de la
 * sélection ({@code shopping_parcel_items.image_key}) et captures de commande ({@code shopping_orders.capture_key}),
 * purgés N jours
 * après la fin du colis ({@link BidMediaRetention}) avec les mêmes retenues que les photos de suivi. Une fois un carton
 * signalé, les photos du carton et de la réception attendent en plus la fin du délai de retrait
 * ({@link #strayWindowOver}) ; pendant ce délai, {@link ShoppingStrayMediaRetentionHold} retient aussi les autres médias
 * du colis (photo DEPART du suivi, messagerie). Les clés restent
 * en base, chaque groupe a son marqueur ({@code photos_purged_at}, {@code stray_photos_purged_at},
 * {@code cart_capture_purged_at}, {@code image_purged_at} sur chaque article, {@code capture_purged_at}) : la source de
 * références ne revendique plus un fichier purgé. Un groupe dont un fichier
 * n'a pas pu être supprimé n'est pas marqué et sera repris au passage suivant (objet absent = supprimé). Aucune
 * transaction autour des appels R2 : lectures en autocommit, marquage et audit en transaction courte. L'audit ne porte
 * que le nombre de fichiers : ni clé, ni nom, ni adresse.
 *
 * <p>Offre supprimée en douceur (paiement abandonné, nettoyage des paiements en attente) : sa capture du panier et les
 * photos de ses articles, jointes dès la demande, partent N jours après la suppression ({@code bids.deleted_at}, lue en
 * natif). Une image encore portée par une autre demande non purgée (même image reprise après un paiement abandonné, comme
 * capture du panier ou photo d'article) garde son objet R2 : la ligne est seulement marquée.
 */
@Component
public class ShoppingPhotoPurgeParticipant implements PhotoPurgeParticipant {

    private static final Logger log = LoggerFactory.getLogger(ShoppingPhotoPurgeParticipant.class);

    private final ShoppingParcelRepository parcels;
    private final ShoppingOrderRepository orders;
    private final ShoppingParcelItemRepository items;
    private final BidRepository bids;
    private final StorageService storage;
    private final AuditService audit;
    private final List<MessagingMediaRetentionHold> holds;
    private final TransactionTemplate tx;
    private final ShoppingProperties properties;

    public ShoppingPhotoPurgeParticipant(ShoppingParcelRepository parcels, ShoppingOrderRepository orders,
                                         ShoppingParcelItemRepository items, BidRepository bids,
                                         StorageService storage, AuditService audit,
                                         List<MessagingMediaRetentionHold> holds,
                                         PlatformTransactionManager transactionManager,
                                         ShoppingProperties properties) {
        this.parcels = parcels;
        this.orders = orders;
        this.items = items;
        this.bids = bids;
        this.storage = storage;
        this.audit = audit;
        this.holds = holds;
        this.tx = new TransactionTemplate(transactionManager);
        this.properties = properties;
    }

    @Override
    public String name() {
        return "shopping";
    }

    @Override
    public PhotoPurgeOutcome purgeDue(int retentionDays, boolean dryRun, int limit, LocalDateTime now) {
        Set<UUID> candidates = new LinkedHashSet<>(parcels.findBidIdsWithLivePhotos());
        candidates.addAll(orders.findBidIdsWithLiveCaptures());
        candidates.addAll(items.findBidIdsWithLiveImages());
        PhotoPurgeOutcome total = PhotoPurgeOutcome.NONE;
        for (UUID bidId : candidates) {
            if (total.eligible() >= limit) break;
            Due due = due(bidId, retentionDays, now);
            if (due == Due.NO) continue;
            total = total.plus(purgeBid(bidId, retentionDays, dryRun, now, due == Due.CART_ONLY));
        }
        return total;
    }

    /**
     * Échéance d'un colis : rien, tous ses fichiers, ou les seules images jointes à la demande (capture du panier et
     * photos des articles : offre supprimée en douceur).
     */
    private enum Due { NO, ALL, CART_ONLY }

    /**
     * Un groupe de fichiers qui partage un marqueur : ils sont marqués ensemble, ou pas du tout. {@code keptKeys} : objets
     * R2 gardés (une autre demande les affiche encore), seule la ligne est marquée.
     */
    private record Group(List<String> keys, Runnable mark, Set<String> keptKeys) {
        Group(List<String> keys, Runnable mark) {
            this(keys, mark, Set.of());
        }

        boolean isEmpty() {
            return keys.isEmpty();
        }
    }

    private PhotoPurgeOutcome purgeBid(UUID bidId, int retentionDays, boolean dryRun, LocalDateTime now,
                                       boolean cartOnly) {
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElse(null);
        List<ShoppingOrderEntity> bidOrders = cartOnly ? List.of() : orders.findByBidIdOrderByCreatedAtAsc(bidId);
        List<Group> groups = new ArrayList<>();
        if (parcel != null && !cartOnly) {
            // Carton signalé : les photos de réception sont les preuves de l'objet (le signalement automatique n'en
            // laisse pas d'autres), elles suivent le délai de retrait comme celles du carton.
            if (parcel.getPhotosPurgedAt() == null && strayWindowOver(parcel, retentionDays, now)) {
                groups.add(new Group(split(parcel.getReceivedPhotoKeys()), () -> parcel.setPhotosPurgedAt(now)));
            }
            if (parcel.getStrayPhotosPurgedAt() == null && strayWindowOver(parcel, retentionDays, now)) {
                groups.add(new Group(split(parcel.getStrayPhotoKeys()), () -> parcel.setStrayPhotosPurgedAt(now)));
            }
        }
        if (parcel != null) {
            // Capture du panier : une preuve de la demande, pas de l'objet reçu ; même règle que les captures de commande.
            // Une seule clé, jamais découpée sur les virgules.
            if (parcel.getCartCapturePurgedAt() == null && parcel.getCartCaptureKey() != null
                    && !parcel.getCartCaptureKey().isBlank()) {
                String cartKey = parcel.getCartCaptureKey().strip();
                // Même capture reprise par une autre demande (après un paiement abandonné) : l'objet est à elle.
                groups.add(new Group(List.of(cartKey), () -> parcel.setCartCapturePurgedAt(now),
                        sharedWithAnotherRequest(List.of(cartKey), bidId)));
            }
        }
        // Photos des articles de la sélection : jointes dès la demande, même échéance que la capture du panier. Un
        // groupe par offre, marqueur posé sur chaque article du groupe.
        List<ShoppingParcelItemEntity> bidItems = items.findByBidIdOrderByPositionAsc(bidId).stream()
                .filter(item -> item.getImagePurgedAt() == null && item.getImageKey() != null
                        && !item.getImageKey().isBlank())
                .toList();
        if (!bidItems.isEmpty()) {
            List<String> itemKeys = bidItems.stream().map(item -> item.getImageKey().strip()).distinct().toList();
            groups.add(new Group(itemKeys, () -> bidItems.forEach(item -> item.setImagePurgedAt(now)),
                    sharedWithAnotherRequest(itemKeys, bidId)));
        }
        for (ShoppingOrderEntity order : bidOrders) {
            if (order.getCapturePurgedAt() == null && order.getCaptureKey() != null
                    && !order.getCaptureKey().isBlank()) {
                groups.add(new Group(List.of(order.getCaptureKey().strip()), () -> order.setCapturePurgedAt(now)));
            }
        }
        groups.removeIf(Group::isEmpty);

        int eligible = groups.stream().mapToInt(g -> g.keys().size()).sum();
        if (dryRun || eligible == 0) {
            return new PhotoPurgeOutcome(eligible, 0, 0);
        }
        int deleted = 0;
        int failed = 0;
        List<Group> complete = new ArrayList<>();
        for (Group group : groups) {
            boolean allGone = true;
            for (String key : group.keys()) {
                if (group.keptKeys().contains(key)) {
                    continue;
                }
                if (deleteObject(key)) {
                    deleted++;
                } else {
                    failed++;
                    allGone = false;
                }
            }
            if (allGone) {
                complete.add(group);
            }
        }
        if (!complete.isEmpty()) {
            int count = complete.stream().mapToInt(g -> g.keys().size()).sum();
            // Marquage échoué = groupes repris au passage suivant (objet absent = supprimé).
            tx.executeWithoutResult(status -> {
                complete.forEach(g -> g.mark().run());
                if (parcel != null) {
                    parcels.save(parcel);
                }
                bidOrders.forEach(orders::save);
                bidItems.forEach(items::save);
                audit.log("BID", bidId, "SHOPPING_PHOTOS_PURGED", null,
                        Map.of("count", count, "reason", "RETENTION_EXPIRED"));
            });
        }
        return new PhotoPurgeOutcome(eligible, deleted, failed);
    }

    /**
     * Images encore portées par une autre demande non purgée, comme photo d'article ou capture du panier : leur objet R2
     * est à elle et reste.
     */
    private Set<String> sharedWithAnotherRequest(List<String> keys, UUID bidId) {
        Set<String> kept = new LinkedHashSet<>();
        for (String key : keys) {
            if (items.existsUnpurgedImageOnOtherBid(key, bidId)
                    || parcels.existsUnpurgedCartCaptureOnOtherBid(key, bidId)) {
                kept.add(key);
            }
        }
        return kept;
    }

    /**
     * Carton signalé : son signalement ne touche pas l'offre, dont la fin peut être bien plus ancienne. Les photos du
     * carton et de la réception restent pendant tout le délai de retrait laissé à l'expéditeur, et au moins la
     * rétention : {@code stray_arrival_at} + max(rétention, {@code strayPickupDays}) jours. Sans carton signalé, la règle
     * de l'offre seule s'applique.
     */
    private boolean strayWindowOver(ShoppingParcelEntity parcel, int retentionDays, LocalDateTime now) {
        LocalDateTime declaredAt = parcel.getStrayArrivalAt();
        if (declaredAt == null) {
            return true;
        }
        return !now.isBefore(declaredAt.plusDays(Math.max(retentionDays, properties.strayPickupDays())));
    }

    private static List<String> split(String keys) {
        List<String> result = new ArrayList<>();
        if (keys != null) {
            for (String key : keys.split(",")) {
                if (!key.isBlank()) {
                    result.add(key.strip());
                }
            }
        }
        return result;
    }

    private Due due(UUID bidId, int retentionDays, LocalDateTime now) {
        Optional<BidEntity> bid = bids.findById(bidId);
        Due due;
        if (bid.isPresent()) {
            Optional<LocalDateTime> end = BidMediaRetention.end(bid.get(), retentionDays);
            if (end.isEmpty() || now.isBefore(end.get())) return Due.NO;
            due = Due.ALL;
        } else {
            // Offre supprimée en douceur (paiement abandonné, nettoyage des paiements en attente, reprise) : seules la
            // capture du panier et les photos des articles, jointes dès la demande, peuvent exister ; elles partent N
            // jours après la suppression. Les autres fichiers restent fermés par défaut, comme les photos de suivi.
            // Offre absente : rien.
            if (!parcels.isBidSoftDeletedBefore(bidId, now.minusDays(retentionDays))) return Due.NO;
            due = Due.CART_ONLY;
        }
        return holds.stream().noneMatch(h -> h.holds(bidId, List.of())) ? due : Due.NO;
    }

    /** Vrai si l'objet n'existe plus dans R2 (supprimé ou déjà absent). */
    private boolean deleteObject(String key) {
        try {
            storage.deleteFile(key);
            return true;
        } catch (NoSuchKeyException e) {
            return true;
        } catch (RuntimeException e) {
            log.warn("ShoppingPhotoPurge: suppression R2 en échec pour {} : {}", key, e.toString());
            return false;
        }
    }
}

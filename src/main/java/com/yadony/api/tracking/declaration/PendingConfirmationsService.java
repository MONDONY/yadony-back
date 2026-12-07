package com.yadony.api.tracking.declaration;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.MatchingTextUtil;
import com.yadony.api.common.PublicNameFormatter;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.tracking.declaration.dto.PendingConfirmationDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Liste « à confirmer » de l'appelant : ce qui bloque son écran. Chaque ligne a un {@code kind}, et un {@code kind}
 * ouvre un seul écran de l'app. La lecture pose {@code users.pending_confirmations_seen_at} : c'est ce qui autorise
 * la validation d'office d'une livraison à 48 h (voir {@link HandoverDeclarationService#autoConfirmOrEscalate}).
 *
 * <p>Correspondance (étape, statut de la déclaration, partie de l'appelant) vers {@code kind} ; toute autre
 * combinaison n'est pas listée (attente de l'autre partie, litige tranché par l'admin) :
 * <table>
 *   <caption>Du statut au {@code kind}</caption>
 *   <tr><th>kind</th><th>étape</th><th>statut</th><th>appelant</th><th>écran</th></tr>
 *   <tr><td>{@code ASK_SENDER_HANDOVER}</td><td>HANDOVER</td><td>ASKED</td><td>expéditeur</td><td>1</td></tr>
 *   <tr><td>{@code CONFIRM_HANDOVER}</td><td>HANDOVER</td><td>PENDING</td><td>voyageur</td><td>2</td></tr>
 *   <tr><td>{@code HANDOVER_DENIED_NOTICE}</td><td>HANDOVER</td><td>DENIED, ou CONTESTED sur démenti
 *       ({@code disputeType} {@code HANDOVER_DENIED}, jamais {@code HANDOVER_UNCONFIRMED}), avis non acquitté
 *       ({@code noticeAcknowledgedAt} vide)</td><td>expéditeur</td><td>5</td></tr>
 *   <tr><td>{@code ASK_TRAVELER_DELIVERY}</td><td>DELIVERY</td><td>ASKED</td><td>voyageur</td><td>6</td></tr>
 *   <tr><td>{@code CONFIRM_DELIVERY}</td><td>DELIVERY</td><td>PENDING</td><td>expéditeur</td><td>7</td></tr>
 *   <tr><td>{@code DELIVERY_DENIED}</td><td>DELIVERY</td><td>DENIED</td><td>voyageur</td><td>8</td></tr>
 * </table>
 *
 * <p>Une déclaration remplacée, retirée ou confirmée n'est jamais listée. Le colis doit aussi être dans l'état où
 * l'écran sait agir : {@code ACCEPTED} pour une remise, en route pour une livraison. Un colis annulé ou livré par
 * un autre chemin (code, admin) retire donc sa ligne, sans attendre la tâche qui clôt la déclaration : un écran
 * bloquant ne doit jamais proposer une action que le serveur refuserait.
 *
 * <p>Une question reportée par « Pas encore » reste listée (relances, escalade et validation d'office inchangées) ;
 * {@code snoozedUntil} dit seulement à l'app de ne pas rouvrir la fenêtre avant la relance suivante.
 *
 * <p>S'y ajoute {@code ASK_EXTERNAL_DELIVERY} : un colis hors Yadony arrivé dont l'échéance de la question « Avez-vous
 * livré ? » est passée, posée au créateur du trajet et à son porteur (jamais au magasinier), lue par
 * {@link PendingExternalQuestions}. Il n'a ni déclaration ni offre ({@code declarationId} et {@code bidId} nuls) ; il a
 * son propre drapeau ({@code yadony.external-parcels.enabled}) : déclarations éteintes, il reste servi.
 *
 * <p>Tri par date de déclaration croissante (date de création pour une question pas encore répondue ; échéance de la
 * question pour un colis hors Yadony).
 *
 * <p>Chaque ligne porte aussi ce que son écran affiche ({@link ScreenField}) et, quel que soit l'écran, le mode de
 * paiement du colis ({@code paymentMethod}) : l'app ne lit pas la fiche de chaque colis. Tout est chargé par lots,
 * une lecture par type d'entité pour toute la liste (déclarations, colis, trajets, contreparties, puis liens
 * destinataire seulement s'il y a un destinataire à montrer au voyageur), jamais une par ligne : le nombre de requêtes
 * ne dépend pas de la longueur de la liste.
 */
@Service
public class PendingConfirmationsService {

    private static final Logger log = LoggerFactory.getLogger(PendingConfirmationsService.class);

    static final String ASK_SENDER_HANDOVER = "ASK_SENDER_HANDOVER";
    static final String CONFIRM_HANDOVER = "CONFIRM_HANDOVER";
    static final String HANDOVER_DENIED_NOTICE = "HANDOVER_DENIED_NOTICE";
    static final String ASK_TRAVELER_DELIVERY = "ASK_TRAVELER_DELIVERY";
    static final String CONFIRM_DELIVERY = "CONFIRM_DELIVERY";
    static final String DELIVERY_DENIED = "DELIVERY_DENIED";
    /** Colis hors Yadony arrivé : « Avez-vous livré ? » au créateur du trajet et à son porteur. */
    static final String ASK_EXTERNAL_DELIVERY = "ASK_EXTERNAL_DELIVERY";

    /** Durée de l'URL présignée de la photo : le temps d'afficher l'écran, pas davantage. */
    static final Duration PHOTO_URL_EXPIRY = Duration.ofMinutes(15);

    /** Champs d'écran servis en plus du tronc commun ; voir {@link PendingConfirmationDto}. */
    enum ScreenField {
        /** {@code handoverDeadline}. */
        HANDOVER_DEADLINE,
        /** {@code arrivalCity}, {@code arrivalDate}. */
        ARRIVAL,
        /** {@code recipientName}. */
        RECIPIENT,
        /** {@code deliveryPlace}. */
        DELIVERY_PLACE,
        /** {@code weightKg}, {@code contentCategory}. */
        PARCEL_DETAIL,
        /** {@code counterpartAvatarUrl}. */
        COUNTERPART_AVATAR
    }

    /**
     * Ce que l'écran de chaque {@code kind} affiche, et rien d'autre (maquettes du 30/11) : 1 la date limite de dépôt ;
     * 2, 2a, 3 et 3b l'avatar de l'expéditeur, le contenu et le poids ; 5 rien de plus ; 6 l'arrivée, le destinataire
     * et le lieu ; 7 le destinataire et le lieu ; 8 le destinataire.
     */
    static final Map<String, Set<ScreenField>> SCREEN_FIELDS = Map.of(
            ASK_SENDER_HANDOVER, EnumSet.of(ScreenField.HANDOVER_DEADLINE),
            CONFIRM_HANDOVER, EnumSet.of(ScreenField.PARCEL_DETAIL, ScreenField.COUNTERPART_AVATAR),
            HANDOVER_DENIED_NOTICE, EnumSet.noneOf(ScreenField.class),
            ASK_TRAVELER_DELIVERY, EnumSet.of(ScreenField.ARRIVAL, ScreenField.RECIPIENT, ScreenField.DELIVERY_PLACE),
            CONFIRM_DELIVERY, EnumSet.of(ScreenField.RECIPIENT, ScreenField.DELIVERY_PLACE),
            DELIVERY_DENIED, EnumSet.of(ScreenField.RECIPIENT));

    private final HandoverDeclarationRepository declarations;
    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final StorageService storageService;
    private final DeclarationProperties properties;
    private final RecipientVisibilityPort recipientVisibility;
    private final PendingExternalQuestions externalQuestions;
    private final Clock clock;

    @Autowired
    public PendingConfirmationsService(HandoverDeclarationRepository declarations,
                                       BidRepository bidRepository,
                                       AnnouncementRepository announcementRepository,
                                       UserRepository userRepository,
                                       StorageService storageService,
                                       DeclarationProperties properties,
                                       RecipientVisibilityPort recipientVisibility,
                                       PendingExternalQuestions externalQuestions) {
        this(declarations, bidRepository, announcementRepository, userRepository, storageService, properties,
                recipientVisibility, externalQuestions, Clock.systemUTC());
    }

    PendingConfirmationsService(HandoverDeclarationRepository declarations,
                                BidRepository bidRepository,
                                AnnouncementRepository announcementRepository,
                                UserRepository userRepository,
                                StorageService storageService,
                                DeclarationProperties properties,
                                RecipientVisibilityPort recipientVisibility,
                                PendingExternalQuestions externalQuestions,
                                Clock clock) {
        this.declarations = declarations;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.storageService = storageService;
        this.properties = properties;
        this.recipientVisibility = recipientVisibility;
        this.externalQuestions = externalQuestions;
        this.clock = clock;
    }

    /**
     * Transaction des déclarations (lecture et marque « consultée »). Sans gestionnaire (tests unitaires), le travail
     * se fait sans transaction.
     */
    private TransactionOperations declarationsTransaction = TransactionOperations.withoutTransaction();

    @Autowired
    void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.declarationsTransaction = new TransactionTemplate(transactionManager);
    }

    /**
     * Liste de l'appelant, et marque la liste comme consultée (déclarations seulement : c'est la lecture qui autorise
     * leur validation d'office). Les deux familles ont chacune leur drapeau : déclarations éteintes et colis hors
     * Yadony allumés, la liste ne porte que les questions de livraison hors Yadony ; les deux éteints, 404
     * {@code feature-disabled} comme avant.
     *
     * <p>Deux temps, jamais imbriqués : la transaction des déclarations (compte, marque « consultée », lecture) se
     * referme, PUIS les questions hors Yadony sont lues dans leur propre transaction. Ainsi un appel ne tient jamais
     * deux connexions du pool à la fois (une lecture {@code REQUIRES_NEW} dans la transaction de la liste le faisait :
     * 20 appels simultanés, la taille du pool, s'y attendaient mutuellement jusqu'au délai d'Hikari), et une panne de
     * la lecture hors Yadony ne peut pas marquer la transaction des déclarations en échec.
     */
    public List<PendingConfirmationDto> listAndMarkSeen(String firebaseUid) {
        boolean declarationsOn = properties.enabled();
        boolean externalOn = externalQuestions.enabled();
        if (!declarationsOn && !externalOn) {
            properties.requireEnabled();
        }
        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
        UserAndDeclarations read = declarationsTransaction.execute(tx -> {
            UUID userId = userRepository.findIdByFirebaseUid(firebaseUid)
                    .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found",
                            "problem.user-not-found"));
            if (!declarationsOn) {
                return new UserAndDeclarations(userId, List.of());
            }
            userRepository.markPendingConfirmationsSeen(userId, now);
            return new UserAndDeclarations(userId, declarationItems(userId, now));
        });
        List<Item> items = new ArrayList<>(read.declarations());
        if (externalOn) {
            items.addAll(externalItemsOrNone(read.userId(), now));
        }
        // Tri stable : les déclarations (déjà par date de déclaration) gardent leur ordre entre elles.
        items.sort(Comparator.comparing(Item::sortKey, Comparator.nullsLast(Comparator.naturalOrder())));
        return items.stream().map(Item::dto).toList();
    }

    /** Ce que la transaction des déclarations rend : le compte et ses lignes, déjà converties en DTO. */
    private record UserAndDeclarations(UUID userId, List<Item> declarations) {}

    private List<Item> declarationItems(UUID userId, LocalDateTime now) {
        List<HandoverDeclarationEntity> rows = declarations.findPendingFor(userId);
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<UUID, BidEntity> bids = byId(bidRepository.findAllById(ids(rows, HandoverDeclarationEntity::getBidId)),
                BidEntity::getId);
        Map<UUID, AnnouncementEntity> announcements = byId(announcementRepository.findAllById(
                bids.values().stream().map(BidEntity::getAnnouncementId).collect(Collectors.toSet())),
                AnnouncementEntity::getId);

        List<Row> listed = new ArrayList<>();
        for (HandoverDeclarationEntity d : rows) {
            BidEntity bid = bids.get(d.getBidId());
            AnnouncementEntity announcement = bid == null ? null : announcements.get(bid.getAnnouncementId());
            if (bid == null || announcement == null || !actionable(d, bid)) {
                continue;
            }
            boolean isSender = userId.equals(bid.getSenderId());
            kindOf(d, isSender).ifPresent(kind -> listed.add(new Row(d, kind, bid, announcement, isSender)));
        }
        listed.sort(Comparator.comparing(PendingConfirmationsService::sortKey,
                Comparator.nullsLast(Comparator.naturalOrder())));

        Set<UUID> counterpartIds = listed.stream().map(r -> r.counterpartId()).collect(Collectors.toSet());
        Map<UUID, UserEntity> counterparts = counterpartIds.isEmpty() ? Map.of()
                : byId(userRepository.findAllByIdIncludingDeleted(counterpartIds), UserEntity::getId);
        Set<UUID> recipientHidden = recipientsHiddenFromTraveler(listed);
        return listed.stream()
                .map(r -> new Item(sortKey(r), toDto(r, counterparts.get(r.counterpartId()), recipientHidden, now)))
                .toList();
    }

    /**
     * Isolement : une panne côté colis hors Yadony (lecture, port des trajets) ne doit jamais casser la fenêtre
     * bloquante des déclarations, déjà en service. Elle est journalisée en ERROR et la liste ne porte alors que les
     * déclarations.
     */
    private List<Item> externalItemsOrNone(UUID userId, LocalDateTime now) {
        try {
            return externalItems(userId, now);
        } catch (RuntimeException e) {
            log.error("Questions de livraison des colis hors Yadony indisponibles pour le compte {} : {}", userId,
                    e.toString(), e);
            return List.of();
        }
    }

    /**
     * Questions « Avez-vous livré ? » des colis hors Yadony arrivés, triées par échéance : une ligne par colis, sans
     * déclaration ni offre ({@code declarationId} et {@code bidId} nuls). Les trajets de la liste sont lus en un lot.
     */
    private List<Item> externalItems(UUID userId, LocalDateTime now) {
        List<PendingExternalQuestions.Question> questions = externalQuestions.pendingFor(userId, now);
        if (questions.isEmpty()) {
            return List.of();
        }
        Map<UUID, AnnouncementEntity> trips = byId(announcementRepository.findAllById(
                questions.stream().map(PendingExternalQuestions.Question::announcementId)
                        .collect(Collectors.toSet())), AnnouncementEntity::getId);
        List<Item> items = new ArrayList<>();
        for (PendingExternalQuestions.Question q : questions) {
            AnnouncementEntity trip = trips.get(q.announcementId());
            if (trip != null) {
                items.add(new Item(q.dueAt(), externalDto(q, trip)));
            }
        }
        return items;
    }

    /**
     * Ce que l'écran de la question montre : l'arrivée du trajet, le destinataire et le point de livraison (comme
     * l'écran 6 des colis Yadony), l'expéditeur en « Prénom N. » et le contenu. Noms saisis par l'équipe du trajet,
     * que le lecteur voit déjà sur la fiche du colis.
     */
    private static PendingConfirmationDto externalDto(PendingExternalQuestions.Question q, AnnouncementEntity trip) {
        String sender = PublicNameFormatter.shortName(q.senderName());
        boolean senderKnown = !PublicNameFormatter.UNKNOWN.equals(sender);
        String recipient = PublicNameFormatter.shortName(q.recipientName());
        return new PendingConfirmationDto(null, ASK_EXTERNAL_DELIVERY, null, q.announcementId(),
                MatchingTextUtil.corridorLabel(trip.getDepartureCity(), trip.getArrivalCity()),
                senderKnown ? sender : UserEntity.UNKNOWN_DISPLAY_NAME, senderKnown ? initials(sender) : "?",
                summary(q.contentCategory(), q.weightKg()), q.trackingNumber(), null, null, null, null, null,
                blankToNull(trip.getArrivalCity()), arrivalDay(trip),
                PublicNameFormatter.UNKNOWN.equals(recipient) ? null : recipient,
                blankToNull(trip.getDeliveryAddressLabel()), null, null, null, null, q.parcelId());
    }

    /** « Awa D. » donne « AD » : initiales des deux premiers mots. */
    private static String initials(String shortName) {
        StringBuilder initials = new StringBuilder();
        for (String word : shortName.split("\\s+")) {
            if (!word.isEmpty() && initials.length() < 2) {
                initials.appendCodePoint(word.codePointAt(0));
            }
        }
        return initials.toString().toUpperCase();
    }

    /**
     * Colis dont le voyageur ne voit plus le destinataire, lus en une fois pour toute la liste, et seulement s'il y a
     * un destinataire à montrer au voyageur (écrans 6 et 8) : l'expéditeur le voit toujours, comme sur la fiche.
     */
    private Set<UUID> recipientsHiddenFromTraveler(List<Row> listed) {
        Set<UUID> travelerRecipients = listed.stream()
                .filter(r -> !r.isSender() && shows(r, ScreenField.RECIPIENT))
                .map(r -> r.bid().getId())
                .collect(Collectors.toSet());
        return travelerRecipients.isEmpty() ? Set.of() : recipientVisibility.hiddenFromTraveler(travelerRecipients);
    }

    /**
     * Fin du report d'une question après « Pas encore » : la prochaine relance ({@code nextReminderAt}), tant qu'elle
     * n'est pas passée. Le report est noté par {@code respondedAt} (posé par « Pas encore », effacé par la relance
     * suivante et par la déclaration) : sans lui, une relance planifiée ne dit rien, la question attend sa réponse et
     * doit s'afficher. Vide pour tout ce qui n'est pas une question {@code ASKED}.
     */
    static LocalDateTime snoozedUntil(HandoverDeclarationEntity d, LocalDateTime now) {
        LocalDateTime next = d.getNextReminderAt();
        if (d.getStatus() != DeclarationStatus.ASKED || d.getRespondedAt() == null || next == null
                || !next.isAfter(now)) {
            return null;
        }
        return next;
    }

    /** Écran de l'app pour cette déclaration vue par cette partie, vide si elle n'attend rien de l'appelant. */
    static Optional<String> kindOf(HandoverDeclarationEntity d, boolean isSender) {
        DeclarationStatus status = d.getStatus();
        if (d.getStage() == DeclarationStage.HANDOVER) {
            if (isSender) {
                if (status == DeclarationStatus.ASKED) {
                    return Optional.of(ASK_SENDER_HANDOVER);
                }
                return deniedByTraveler(d) && d.getNoticeAcknowledgedAt() == null
                        ? Optional.of(HANDOVER_DENIED_NOTICE) : Optional.empty();
            }
            return status == DeclarationStatus.PENDING ? Optional.of(CONFIRM_HANDOVER) : Optional.empty();
        }
        if (isSender) {
            return status == DeclarationStatus.PENDING ? Optional.of(CONFIRM_DELIVERY) : Optional.empty();
        }
        return switch (status) {
            case ASKED -> Optional.of(ASK_TRAVELER_DELIVERY);
            case DENIED -> Optional.of(DELIVERY_DENIED);
            default -> Optional.empty();
        };
    }

    /**
     * La remise a été démentie par le voyageur : déclaration {@code DENIED}, ou {@code CONTESTED} dont le litige est un
     * démenti ({@code HANDOVER_DENIED}). Une remise escaladée faute de confirmation ({@code HANDOVER_UNCONFIRMED}) n'a
     * été démentie par personne : l'écran 5 (« X dit ne pas avoir reçu ») y serait faux, et « Je me suis trompé »
     * renverrait 409.
     */
    private static boolean deniedByTraveler(HandoverDeclarationEntity d) {
        return d.getStatus() == DeclarationStatus.DENIED
                || (d.getStatus() == DeclarationStatus.CONTESTED
                        && DisputeTypes.HANDOVER_DENIED.equals(d.getDisputeType()));
    }

    private static boolean actionable(HandoverDeclarationEntity d, BidEntity bid) {
        return d.getStage() == DeclarationStage.HANDOVER
                ? bid.getStatus() == BidStatus.ACCEPTED
                : BidStatus.EN_ROUTE.contains(bid.getStatus());
    }

    private static LocalDateTime sortKey(Row r) {
        return r.declaration().getDeclaredAt() != null ? r.declaration().getDeclaredAt()
                : r.declaration().getCreatedAt();
    }

    private PendingConfirmationDto toDto(Row r, UserEntity counterpart, Set<UUID> recipientHidden,
                                         LocalDateTime now) {
        HandoverDeclarationEntity d = r.declaration();
        BidEntity bid = r.bid();
        AnnouncementEntity a = r.announcement();
        boolean parcelDetail = shows(r, ScreenField.PARCEL_DETAIL);
        boolean arrival = shows(r, ScreenField.ARRIVAL);
        boolean recipient = shows(r, ScreenField.RECIPIENT)
                && (r.isSender() || !recipientHidden.contains(bid.getId()));
        return new PendingConfirmationDto(d.getId(), r.kind(), d.getBidId(), d.getAnnouncementId(),
                MatchingTextUtil.corridorLabel(a.getDepartureCity(), a.getArrivalCity()),
                nameOf(counterpart), counterpart == null ? "?" : initialsOf(counterpart),
                parcelSummary(bid), bid.getTrackingNumber(), d.getDeclaredAt(), d.getAutoConfirmAt(),
                photoUrl(d), snoozedUntil(d, now),
                shows(r, ScreenField.HANDOVER_DEADLINE) ? bid.getHandoverDeadline() : null,
                arrival ? blankToNull(a.getArrivalCity()) : null,
                arrival ? arrivalDay(a) : null,
                recipient ? recipientName(bid) : null,
                shows(r, ScreenField.DELIVERY_PLACE) ? blankToNull(a.getDeliveryAddressLabel()) : null,
                parcelDetail ? bid.getWeightKg() : null,
                parcelDetail ? blankToNull(bid.getContentCategory()) : null,
                shows(r, ScreenField.COUNTERPART_AVATAR) ? avatarUrl(counterpart) : null,
                // Colis déjà lu dans le lot : aucune requête de plus par ligne.
                bid.getPaymentMethod() == null ? null : bid.getPaymentMethod().name(), null);
    }

    private static boolean shows(Row r, ScreenField field) {
        return SCREEN_FIELDS.getOrDefault(r.kind(), Set.of()).contains(field);
    }

    /** Jour d'arrivée du trajet, même règle que la question « Avez-vous livré ? » (fin de fourchette d'abord). */
    static LocalDate arrivalDay(AnnouncementEntity a) {
        if (a.getArrivalDateMax() != null) {
            return a.getArrivalDateMax();
        }
        return a.getArrivalDate() != null ? a.getArrivalDate() : a.getDepartureDate();
    }

    /**
     * Destinataire en « Prénom N. » ({@link PublicNameFormatter}) : saisi librement par l'expéditeur, un numéro ou un
     * e-mail tapé dans le champ n'en sort jamais. Vide sans nom lisible.
     */
    static String recipientName(BidEntity bid) {
        String name = PublicNameFormatter.shortName(bid.getRecipientName());
        return PublicNameFormatter.UNKNOWN.equals(name) ? null : name;
    }

    /** Photo de profil comme sur la fiche du colis ; rien pour un compte supprimé, et jamais d'échec de la liste. */
    private String avatarUrl(UserEntity counterpart) {
        if (counterpart == null || counterpart.getDeletedAt() != null) {
            return null;
        }
        try {
            return storageService.avatarUrl(counterpart.getAvatarUrl());
        } catch (RuntimeException e) {
            log.warn("Avatar du compte {} sans URL : {}", counterpart.getId(), e.toString());
            return null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** « Vêtements &amp; tissus · 5 kg » : contenu déclaré et poids, ce que le voyageur a devant lui. */
    static String parcelSummary(BidEntity bid) {
        return summary(bid.getContentCategory(), bid.getWeightKg());
    }

    private static String summary(String contentCategory, BigDecimal weightKg) {
        String category = contentCategory == null ? "" : contentCategory.replace(",", ", ").trim();
        String weight = weightKg == null ? "" : weightKg.stripTrailingZeros().toPlainString() + " kg";
        if (category.isEmpty() || weight.isEmpty()) {
            return category + weight;
        }
        return category + " · " + weight;
    }

    private static String nameOf(UserEntity counterpart) {
        String name = counterpart == null ? null : MatchingTextUtil.buildPublicName(counterpart);
        return name == null || name.isBlank() ? UserEntity.UNKNOWN_DISPLAY_NAME : name;
    }

    private static String initialsOf(UserEntity user) {
        String initials = MatchingTextUtil.buildInitials(user);
        if (!initials.contains("?")) {
            return initials;
        }
        String name = MatchingTextUtil.buildPublicName(user);
        return name == null || name.isBlank() ? "?" : name.substring(0, name.offsetByCodePoints(0, 1)).toUpperCase();
    }

    /** URL présignée de courte durée ; jamais la clé. Une clé inutilisable ne doit pas faire échouer la liste. */
    private String photoUrl(HandoverDeclarationEntity d) {
        String key = d.getDeclarationPhotoKey();
        if (key == null || key.isBlank()) {
            return null;
        }
        try {
            return storageService.generatePresignedUrl(key, PHOTO_URL_EXPIRY);
        } catch (RuntimeException e) {
            log.warn("Photo de la déclaration {} sans URL présignée : {}", d.getId(), e.toString());
            return null;
        }
    }

    private static <T> Set<UUID> ids(Collection<T> items, java.util.function.Function<T, UUID> id) {
        return items.stream().map(id).collect(Collectors.toSet());
    }

    private static <T> Map<UUID, T> byId(Collection<T> items, java.util.function.Function<T, UUID> id) {
        Map<UUID, T> map = new HashMap<>();
        items.forEach(i -> map.put(id.apply(i), i));
        return map;
    }

    /** Une ligne de la liste avec sa clé de tri (déclaration : date de déclaration ; question hors Yadony : échéance). */
    private record Item(LocalDateTime sortKey, PendingConfirmationDto dto) {
    }

    private record Row(HandoverDeclarationEntity declaration, String kind, BidEntity bid,
                       AnnouncementEntity announcement, boolean isSender) {
        UUID counterpartId() {
            return isSender ? announcement.getTravelerId() : bid.getSenderId();
        }
    }
}

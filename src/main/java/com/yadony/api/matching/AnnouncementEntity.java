package com.yadony.api.matching;

import com.yadony.api.common.BaseEntity;
import com.yadony.api.matching.PricingMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.cash.PaymentMethodSetConverter;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Convert;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.annotations.Where;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Entity
@Table(name = "announcements")
@Where(clause = "deleted_at IS NULL")
@EntityListeners(AnnouncementStatusTransitionListener.class)
public class AnnouncementEntity extends BaseEntity {

    /**
     * Statut tel qu'il est en base (dernier chargement ou dernier flush). Sert uniquement à
     * {@link AnnouncementStatusTransitionListener} pour reconnaître le passage
     * {@code FULL → ACTIVE} ; jamais persisté.
     */
    @Transient
    private AnnouncementStatus persistedStatus;

    /**
     * Date de la publication la plus récente faite dans un nouveau mois (V371) : posée à la création d'un trajet
     * non brouillon ({@link #stampPublishedAtOnCreate}) ou au passage BROUILLON vers ACTIF
     * ({@code publishAnnouncement}) ; inchangée par une modification, une offre ou un changement de statut, et
     * quand un trajet dépublié est republié dans le même mois. Sert la limite mensuelle ; {@code null} = jamais
     * publié.
     */
    @Column(name = "published_at")
    private java.time.LocalDateTime publishedAt;

    /**
     * Villes et date de départ du trajet tel qu'il a été annoncé pour la dernière fois (V451) : dépublié puis republié
     * à l'identique, il ne prévient plus personne ({@link #markAnnounced}). {@code null} = jamais annoncé.
     */
    @Column(name = "announced_trip", length = 600)
    private String announcedTrip;

    @Column(name = "traveler_id", nullable = false)
    private UUID travelerId;

    /**
     * Porteur d'un trajet de société (V411) : un membre de son équipe qui voyage et scanne à sa place.
     * {@code travelerId} reste le créateur, celui qui négocie et touche l'argent. {@code null} : pas de
     * porteur (trajet ordinaire, ou trajet de société dont la société est elle-même le voyageur).
     *
     * <p>Lecture seule pour JPA : la colonne n'est écrite que par {@link AnnouncementRepository#assignCarrier},
     * pour qu'une entité chargée avant l'affectation ne la remette jamais à son ancienne valeur au flush.
     */
    @Column(name = "carrier_id", insertable = false, updatable = false)
    private UUID carrierId;

    /** Relances « associez un porteur » déjà envoyées (V411) : 0 aucune. Tenu par le rappel planifié. */
    @Column(name = "carrier_reminder_stage", nullable = false)
    private short carrierReminderStage = 0;

    /**
     * Magasin de départ d'un trajet de société (V415), facultatif. Son adresse est copiée dans {@code pickup_*} au
     * choix ({@link TripStoreSelection}) ; le nom, les horaires et le téléphone sont lus en direct.
     */
    @Column(name = "departure_store_id")
    private UUID departureStoreId;

    /** Magasin d'arrivée d'un trajet de société (V415), facultatif ; adresse copiée dans {@code delivery_*}. */
    @Column(name = "arrival_store_id")
    private UUID arrivalStoreId;

    @Column(name = "source_recurrence_id")
    private UUID sourceRecurrenceId;

    /** Voyage à plusieurs étapes (FLUTTER-4D, V299) : commun aux étapes, null hors voyage. */
    @Column(name = "trip_group_id")
    private UUID tripGroupId;

    /** Rang de l'étape dans son voyage, à partir de 1 ; null hors voyage. */
    @Column(name = "trip_leg_index")
    private Integer tripLegIndex;

    /** Trajet récurrent par dates précises (V319) : commun au trajet d'origine et à ses copies. */
    @Column(name = "series_id")
    private UUID seriesId;

    /**
     * En-tête {@code Idempotency-Key} de la création (V400), unique par voyageur parmi les trajets non
     * supprimés ; première étape seulement pour un voyage à étapes. Jamais rendue dans une réponse ni
     * journalisée. {@code null} : créé sans clé (ancienne app) ou par une autre route.
     */
    @Column(name = "idempotency_key", length = 64, updatable = false)
    private String idempotencyKey;

    @Column(name = "departure_city", nullable = false, length = 100)
    private String departureCity;

    @Column(name = "arrival_city", nullable = false, length = 100)
    private String arrivalCity;

    @Column(name = "departure_country_code", length = 2)
    private String departureCountryCode;

    @Column(name = "arrival_country_code", length = 2)
    private String arrivalCountryCode;

    @Column(name = "departure_date", nullable = false)
    private LocalDate departureDate;

    @Column(name = "departure_time")
    private LocalTime departureTime;

    // Instant canonique de départ (date + heure, fuseau ville de départ).
    // Référence du verrou d'annulation après remise (D1/D3). Nullable au niveau
    // schéma (best-effort) ; l'obligation est portée par @NotNull sur la requête.
    @Column(name = "departure_at")
    private OffsetDateTime departureAt;

    /** Suivi du voyageur : moment du « Je pars » (V354) ; null tant qu'il n'est pas parti. */
    @Column(name = "departed_at")
    private OffsetDateTime departedAt;

    /** Idempotence du push « tu pars ? » ; remis à null si le trajet est reporté. */
    @Column(name = "departure_prompt_sent_at")
    private OffsetDateTime departurePromptSentAt;

    /** Idempotence du push « tu es arrivé ? » ; remis à null si le trajet est reporté. */
    @Column(name = "arrival_prompt_sent_at")
    private OffsetDateTime arrivalPromptSentAt;

    @Column(name = "arrival_time")
    private LocalTime arrivalTime;

    /**
     * Date d'arrivée si le voyage arrive après le jour du départ (vol de nuit,
     * escale) ; null = même jour que le départ (FLUTTER-4E).
     */
    @Column(name = "arrival_date")
    private LocalDate arrivalDate;

    /** Fin de la fourchette d'arrivée (V382, bateau). Null = arrivée à date fixe. */
    @Column(name = "arrival_date_max")
    private LocalDate arrivalDateMax;

    /** Capacité totale en m³ (V382, bateau). Null hors bateau. */
    @Column(name = "volume_capacity_m3", precision = 8, scale = 3)
    private BigDecimal volumeCapacityM3;

    /** Volume restant en m³ (V382, bateau). Null hors bateau. */
    @Column(name = "available_volume_m3", precision = 8, scale = 3)
    private BigDecimal availableVolumeM3;

    /** Prix au m³ dans la devise du trajet (V382, bateau). Null hors bateau. */
    @Column(name = "price_per_m3", precision = 10, scale = 2)
    private BigDecimal pricePerM3;

    /** Nombre de reports déjà faits (V278, plafond {@link TripRescheduleRules#MAX_RESCHEDULES}). */
    @Column(name = "reschedule_count", nullable = false)
    private int rescheduleCount = 0;

    @Column(name = "handover_deadline")
    private LocalDateTime handoverDeadline;

    @Enumerated(EnumType.STRING)
    @Column(name = "transport_mode", nullable = false, length = 20)
    private TransportMode transportMode;

    /** Taille maximale acceptée par colis (V381, route). Null = non renseignée : aucun contrôle. */
    @Enumerated(EnumType.STRING)
    @Column(name = "max_item_size", length = 2)
    private ItemSize maxItemSize;

    /** Poids maximal par colis en kg (V381, route). Null = non renseigné : aucun contrôle. */
    @Column(name = "max_parcel_weight_kg", precision = 8, scale = 2)
    private BigDecimal maxParcelWeightKg;

    /**
     * Nombre d'escales d'un trajet en avion (FLUTTER-GE) : 0 direct, 1 une escale, 2 deux ou
     * plus. Null = non renseigné, et toujours null hors avion ({@link TripStops#normalize}).
     */
    @Column(name = "stops_count")
    private Short stopsCount;

    @Column(name = "pickup_address_label", nullable = false, length = 500)
    private String pickupAddressLabel;

    @Column(name = "pickup_lat", nullable = false, precision = 9, scale = 6)
    private java.math.BigDecimal pickupLat;

    @Column(name = "pickup_lng", nullable = false, precision = 9, scale = 6)
    private java.math.BigDecimal pickupLng;

    @Column(name = "delivery_address_label", nullable = false, length = 500)
    private String deliveryAddressLabel;

    @Column(name = "delivery_lat", nullable = false, precision = 9, scale = 6)
    private java.math.BigDecimal deliveryLat;

    @Column(name = "delivery_lng", nullable = false, precision = 9, scale = 6)
    private java.math.BigDecimal deliveryLng;

    /**
     * Kilos restants. Null pour le seul trajet bateau au m³ ({@link #isPricedPerM3()}, V382 :
     * chk_announcements_kg_or_m3) : tout lecteur doit tolérer null.
     */
    @Column(name = "available_kg", precision = 8, scale = 2)
    private BigDecimal availableKg;

    /** Capacité initiale en kilos ; null pour un trajet bateau au m³, comme {@link #availableKg}. */
    @Column(name = "total_kg", precision = 8, scale = 2)
    private BigDecimal totalKg;

    /** Prix au kilo ; null pour un trajet bateau au m³ (son prix est {@link #pricePerM3}). */
    @Column(name = "price_per_kg", precision = 10, scale = 2)
    private BigDecimal pricePerKg;

    @Column(name = "status", nullable = false, length = 20)
    @Enumerated(EnumType.STRING)
    private AnnouncementStatus status = AnnouncementStatus.ACTIVE;

    /**
     * Lot C — statut porté par l'annonce juste avant un retrait par la modération.
     * {@code null} tant qu'aucun retrait n'a eu lieu, et pour les lignes retirées avant
     * la migration V220 : {@code restoreByAdmin} retombe alors sur {@code ACTIVE}.
     */
    @Column(name = "status_before_removal", length = 20)
    @Enumerated(EnumType.STRING)
    private AnnouncementStatus statusBeforeRemoval;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency = "EUR";

    /**
     * Équivalent EUR de {@code pricePerKg} (4 décimales), échelle commune du marché
     * unifié : filtre « prix max », tri par prix et score de matching comparent ce
     * pivot, jamais le brut multidevise. Posé à l'écriture via
     * {@code ExchangeRateService.toEurPivot}, recalculé en masse quand l'admin
     * change un taux. Jamais servi au client : l'affichage converti passe par
     * {@code convertedPricePerKg}, calculé au taux courant à la lecture.
     */
    @Column(name = "price_per_kg_eur", precision = 19, scale = 4)
    private BigDecimal pricePerKgEur;

    @Column(name = "description", length = 500)
    private String description;

    @Column(name = "arrival_instructions", columnDefinition = "TEXT")
    private String arrivalInstructions;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(
            name = "announcement_accepted_types",
            joinColumns = @JoinColumn(name = "announcement_id")
    )
    @Column(name = "content_type", length = 100)
    private List<String> acceptedContentTypes = new ArrayList<>();

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(
            name = "announcement_refused_types",
            joinColumns = @JoinColumn(name = "announcement_id")
    )
    @Column(name = "content_type", length = 100)
    private List<String> refusedTypes = new ArrayList<>();

    @Column(name = "timezone", nullable = false, length = 50)
    private String timezone = TripTimezones.DEFAULT_ZONE;

    @Column(name = "total_trips_counted", nullable = false)
    private boolean totalTripsCounted = false;

    @Column(name = "traveler_is_pro", nullable = false)
    private boolean travelerIsPro = false;

    @org.hibernate.annotations.ColumnDefault("false")
    @Column(name = "traveler_is_gp_pro", nullable = false)
    private boolean travelerIsGpPro = false;

    /**
     * If non-null, this announcement is a "dedicated trip" — created by the
     * traveler in response to a sender's package_request via
     * POST /negotiations/{id}/create-dedicated-trip. It must NOT appear in
     * the public announcements search, only in the negotiating sender's view.
     */
    @Column(name = "linked_package_request_id")
    private UUID linkedPackageRequestId;

    /**
     * Surplus capacity (capacité excédentaire) — only meaningful for dedicated trips.
     * reservedKg: part réservée à la négociation (immuable), 0 pour les trajets normaux.
     * surplusEligible: la négociation est payée → le voyageur peut ouvrir le surplus.
     * surplusPublished: le surplus est ouvert et visible dans la recherche publique.
     */
    @Column(name = "reserved_kg", nullable = false, precision = 8, scale = 2)
    private BigDecimal reservedKg = BigDecimal.ZERO;

    @Column(name = "surplus_eligible", nullable = false)
    private boolean surplusEligible = false;

    @Column(name = "surplus_published", nullable = false)
    private boolean surplusPublished = false;

    /**
     * Trajet caché par son voyageur : absent de la recherche et de toutes les surfaces publiques,
     * sans changement de statut (ACTIVE ou FULL) et sans toucher aux colis existants. Aucune
     * nouvelle demande, offre ni négociation n'y est acceptée tant qu'il est caché.
     */
    @Column(name = "hidden", nullable = false)
    private boolean hidden = false;

    /** « Je reçois des achats en ligne » (Shopping, lot 3), réglé par {@link #setShoppingOption}. */
    @Column(name = "shopping_enabled", nullable = false)
    private boolean shoppingEnabled = false;

    /** Poids maximum d'une commande en ligne, en kg ; null = aucun maximum propre. */
    @Column(name = "shopping_max_kg", precision = 5, scale = 2)
    private BigDecimal shoppingMaxKg;

    /** Adresse du carnet du voyageur où il reçoit les achats : jamais servie à un autre que lui. */
    @Column(name = "shopping_pickup_address_id")
    private UUID shoppingPickupAddressId;

    /** Nom écrit sur le colis : jamais servi à un autre que le voyageur. */
    @Column(name = "shopping_recipient_name", length = 120)
    private String shoppingRecipientName;

    /** Numéro que le livreur du marchand appelle (E.164), choisi par le voyageur : jamais servi à un autre que lui. */
    @Column(name = "shopping_phone", length = 16)
    private String shoppingPhone;

    /** Dernier réglage de l'option ; null = jamais réglée. */
    @Column(name = "shopping_option_at")
    private LocalDateTime shoppingOptionAt;

    /**
     * Nombre de consultations de la page publique de partage (l'affiche générée
     * dans l'app et postée par le voyageur sur ses propres canaux).
     *
     * Nullable à dessein : une colonne NOT NULL ajoutée en V213 casserait les
     * tests de migration sur H2, dont le DDL est dérivé de JPA sans reprendre
     * le DEFAULT déclaré côté Flyway. Toutes les lectures passent par COALESCE.
     */
    @Column(name = "share_view_count")
    private Long shareViewCount = 0L;

    /**
     * Sender « réservé » d'un trajet dédié : l'expéditeur de la négociation pour
     * qui ce trajet a été créé. NULL pour les trajets non dédiés. Sert à empêcher
     * ce sender de re-bidder sur le surplus de son propre trajet (il a déjà son
     * colis réservé dessus).
     */
    @Column(name = "reserved_sender_id")
    private UUID reservedSenderId;

    @Convert(converter = PaymentMethodSetConverter.class)
    @Column(name = "accepted_payment_methods", nullable = false)
    private Set<PaymentMethod> acceptedPaymentMethods = EnumSet.of(PaymentMethod.STRIPE);

    /**
     * Le voyageur a explicitement décoché la carte alors qu'il pouvait l'offrir (FLUTTER-FT).
     * La réouverture automatique à la carte après onboarding Stripe la respecte.
     */
    @Column(name = "card_declined", nullable = false)
    @org.hibernate.annotations.ColumnDefault("false")
    private boolean cardDeclined = false;

    @Enumerated(EnumType.STRING)
    @Column(name = "capacity_unit", nullable = false, length = 20)
    private CapacityUnit capacityUnit = CapacityUnit.SUITCASE_23KG;

    @Enumerated(EnumType.STRING)
    @Column(name = "pricing_mode", nullable = false, length = 10)
    private PricingMode pricingMode = PricingMode.KG;

    /** Le voyageur accepte les propositions de prix. Défaut false : un trajet
     *  publié avant cette fonctionnalité reste à prix ferme. */
    @Column(name = "negotiable", nullable = false, columnDefinition = "boolean default false")
    private boolean negotiable = false;

    public String getTimezone() { return timezone; }
    public void setTimezone(String timezone) { this.timezone = timezone; }

    public boolean isTotalTripsCounted() { return totalTripsCounted; }
    public void setTotalTripsCounted(boolean totalTripsCounted) { this.totalTripsCounted = totalTripsCounted; }

    public boolean isTravelerIsPro() { return travelerIsPro; }
    public void setTravelerIsPro(boolean travelerIsPro) { this.travelerIsPro = travelerIsPro; }

    public boolean isTravelerIsGpPro() { return travelerIsGpPro; }
    public void setTravelerIsGpPro(boolean travelerIsGpPro) { this.travelerIsGpPro = travelerIsGpPro; }

    public UUID getLinkedPackageRequestId() { return linkedPackageRequestId; }
    public void setLinkedPackageRequestId(UUID linkedPackageRequestId) { this.linkedPackageRequestId = linkedPackageRequestId; }

    public BigDecimal getReservedKg() { return reservedKg; }
    public void setReservedKg(BigDecimal reservedKg) { this.reservedKg = reservedKg; }
    public boolean isSurplusEligible() { return surplusEligible; }
    public void setSurplusEligible(boolean surplusEligible) { this.surplusEligible = surplusEligible; }
    public boolean isShoppingEnabled() { return shoppingEnabled; }
    public BigDecimal getShoppingMaxKg() { return shoppingMaxKg; }
    public UUID getShoppingPickupAddressId() { return shoppingPickupAddressId; }
    public String getShoppingRecipientName() { return shoppingRecipientName; }
    public String getShoppingPhone() { return shoppingPhone; }
    public LocalDateTime getShoppingOptionAt() { return shoppingOptionAt; }

    /** Active l'option avec ce réglage, qui remplace l'ancien. */
    public void setShoppingOption(BigDecimal maxKg, UUID pickupAddressId, String recipientName, String phone,
                                  LocalDateTime at) {
        this.shoppingEnabled = true;
        this.shoppingMaxKg = maxKg;
        this.shoppingPickupAddressId = pickupAddressId;
        this.shoppingRecipientName = recipientName;
        this.shoppingPhone = phone;
        this.shoppingOptionAt = at;
    }

    /** Éteint l'option ; son réglage reste, pour la rallumer sans rien ressaisir. */
    public void disableShoppingOption(LocalDateTime at) {
        this.shoppingEnabled = false;
        this.shoppingOptionAt = at;
    }

    /** Le trajet peut-il recevoir des achats en ligne ? En avion, et sans remise dans un magasin au départ. */
    public boolean isShoppingOptionPossible() {
        return transportMode == TransportMode.PLANE && departureStoreId == null;
    }

    /**
     * Nouvelle date d'une série ou d'une récurrence : reprend le réglage de {@code source}, allumé seulement si ce
     * trajet-ci peut recevoir des achats.
     */
    public void copyShoppingOptionFrom(AnnouncementEntity source) {
        this.shoppingEnabled = source.shoppingEnabled && isShoppingOptionPossible();
        this.shoppingMaxKg = source.shoppingMaxKg;
        this.shoppingPickupAddressId = source.shoppingPickupAddressId;
        this.shoppingRecipientName = source.shoppingRecipientName;
        this.shoppingPhone = source.shoppingPhone;
        this.shoppingOptionAt = source.shoppingOptionAt;
    }

    /** Trajet modifié (bus, magasin de départ) : l'option s'éteint s'il ne peut plus recevoir d'achats. */
    public void dropShoppingOptionIfImpossible() {
        if (!isShoppingOptionPossible()) {
            this.shoppingEnabled = false;
        }
    }

    public boolean isHidden() { return hidden; }
    public void setHidden(boolean hidden) { this.hidden = hidden; }
    public boolean isSurplusPublished() { return surplusPublished; }
    public void setSurplusPublished(boolean surplusPublished) { this.surplusPublished = surplusPublished; }

    /**
     * Jamais null pour l'appelant : les lignes antérieures à V213 valent NULL en base.
     *
     * <p>Pas de setter : la colonne n'est écrite que par
     * {@code AnnouncementRepository.incrementShareViewCount}, qui incrémente sans
     * charger l'entité. Un setter n'aurait aucun appelant.
     */
    public long getShareViewCount() { return shareViewCount == null ? 0L : shareViewCount; }

    /**
     * A dedicated trip (linkedPackageRequestId != null) is tied to a private
     * negotiation: its capacity is reserved for the negotiating sender. Until the
     * traveler explicitly opens the surplus capacity (surplusPublished == true,
     * after the negotiating sender has paid), NO third-party sender may bid on it.
     * <p>
     * This guard MUST be checked in every public bid-creation entry point
     * (cash bids via {@code BidService.createBid}, Stripe checkout via
     * {@code BidCheckoutService.checkout}) so a third party cannot drive an escrow
     * against the reserved capacity of a private negotiation. Centralised here so a
     * future entry point cannot drift from the rule. Read-only, no extra dependencies.
     */
    public boolean isClosedToThirdPartyBids() {
        return linkedPackageRequestId != null && !surplusPublished;
    }

    /**
     * L'annonce peut-elle être montrée à un tiers non authentifié.
     *
     * <p>Pendant en mémoire de {@code AnnouncementSpecification.hasStatus(ACTIVE)
     * .and(publicOrOpenSurplus())}, la règle du feed de recherche : mêmes deux
     * conditions, exprimées ici pour les surfaces qui tiennent déjà l'entité et
     * n'ont donc pas de Specification à composer — au premier chef la page
     * publique de partage d'une affiche.
     *
     * <p>Centralisé pour la même raison que {@link #isClosedToThirdPartyBids()} :
     * une surface publique qui redécide « status == ACTIVE » de son côté finit
     * par exposer un trajet dédié, dont la capacité est réservée à une
     * négociation privée. {@code FULL} est exclu à dessein — sans place
     * restante, présenter le trajet comme réservable envoie du trafic vers un
     * appel à l'action que le backend refusera.
     */
    public boolean isPubliclyListable() {
        return status == AnnouncementStatus.ACTIVE && isPubliclyVisible();
    }

    /**
     * Règle de visibilité publique d'un trajet, indépendante du statut : un trajet
     * public ({@code linkedPackageRequestId == null}) est toujours visible ; un
     * trajet dédié (créé depuis une négociation, capacité réservée à
     * l'expéditeur négociant) ne l'est que si son surplus est ouvert
     * ({@code surplusPublished}) ET qu'il reste de la place ({@code availableKg > 0}).
     *
     * <p><b>Pendant en mémoire EXACT de
     * {@link AnnouncementSpecification#publicOrOpenSurplus()}</b> — les deux
     * doivent évoluer ensemble (test de cohérence :
     * {@code AnnouncementSurplusSpecificationTest}). Un {@code availableKg} null
     * vaut « pas de place », comme {@code NULL > 0} en SQL.
     *
     * <p>À appliquer à toute surface qui montre un trajet à un tiers à partir
     * d'une entité déjà chargée ou d'une requête sans Specification : alertes
     * corridor (correspondances, push instantané, digest — FLUTTER-EW), page
     * publique de partage (via {@link #isPubliclyListable()}).
     */
    public boolean isPubliclyVisible() {
        if (hidden) {
            return false;
        }
        return linkedPackageRequestId == null
                || (surplusPublished
                    && availableKg != null
                    && availableKg.compareTo(BigDecimal.ZERO) > 0);
    }

    /**
     * La date limite de remise des colis est-elle atteinte à l'instant {@code now} ?
     *
     * <p>{@code handoverDeadline} est stockée en <b>UTC</b>, comme tout {@code LocalDateTime}
     * du projet : l'app l'envoie en {@code toUtc().toIso8601String()}, Jackson retire le
     * « Z » à la lecture et {@code JacksonConfig} le remet à l'écriture. On la compare donc
     * telle quelle à {@code now}, sans passer par le fuseau du trajet. La lire comme une
     * heure murale de la ville de départ fermait le dépôt deux heures trop tôt à Paris en
     * été (YADONY-FLUTTER-PROD-1R : limite 18:30Z, demande refusée en 409 à 16:33Z).
     * Le fuseau du trajet ne sert qu'à l'AFFICHAGE de cette heure. Sans date limite
     * (annonces antérieures à V207), rien n'est considéré comme dépassé.
     *
     * <p>Au-delà de cette date, le voyageur n'attend plus de colis : une demande créée
     * après coup naît directement « fenêtre de remise dépassée », et la seule issue que
     * l'app proposait était de signaler l'absence du voyageur (feedback FLUTTER-46/47).
     */
    public boolean isHandoverDeadlinePassed(Instant now) {
        if (handoverDeadline == null) {
            return false;
        }
        return !HandoverDeadlineRules.deadlineInstant(handoverDeadline).isAfter(now);
    }

    public UUID getReservedSenderId() { return reservedSenderId; }
    public void setReservedSenderId(UUID reservedSenderId) { this.reservedSenderId = reservedSenderId; }

    /**
     * True if {@code senderId} is the negotiating sender for whom this dedicated
     * trip was created. That sender already holds the reserved capacity (their
     * negotiated parcel), so they must NOT be able to place an additional bid on
     * the same trip's surplus — they would end up with two shipments on one trip.
     * <p>
     * Checked in every public bid-creation entry point ({@code BidService.createBid},
     * {@code BidCheckoutService.checkout}). Deterministic: it does not depend on the
     * negotiation bid having been materialised, so it holds even if that bid is
     * missing or delayed. Read-only, no extra dependencies.
     */
    public boolean isReservedSender(UUID senderId) {
        return reservedSenderId != null && reservedSenderId.equals(senderId);
    }

    public UUID getTravelerId() { return travelerId; }
    public void setTravelerId(UUID travelerId) { this.travelerId = travelerId; }

    public UUID getCarrierId() { return carrierId; }

    public UUID getDepartureStoreId() { return departureStoreId; }
    public void setDepartureStoreId(UUID departureStoreId) { this.departureStoreId = departureStoreId; }

    public UUID getArrivalStoreId() { return arrivalStoreId; }
    public void setArrivalStoreId(UUID arrivalStoreId) { this.arrivalStoreId = arrivalStoreId; }

    public short getCarrierReminderStage() { return carrierReminderStage; }
    public void setCarrierReminderStage(short carrierReminderStage) { this.carrierReminderStage = carrierReminderStage; }

    public UUID getSourceRecurrenceId() { return sourceRecurrenceId; }
    public void setSourceRecurrenceId(UUID sourceRecurrenceId) { this.sourceRecurrenceId = sourceRecurrenceId; }

    public UUID getSeriesId() { return seriesId; }
    public void setSeriesId(UUID seriesId) { this.seriesId = seriesId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
    public UUID getTripGroupId() { return tripGroupId; }
    public void setTripGroupId(UUID tripGroupId) { this.tripGroupId = tripGroupId; }

    public Integer getTripLegIndex() { return tripLegIndex; }
    public void setTripLegIndex(Integer tripLegIndex) { this.tripLegIndex = tripLegIndex; }

    public String getDepartureCity() { return departureCity; }
    public void setDepartureCity(String departureCity) { this.departureCity = departureCity; }

    public String getArrivalCity() { return arrivalCity; }
    public void setArrivalCity(String arrivalCity) { this.arrivalCity = arrivalCity; }

    public String getDepartureCountryCode() { return departureCountryCode; }
    public void setDepartureCountryCode(String departureCountryCode) { this.departureCountryCode = departureCountryCode; }

    public String getArrivalCountryCode() { return arrivalCountryCode; }
    public void setArrivalCountryCode(String arrivalCountryCode) { this.arrivalCountryCode = arrivalCountryCode; }

    public LocalDate getDepartureDate() { return departureDate; }
    public void setDepartureDate(LocalDate departureDate) { this.departureDate = departureDate; }

    public LocalTime getDepartureTime() { return departureTime; }
    public void setDepartureTime(LocalTime departureTime) { this.departureTime = departureTime; }

    public OffsetDateTime getDepartureAt() { return departureAt; }
    public void setDepartureAt(OffsetDateTime departureAt) { this.departureAt = departureAt; }

    public LocalTime getArrivalTime() { return arrivalTime; }
    public LocalDate getArrivalDate() { return arrivalDate; }
    public void setArrivalDate(LocalDate arrivalDate) { this.arrivalDate = arrivalDate; }
    public LocalDate getArrivalDateMax() { return arrivalDateMax; }
    public void setArrivalDateMax(LocalDate arrivalDateMax) { this.arrivalDateMax = arrivalDateMax; }
    public BigDecimal getVolumeCapacityM3() { return volumeCapacityM3; }
    public void setVolumeCapacityM3(BigDecimal volumeCapacityM3) { this.volumeCapacityM3 = volumeCapacityM3; }
    public BigDecimal getAvailableVolumeM3() { return availableVolumeM3; }
    public void setAvailableVolumeM3(BigDecimal availableVolumeM3) { this.availableVolumeM3 = availableVolumeM3; }
    public BigDecimal getPricePerM3() { return pricePerM3; }
    public void setPricePerM3(BigDecimal pricePerM3) { this.pricePerM3 = pricePerM3; }

    /**
     * Trajet bateau vendu au m³ : prix au m³ renseigné, aucun kilo (capacité, capacité initiale et
     * prix au kilo nuls, V382 chk_announcements_kg_or_m3). Un trajet bateau au kilo répond non.
     */
    public boolean isPricedPerM3() {
        return transportMode == TransportMode.BOAT && pricePerM3 != null;
    }

    /**
     * Plus aucune place : volume restant à 0 pour un trajet au m³, kilos restants à 0 sinon (le
     * kilo libre n'est jamais plein). Une capacité inconnue (null) n'est pas « pleine ».
     */
    public boolean hasNoCapacityLeft() {
        if (isPricedPerM3()) {
            return availableVolumeM3 != null && availableVolumeM3.signum() <= 0;
        }
        return capacityUnit != CapacityUnit.KG_FREE && availableKg != null && availableKg.signum() <= 0;
    }
    public int getRescheduleCount() { return rescheduleCount; }
    public void setRescheduleCount(int rescheduleCount) { this.rescheduleCount = rescheduleCount; }
    public void setArrivalTime(LocalTime arrivalTime) { this.arrivalTime = arrivalTime; }

    public TransportMode getTransportMode() { return transportMode; }
    public void setTransportMode(TransportMode transportMode) { this.transportMode = transportMode; }
    public ItemSize getMaxItemSize() { return maxItemSize; }
    public void setMaxItemSize(ItemSize maxItemSize) { this.maxItemSize = maxItemSize; }
    public BigDecimal getMaxParcelWeightKg() { return maxParcelWeightKg; }
    public void setMaxParcelWeightKg(BigDecimal maxParcelWeightKg) { this.maxParcelWeightKg = maxParcelWeightKg; }

    public Integer getStopsCount() { return stopsCount == null ? null : stopsCount.intValue(); }
    public void setStopsCount(Integer stopsCount) {
        this.stopsCount = stopsCount == null ? null : stopsCount.shortValue();
    }

    public boolean isCardDeclined() { return cardDeclined; }
    public void setCardDeclined(boolean cardDeclined) { this.cardDeclined = cardDeclined; }

    public String getPickupAddressLabel() { return pickupAddressLabel; }
    public void setPickupAddressLabel(String v) { this.pickupAddressLabel = v; }
    public java.math.BigDecimal getPickupLat() { return pickupLat; }
    public void setPickupLat(java.math.BigDecimal v) { this.pickupLat = v; }
    public java.math.BigDecimal getPickupLng() { return pickupLng; }
    public void setPickupLng(java.math.BigDecimal v) { this.pickupLng = v; }
    public String getDeliveryAddressLabel() { return deliveryAddressLabel; }
    public void setDeliveryAddressLabel(String v) { this.deliveryAddressLabel = v; }
    public java.math.BigDecimal getDeliveryLat() { return deliveryLat; }
    public void setDeliveryLat(java.math.BigDecimal v) { this.deliveryLat = v; }
    public java.math.BigDecimal getDeliveryLng() { return deliveryLng; }
    public void setDeliveryLng(java.math.BigDecimal v) { this.deliveryLng = v; }

    public BigDecimal getAvailableKg() { return availableKg; }
    public void setAvailableKg(BigDecimal availableKg) { this.availableKg = availableKg; }

    /**
     * Réserve {@code weightKg} sur la capacité restante et bascule l'annonce {@code FULL} quand
     * elle tombe à zéro (sauf si elle est déjà hors marché). Sans effet — et sans bascule — pour
     * une capacité libre ({@code KG_FREE}) ou un bid sans poids : condition COMBINÉE, jamais deux
     * gardes séparées, sinon un bid de grille sans poids pouvait marquer ou démarquer
     * {@code FULL} sans qu'aucun kilo n'ait bougé. Miroir exact de {@link #releaseCapacity}.
     *
     * @return {@code true} si l'annonce a changé (l'appelant la sauvegarde alors)
     */
    public boolean reserveCapacity(BigDecimal weightKg) {
        // Trajet bateau au m³ (availableKg nul) : aucun kilo à suivre, son volume est pris et rendu par
        // TripCapacity, seul point d'entrée des acceptations et des rendus.
        if (capacityUnit == CapacityUnit.KG_FREE || weightKg == null || availableKg == null) {
            return false;
        }
        availableKg = availableKg.subtract(weightKg);
        if (availableKg.compareTo(BigDecimal.ZERO) <= 0 && !AnnouncementStatus.OUT_OF_MARKET.contains(status)) {
            status = AnnouncementStatus.FULL;
        }
        return true;
    }

    /**
     * Rend {@code weightKg} à la capacité restante et rouvre une annonce {@code FULL}. Inverse
     * exact de {@link #reserveCapacity} : même condition combinée pour l'ajout de poids ET la
     * bascule {@code FULL → ACTIVE} — un bid sans poids n'a jamais rempli une annonce, il ne
     * doit jamais en rouvrir une (elle réapparaîtrait en recherche avec zéro kilo disponible).
     *
     * @return {@code true} si l'annonce a changé (l'appelant la sauvegarde alors)
     */
    public boolean releaseCapacity(BigDecimal weightKg) {
        if (capacityUnit == CapacityUnit.KG_FREE || weightKg == null || availableKg == null) {
            return false;
        }
        availableKg = availableKg.add(weightKg);
        if (status == AnnouncementStatus.FULL) {
            status = AnnouncementStatus.ACTIVE;
        }
        return true;
    }

    public BigDecimal getTotalKg() { return totalKg; }
    public void setTotalKg(BigDecimal totalKg) { this.totalKg = totalKg; }

    public BigDecimal getPricePerKg() { return pricePerKg; }
    public void setPricePerKg(BigDecimal pricePerKg) { this.pricePerKg = pricePerKg; }

    public AnnouncementStatus getStatus() { return status; }

    public java.time.LocalDateTime getPublishedAt() { return publishedAt; }
    public void setPublishedAt(java.time.LocalDateTime publishedAt) { this.publishedAt = publishedAt; }

    /** Couvre tous les chemins de création : un trajet qui naît non brouillon est publié à cet instant. */
    @jakarta.persistence.PrePersist
    void stampPublishedAtOnCreate() {
        if (publishedAt == null && status != AnnouncementStatus.DRAFT) {
            publishedAt = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
        }
        if (status != AnnouncementStatus.DRAFT) {
            markAnnounced();
        }
    }

    /**
     * Note que ce trajet est annoncé avec ses villes et sa date actuelles.
     *
     * @return faux s'il l'avait déjà été à l'identique : abonnés, alertes et expéditeurs fidèles sont déjà prévenus
     */
    boolean markAnnounced() {
        String trip = departureCity + "|" + arrivalCity + "|" + departureDate;
        if (trip.equals(announcedTrip)) {
            return false;
        }
        announcedTrip = trip;
        return true;
    }

    AnnouncementStatus getPersistedStatus() { return persistedStatus; }

    void markStatusPersisted() { this.persistedStatus = status; }
    public void setStatus(AnnouncementStatus status) { this.status = status; }

    public AnnouncementStatus getStatusBeforeRemoval() { return statusBeforeRemoval; }
    public void setStatusBeforeRemoval(AnnouncementStatus statusBeforeRemoval) {
        this.statusBeforeRemoval = statusBeforeRemoval;
    }

    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }

    public BigDecimal getPricePerKgEur() { return pricePerKgEur; }
    public void setPricePerKgEur(BigDecimal pricePerKgEur) { this.pricePerKgEur = pricePerKgEur; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getArrivalInstructions() { return arrivalInstructions; }
    public void setArrivalInstructions(String arrivalInstructions) { this.arrivalInstructions = arrivalInstructions; }

    public List<String> getAcceptedContentTypes() { return acceptedContentTypes; }
    public void setAcceptedContentTypes(List<String> acceptedContentTypes) { this.acceptedContentTypes = acceptedContentTypes; }

    public List<String> getRefusedTypes() { return refusedTypes; }
    public void setRefusedTypes(List<String> refusedTypes) { this.refusedTypes = refusedTypes; }

    public Set<PaymentMethod> getAcceptedPaymentMethods() { return acceptedPaymentMethods; }
    public void setAcceptedPaymentMethods(Set<PaymentMethod> acceptedPaymentMethods) { this.acceptedPaymentMethods = acceptedPaymentMethods; }

    public CapacityUnit getCapacityUnit() { return capacityUnit; }
    public void setCapacityUnit(CapacityUnit capacityUnit) { this.capacityUnit = capacityUnit; }

    public PricingMode getPricingMode() { return pricingMode; }
    public void setPricingMode(PricingMode pricingMode) { this.pricingMode = pricingMode; }

    public boolean isNegotiable() { return negotiable; }
    public void setNegotiable(boolean negotiable) { this.negotiable = negotiable; }

    public LocalDateTime getHandoverDeadline() { return handoverDeadline; }
    public void setHandoverDeadline(LocalDateTime handoverDeadline) { this.handoverDeadline = handoverDeadline; }

    public OffsetDateTime getDepartedAt() { return departedAt; }
    public void setDepartedAt(OffsetDateTime departedAt) { this.departedAt = departedAt; }

    public OffsetDateTime getDeparturePromptSentAt() { return departurePromptSentAt; }
    public void setDeparturePromptSentAt(OffsetDateTime v) { this.departurePromptSentAt = v; }

    public OffsetDateTime getArrivalPromptSentAt() { return arrivalPromptSentAt; }
    public void setArrivalPromptSentAt(OffsetDateTime v) { this.arrivalPromptSentAt = v; }
}

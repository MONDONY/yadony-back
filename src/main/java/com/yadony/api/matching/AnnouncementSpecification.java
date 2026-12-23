package com.yadony.api.matching;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserBlockEntity;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.MobileMoneyPayoutStatus;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.currency.CurrencyPaymentRails;
import com.yadony.api.payments.currency.SupportedCurrency;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.springframework.data.jpa.domain.Specification;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public class AnnouncementSpecification {

    public static Specification<AnnouncementEntity> hasStatus(AnnouncementStatus status) {
        return (root, query, cb) -> cb.equal(root.get("status"), status);
    }

    /**
     * FLUTTER-JH : trajets réservables ({@code ACTIVE}) plus trajets complets
     * ({@code FULL}) dont le départ n'est pas passé. Un trajet annulé, retiré, en
     * cours ou terminé n'y entre jamais ; un trajet complet déjà parti non plus, il
     * n'aurait plus de place à libérer.
     */
    public static Specification<AnnouncementEntity> bookableOrUpcomingFull(LocalDate today) {
        return (root, query, cb) -> cb.or(
                cb.equal(root.get("status"), AnnouncementStatus.ACTIVE),
                cb.and(
                        cb.equal(root.get("status"), AnnouncementStatus.FULL),
                        cb.greaterThanOrEqualTo(root.get("departureDate"), today)));
    }

    /**
     * FLUTTER-JH : ordonne les trajets réservables AVANT les complets, puis selon
     * {@code sort}. Porté par la spécification et non par le {@code Pageable} : Spring
     * Data ne sait pas trier sur une expression ({@code CASE}). L'appelant passe donc
     * un {@code Pageable} non trié, sinon son tri écraserait celui-ci. Sans effet sur
     * la requête de comptage.
     */
    public static Specification<AnnouncementEntity> bookableFirstThen(org.springframework.data.domain.Sort sort) {
        return ordered(sort, true, false);
    }

    /**
     * Tri par prix : les trajets sans pivot de prix au kilo (bateau au m³, V382) passent APRÈS les
     * trajets au kilo, dans les deux sens. Sans cela, PostgreSQL range les NULL en tête d'un tri
     * décroissant ({@code NULLS FIRST}) et le tri « prix décroissant » s'ouvrirait sur des trajets
     * sans prix au kilo ; Spring Data refuse de poser {@code NullHandling} sur une requête Criteria.
     * Même règle que le tri en mémoire du bloc 2 ({@code nullsLast}). Comme {@link #bookableFirstThen},
     * le tri est porté par la spécification : l'appelant passe un {@code Pageable} non trié.
     * {@code bookableFirst} ajoute, devant, la règle « réservables avant les complets ».
     */
    public static Specification<AnnouncementEntity> unpricedLastThen(org.springframework.data.domain.Sort sort,
                                                                    boolean bookableFirst) {
        return ordered(sort, bookableFirst, true);
    }

    private static Specification<AnnouncementEntity> ordered(org.springframework.data.domain.Sort sort,
                                                             boolean bookableFirst, boolean unpricedLast) {
        return (root, query, cb) -> {
            Class<?> resultType = query.getResultType();
            if (resultType != Long.class && resultType != long.class) {
                List<jakarta.persistence.criteria.Order> orders = new ArrayList<>();
                if (bookableFirst) {
                    orders.add(cb.asc(cb.selectCase()
                            .when(cb.equal(root.get("status"), AnnouncementStatus.FULL), 1)
                            .otherwise(0)));
                }
                if (unpricedLast) {
                    orders.add(cb.asc(cb.selectCase()
                            .when(cb.isNull(root.get("pricePerKgEur")), 1)
                            .otherwise(0)));
                }
                orders.addAll(org.springframework.data.jpa.repository.query.QueryUtils.toOrders(sort, root, cb));
                query.orderBy(orders);
            }
            return null;
        };
    }

    public static Specification<AnnouncementEntity> hasDepartureCity(String city) {
        return (root, query, cb) -> cb.equal(cb.lower(root.get("departureCity")), city.toLowerCase());
    }

    public static Specification<AnnouncementEntity> hasArrivalCity(String city) {
        return (root, query, cb) -> cb.equal(cb.lower(root.get("arrivalCity")), city.toLowerCase());
    }

    /**
     * Trajets qui partent de ce pays (code ISO alpha-2 {@code departure_country_code}), casse ignorée. Nul ou vide :
     * aucun filtre. Un trajet sans code pays n'y passe jamais.
     */
    public static Specification<AnnouncementEntity> hasDepartureCountry(String iso2) {
        return countryEquals("departureCountryCode", iso2);
    }

    /** Pendant de {@link #hasDepartureCountry} pour le pays d'arrivée ({@code arrival_country_code}). */
    public static Specification<AnnouncementEntity> hasArrivalCountry(String iso2) {
        return countryEquals("arrivalCountryCode", iso2);
    }

    private static Specification<AnnouncementEntity> countryEquals(String attribute, String iso2) {
        String wanted = iso2 == null ? "" : iso2.strip().toUpperCase(Locale.ROOT);
        return (root, query, cb) -> wanted.isEmpty()
                ? cb.conjunction()
                : cb.equal(cb.upper(root.get(attribute)), wanted);
    }

    public static Specification<AnnouncementEntity> departureDateFrom(LocalDate from) {
        return (root, query, cb) -> cb.greaterThanOrEqualTo(root.get("departureDate"), from);
    }

    public static Specification<AnnouncementEntity> departureDateTo(LocalDate to) {
        return (root, query, cb) -> cb.lessThanOrEqualTo(root.get("departureDate"), to);
    }

    /**
     * Exclut les trajets dont la date limite de remise des colis est passée : on ne peut
     * plus y faire de demande ({@code BidService#assertCanBidOn} la refuse en 409).
     *
     * <p>{@code handoverDeadline} est stockée en UTC (convention des {@code LocalDateTime}
     * du projet) : la comparaison avec {@code nowUtc} est exacte, sans écart de fuseau, et
     * suit la même règle que la garde de création ({@link AnnouncementEntity#isHandoverDeadlinePassed},
     * YADONY-FLUTTER-PROD-1R). Une annonce sans date limite (antérieure à V207) reste visible.
     */
    public static Specification<AnnouncementEntity> handoverDeadlineNotPassed(LocalDateTime nowUtc) {
        return (root, query, cb) -> cb.or(
                cb.isNull(root.get("handoverDeadline")),
                cb.greaterThan(root.get("handoverDeadline"), nowUtc));
    }

    /**
     * Capacité restante d'au moins {@code kg}. Un trajet en capacité libre
     * ({@link CapacityUnit#KG_FREE}) passe toujours : sa capacité n'est pas bornée et son
     * {@code availableKg} n'est qu'une valeur technique (≈ 1), jamais décrémentée par les
     * réservations. Sans cette exception, « Valise 23 kg » excluait tous les trajets en
     * kilo libre (YADONY-FLUTTER-PROD-Z). Même règle que
     * {@link AnnouncementEntity#reserveCapacity} (aucune limite en KG_FREE).
     */
    // Un trajet bateau au m³ (availableKg nul, V382) ne passe ni cette borne ni maxAvailableKg :
    // « NULL >= x » est faux en SQL. SearchCriteriaMatcher reproduit la même règle en mémoire.
    public static Specification<AnnouncementEntity> minAvailableKg(BigDecimal kg) {
        return (root, query, cb) -> cb.or(
                cb.equal(root.get("capacityUnit"), CapacityUnit.KG_FREE),
                cb.greaterThanOrEqualTo(root.get("availableKg"), kg));
    }

    /**
     * {@link #minAvailableKg} pour un trajet au kilo ; un trajet bateau vendu au m³ (prix au m³ renseigné, aucun
     * kilo, V382 chk_announcements_kg_or_m3) passe toujours : sa capacité est un volume, comparé en mémoire par
     * l'appelant ({@code ParcelFitRules.fitsTripVolume}). Réservé au rematch, où un colis au m³ peut porter un
     * poids (poids max par colis) sans que ce poids soit une capacité.
     */
    public static Specification<AnnouncementEntity> minAvailableKgOrPricedPerM3(BigDecimal kg) {
        return (root, query, cb) -> cb.or(
                cb.isNotNull(root.get("pricePerM3")),
                cb.equal(root.get("capacityUnit"), CapacityUnit.KG_FREE),
                cb.greaterThanOrEqualTo(root.get("availableKg"), kg));
    }

    /**
     * Capacité restante d'au plus {@code kg}. Comportement inchangé pour
     * {@link CapacityUnit#KG_FREE} : son {@code availableKg} technique (≈ 1) le laisse
     * passer, comme avant. La borne haute de la fourchette de poids de l'accueil ne doit
     * pas faire disparaître un trajet qui accepte justement les petits colis.
     */
    public static Specification<AnnouncementEntity> maxAvailableKg(BigDecimal kg) {
        return (root, query, cb) -> cb.lessThanOrEqualTo(root.get("availableKg"), kg);
    }

    /**
     * Borne haute de prix comparée sur le pivot EUR ({@code price_per_kg_eur}), jamais
     * sur le brut : le fil mélange les devises, et « pricePerKg <= 10 » n'a aucun sens
     * entre une annonce à 8 EUR et une à 5000 XOF. L'appelant convertit la borne
     * (saisie dans la devise du lecteur) via {@code ExchangeRateService.toEurPivot}.
     * Pivot non null pour tout trajet au kilo (price_per_kg + CHECK > 0 depuis V3, backfill V235).
     * Un trajet bateau au m³ (V382) n'a ni prix au kilo ni pivot : « NULL <= x » étant faux, il est
     * exclu de ce filtre, qui ne porte que sur un prix au kilo.
     */
    public static Specification<AnnouncementEntity> maxPricePerKgEur(BigDecimal maxEur) {
        return (root, query, cb) -> cb.lessThanOrEqualTo(root.get("pricePerKgEur"), maxEur);
    }

    /**
     * Bateau : volume restant d'au moins {@code m3}. Strict : un trajet au kilo n'a pas de volume
     * ({@code available_volume_m3} nul, V382 chk_announcements_boat_columns) et « NULL >= x » est faux,
     * il est donc exclu, comme un trajet au m³ l'est d'un filtre en kilos.
     */
    public static Specification<AnnouncementEntity> minAvailableVolume(BigDecimal m3) {
        return (root, query, cb) -> cb.greaterThanOrEqualTo(root.get("availableVolumeM3"), m3);
    }

    /**
     * Bateau : prix au m³ d'au plus la borne de la devise du trajet. Le prix au m³ n'a pas de pivot
     * EUR : l'appelant convertit la borne (saisie dans la devise du lecteur) vers chaque devise
     * connue ({@code boundByCurrency}, clés en majuscules) et le trajet est comparé à la borne de SA
     * devise. Une devise sans borne ne passe jamais ; une map vide ne retient rien. Un trajet au
     * kilo (prix au m³ nul) est exclu : ce filtre ne porte que sur un prix au m³.
     */
    public static Specification<AnnouncementEntity> maxPricePerM3(Map<String, BigDecimal> boundByCurrency) {
        return (root, query, cb) -> {
            if (boundByCurrency.isEmpty()) {
                return cb.disjunction();
            }
            Expression<String> currency = cb.upper(root.get("currency"));
            List<Predicate> perCurrency = new ArrayList<>();
            boundByCurrency.forEach((code, bound) -> perCurrency.add(cb.and(
                    cb.equal(currency, code),
                    cb.lessThanOrEqualTo(root.get("pricePerM3"), bound))));
            return cb.or(perCurrency.toArray(Predicate[]::new));
        };
    }

    /**
     * Arrivée estimée au plus tard le {@code date} : fin de la fourchette annoncée
     * ({@code arrival_date_max}, bateau) si elle existe, sinon {@code arrival_date}. On compare la
     * fin de la fourchette, pas son début : « arrive avant le 15 » ne doit pas promettre un trajet
     * qui peut arriver le 20. Un trajet sans date d'arrivée est exclu (rien ne dit qu'il arrive à temps).
     */
    public static Specification<AnnouncementEntity> arrivalNotAfter(LocalDate date) {
        return (root, query, cb) -> {
            Expression<LocalDate> latest = cb.coalesce(
                    root.<LocalDate>get("arrivalDateMax"), root.<LocalDate>get("arrivalDate"));
            return cb.lessThanOrEqualTo(latest, date);
        };
    }

    /**
     * Filters announcements whose departure date falls on a Saturday (dow=6) or Sunday (dow=0).
     * Uses PostgreSQL date_part('dow', ...) function.
     */
    public static Specification<AnnouncementEntity> weekendOnly() {
        return (root, query, cb) -> {
            Expression<Double> dow = cb.function("date_part", Double.class,
                    cb.literal("dow"), root.get("departureDate"));
            return cb.or(cb.equal(dow, 0.0), cb.equal(dow, 6.0));
        };
    }

    /**
     * Filters announcements to travelers whose averageRating >= minRating.
     * Uses a subquery on users table to avoid cross-package service injection.
     */
    public static Specification<AnnouncementEntity> minRating(BigDecimal minRating) {
        return (root, query, cb) -> {
            Subquery<UUID> sq = query.subquery(UUID.class);
            Root<UserEntity> user = sq.from(UserEntity.class);
            sq.select(user.<UUID>get("id"))
              .where(cb.greaterThanOrEqualTo(user.get("averageRating"), minRating));
            return root.get("travelerId").in(sq);
        };
    }

    /**
     * Filters announcements to GP Pro travelers only.
     * Uses a subquery on users table to avoid cross-package service injection.
     */
    public static Specification<AnnouncementEntity> gpProOnly() {
        return (root, query, cb) -> {
            Subquery<UUID> sq = query.subquery(UUID.class);
            Root<UserEntity> user = sq.from(UserEntity.class);
            sq.select(user.<UUID>get("id"))
              .where(cb.isTrue(user.get("gpPro")));
            return root.get("travelerId").in(sq);
        };
    }

    /**
     * Filtre « escales » (FLUTTER-GD), borne lue par {@link TripStops#searchBound}.
     *
     * <p>Décision produit sur les trajets sans information (tous ceux publiés avant
     * FLUTTER-GE, et tout trajet hors avion) :
     * <ul>
     *   <li>{@code maxStops = 0} (« Direct uniquement ») : exclus. L'expéditeur qui coche
     *       « direct » veut une garantie, un trajet non renseigné ne la donne pas ;</li>
     *   <li>{@code maxStops = 1} (« Max 1 escale ») : inclus, seul le « 2 escales ou plus »
     *       déclaré est écarté ;</li>
     *   <li>aucune borne (« Peu importe ») : pas de filtre, tout est inclus.</li>
     * </ul>
     */
    public static Specification<AnnouncementEntity> maxStops(int maxStops) {
        return (root, query, cb) -> {
            Expression<Short> stops = root.get("stopsCount");
            Short bound = (short) maxStops;
            if (maxStops == 0) {
                return cb.equal(stops, bound);
            }
            return cb.or(cb.isNull(stops), cb.lessThanOrEqualTo(stops, bound));
        };
    }

    /**
     * Filtre « moyens de paiement » (FLUTTER-G0) : garde les trajets qui offrent au moins un
     * des moyens demandés. Pendant SQL exact de {@code AnnouncementPaymentRails#offerable},
     * la règle qui calcule {@code availablePaymentMethods} renvoyé par la recherche :
     * <pre>
     * espèces      = acceptées par le trajet
     * carte        = acceptée ET devise qui l'autorise ET voyageur Stripe Connect actif
     * mobile money = accepté ET devise qui l'autorise ET compte de versement actif dans la devise du trajet
     * </pre>
     * Évalué dans la requête, avant la pagination : la page et {@code totalElements} ne
     * comptent que les trajets retenus. Toute évolution d'{@code offerable} doit être
     * reportée ici ({@code AnnouncementPaymentMethodFilterIntegrationTest} vérifie l'accord).
     */
    public static Specification<AnnouncementEntity> offersAnyPaymentMethod(Collection<PaymentMethod> wanted) {
        return (root, query, cb) -> {
            List<Predicate> any = new ArrayList<>();
            for (PaymentMethod method : wanted) {
                Predicate offered = switch (method) {
                    case CASH -> accepts(root, cb, PaymentMethod.CASH);
                    case STRIPE -> cb.and(
                            accepts(root, cb, PaymentMethod.STRIPE),
                            currencyAllows(root, cb, PaymentMethod.STRIPE),
                            travelerMatches(root, query, cb, "stripeAccountStatus",
                                    StripeAccountStatus.ONBOARDING_COMPLETE));
                    case MOBILE_MONEY -> cb.and(
                            accepts(root, cb, PaymentMethod.MOBILE_MONEY),
                            currencyAllows(root, cb, PaymentMethod.MOBILE_MONEY),
                            travelerReceivesMobileMoneyIn(root, query, cb));
                    default -> null; // moyens retirés : jamais offerts
                };
                if (offered != null) {
                    any.add(offered);
                }
            }
            return any.isEmpty() ? cb.disjunction() : cb.or(any.toArray(Predicate[]::new));
        };
    }

    /** La liste textuelle « {STRIPE,CASH} » (PaymentMethodSetConverter) contient le moyen. */
    private static Predicate accepts(Root<AnnouncementEntity> root, CriteriaBuilder cb, PaymentMethod method) {
        return cb.like(root.get("acceptedPaymentMethods").as(String.class), "%" + method.name() + "%");
    }

    /**
     * La devise du trajet autorise le rail ({@link CurrencyPaymentRails}). Une devise inconnue
     * retombe sur l'EUR ({@link SupportedCurrency#fromCodeOrDefault}) : pour le rail carte,
     * on exclut donc les devises qui l'interdisent plutôt que de lister celles qui l'autorisent.
     */
    private static Predicate currencyAllows(Root<AnnouncementEntity> root, CriteriaBuilder cb, PaymentMethod method) {
        Expression<String> currency = cb.upper(root.get("currency"));
        boolean defaultAllows = CurrencyPaymentRails.allows(SupportedCurrency.EUR, method);
        List<String> codes = Arrays.stream(SupportedCurrency.values())
                .filter(c -> CurrencyPaymentRails.allows(c, method) != defaultAllows)
                .map(c -> c.code().toUpperCase(Locale.ROOT))
                .toList();
        if (codes.isEmpty()) {
            return defaultAllows ? cb.conjunction() : cb.disjunction();
        }
        return defaultAllows ? cb.not(currency.in(codes)) : currency.in(codes);
    }

    private static Predicate travelerMatches(Root<AnnouncementEntity> root,
                                             jakarta.persistence.criteria.CriteriaQuery<?> query,
                                             CriteriaBuilder cb, String attribute, Object value) {
        Subquery<UUID> sq = query.subquery(UUID.class);
        Root<UserEntity> user = sq.from(UserEntity.class);
        sq.select(user.<UUID>get("id")).where(cb.equal(user.get(attribute), value));
        return root.get("travelerId").in(sq);
    }

    /**
     * Pendant SQL de {@code UserEntity#canReceiveMobileMoney(currency du trajet)} : voyageur
     * {@code ACTIVE} dont la liste CSV {@code mobile_money_currencies} (écrite sans espace par
     * {@code MobileMoneyPayoutAccounts#syncSummary}) contient la devise du trajet.
     */
    private static Predicate travelerReceivesMobileMoneyIn(Root<AnnouncementEntity> root,
                                                           jakarta.persistence.criteria.CriteriaQuery<?> query,
                                                           CriteriaBuilder cb) {
        Subquery<UUID> sq = query.subquery(UUID.class);
        Root<UserEntity> user = sq.from(UserEntity.class);
        Expression<String> currencies = cb.concat(cb.concat(",", cb.upper(user.get("mobileMoneyCurrencies"))), ",");
        Expression<String> tripCurrency = cb.concat(cb.concat("%,", cb.upper(root.get("currency"))), ",%");
        sq.select(user.<UUID>get("id")).where(
                cb.equal(user.get("mobileMoneyStatus"), MobileMoneyPayoutStatus.ACTIVE),
                cb.like(currencies, tripCurrency));
        return root.get("travelerId").in(sq);
    }

    /**
     * Trajets dont le mode convient à la recherche. Même règle que {@link TransportMode#accepts} :
     * voiture et bus sont interchangeables (« Route »), les autres modes exigent l'égalité stricte.
     */
    public static Specification<AnnouncementEntity> hasTransportMode(TransportMode mode) {
        List<TransportMode> accepted = TransportMode.acceptedBy(mode);
        return (root, query, cb) -> accepted.size() == 1
                ? cb.equal(root.get("transportMode"), accepted.get(0))
                : root.get("transportMode").in(accepted);
    }

    /**
     * Trajets qui acceptent des colis d'au moins la taille {@code min} (S &lt; M &lt; L &lt; XL).
     * Strict : un trajet sans taille maximale renseignée (avion, trajet publié avant les tailles)
     * n'y apparaît pas, on ne sait pas s'il prend le colis.
     */
    public static Specification<AnnouncementEntity> minItemSize(ItemSize min) {
        List<ItemSize> accepted = Arrays.stream(ItemSize.values())
                .filter(size -> size.ordinal() >= min.ordinal())
                .toList();
        return (root, query, cb) -> root.get("maxItemSize").in(accepted);
    }

    /**
     * « Passe par » : les trajets des voyages qui s'arrêtent dans {@code city}, soit une étape
     * publiée qui en part ou y arrive (statuts de {@link AnnouncementStatus#SEARCHABLE} ; brouillon,
     * annulée ou retirée ne comptent pas ; comparaison insensible à la casse). Un trajet hors voyage
     * ({@code tripGroupId} nul) n'est retenu que s'il part de la ville ou y arrive lui-même.
     * Départ et arrivée de la recherche restent appliqués séparément, à l'étape.
     */
    public static Specification<AnnouncementEntity> voyageStopsAt(String city) {
        String wanted = city.strip().toLowerCase(Locale.ROOT);
        return (root, query, cb) -> {
            Subquery<UUID> legs = query.subquery(UUID.class);
            Root<AnnouncementEntity> leg = legs.from(AnnouncementEntity.class);
            legs.select(leg.<UUID>get("tripGroupId")).where(
                    cb.isNotNull(leg.get("tripGroupId")),
                    leg.get("status").in(AnnouncementStatus.SEARCHABLE),
                    cb.isFalse(leg.get("hidden")),
                    cb.or(cb.equal(cb.lower(leg.get("departureCity")), wanted),
                            cb.equal(cb.lower(leg.get("arrivalCity")), wanted)));
            return cb.or(
                    cb.equal(cb.lower(root.get("departureCity")), wanted),
                    cb.equal(cb.lower(root.get("arrivalCity")), wanted),
                    root.get("tripGroupId").in(legs));
        };
    }

    /**
     * Filters to travelers who have completed KYC verification.
     * Uses a subquery on users table.
     */
    public static Specification<AnnouncementEntity> kycVerifiedOnly() {
        return (root, query, cb) -> {
            Subquery<UUID> sq = query.subquery(UUID.class);
            Root<UserEntity> user = sq.from(UserEntity.class);
            sq.select(user.<UUID>get("id"))
              .where(cb.equal(user.get("kycStatus"), KycStatus.VERIFIED));
            return root.get("travelerId").in(sq);
        };
    }

    /**
     * Filters announcements that accept a specific content type in their acceptedContentTypes list.
     */
    public static Specification<AnnouncementEntity> hasAcceptedContentType(String contentType) {
        return (root, query, cb) -> cb.isMember(contentType, root.get("acceptedContentTypes"));
    }

    /**
     * Trajet ouvert tel que le montre la recherche de trajets : réservable ({@code ACTIVE}), visible du public
     * ({@link #publicOrOpenSurplus()}), date limite de remise non passée ({@link #handoverDeadlineNotPassed}),
     * départ aujourd'hui ou plus tard. Un brouillon, un trajet caché, complet, annulé, terminé ou déjà parti n'y
     * entre jamais. Sert à la recherche de voyageurs par leur nom ; son pendant SQL est
     * {@code TravelerSearchReadModel.OPEN_TRIP}, à faire évoluer ensemble.
     */
    public static Specification<AnnouncementEntity> openInSearch(LocalDate today, LocalDateTime nowUtc) {
        return hasStatus(AnnouncementStatus.ACTIVE)
                .and(publicOrOpenSurplus())
                .and(handoverDeadlineNotPassed(nowUtc))
                .and(departureDateFrom(today));
    }

    /**
     * Trajets au kilo qui ont encore de la place : kilos restants strictement positifs, ou kilo libre
     * ({@link CapacityUnit#KG_FREE}, capacité non bornée, même règle que {@link #minAvailableKg}).
     */
    public static Specification<AnnouncementEntity> hasKgLeft() {
        return (root, query, cb) -> cb.or(
                cb.equal(root.get("capacityUnit"), CapacityUnit.KG_FREE),
                cb.greaterThan(root.get("availableKg"), BigDecimal.ZERO));
    }

    /** Trajets dont le voyageur a dit « Je reçois des achats en ligne ». */
    public static Specification<AnnouncementEntity> receivesShopping() {
        return (root, query, cb) -> cb.isTrue(root.get("shoppingEnabled"));
    }

    /** Trajets sans magasin de départ ({@code departure_store_id} nul) : remise ailleurs qu'en magasin de société. */
    public static Specification<AnnouncementEntity> withoutDepartureStore() {
        return (root, query, cb) -> cb.isNull(root.get("departureStoreId"));
    }

    /** Trajets sans magasin d'arrivée ({@code arrival_store_id} nul) : livraison ailleurs qu'en magasin de société. */
    public static Specification<AnnouncementEntity> withoutArrivalStore() {
        return (root, query, cb) -> cb.isNull(root.get("arrivalStoreId"));
    }

    /**
     * Trajets où cet expéditeur n'a aucune demande dans ces statuts (demande vivante : une nouvelle y serait refusée
     * en 409 {@code already-bid}). {@code senderId} nul : aucun filtre. Les demandes supprimées en douceur ne comptent
     * pas ({@code @Where} de {@link BidEntity}).
     */
    public static Specification<AnnouncementEntity> noBidFrom(UUID senderId, Collection<BidStatus> statuses) {
        return (root, query, cb) -> {
            if (senderId == null) return cb.conjunction();
            Subquery<UUID> bids = query.subquery(UUID.class);
            Root<BidEntity> bid = bids.from(BidEntity.class);
            bids.select(bid.<UUID>get("announcementId")).where(
                    cb.equal(bid.get("senderId"), senderId),
                    bid.get("status").in(statuses));
            return cb.not(root.get("id").in(bids));
        };
    }

    /**
     * Trajets où cet expéditeur n'a aucune demande dans ce statut ET payée par ce moyen. Sert à écarter une demande
     * {@code AWAITING_PAYMENT} mobile money (déjà acceptée, refusée en 409 {@code already-bid}), sans écarter une
     * demande carte impayée, que la nouvelle demande abandonne et remplace. {@code senderId} nul : aucun filtre.
     */
    public static Specification<AnnouncementEntity> noBidFrom(UUID senderId, BidStatus status,
                                                              PaymentMethod paymentMethod) {
        return (root, query, cb) -> {
            if (senderId == null) return cb.conjunction();
            Subquery<UUID> bids = query.subquery(UUID.class);
            Root<BidEntity> bid = bids.from(BidEntity.class);
            bids.select(bid.<UUID>get("announcementId")).where(
                    cb.equal(bid.get("senderId"), senderId),
                    cb.equal(bid.get("status"), status),
                    cb.equal(bid.get("paymentMethod"), paymentMethod));
            return cb.not(root.get("id").in(bids));
        };
    }

    /**
     * Trajets où cet expéditeur n'a aucune commande en ligne ACCORDÉE en attente de paiement ({@code AWAITING_PAYMENT},
     * {@code parcel_kind = SHOPPING}, prix d'accord posé) : une nouvelle proposition y répond 409
     * {@code shopping-agreement-pending} ({@code BidService.isAgreedShoppingBid}, même prédicat). {@code senderId} nul :
     * aucun filtre.
     */
    public static Specification<AnnouncementEntity> noAgreedShoppingBidFrom(UUID senderId) {
        return (root, query, cb) -> {
            if (senderId == null) return cb.conjunction();
            Subquery<UUID> bids = query.subquery(UUID.class);
            Root<BidEntity> bid = bids.from(BidEntity.class);
            bids.select(bid.<UUID>get("announcementId")).where(
                    cb.equal(bid.get("senderId"), senderId),
                    cb.equal(bid.get("status"), BidStatus.AWAITING_PAYMENT),
                    cb.equal(bid.get("parcelKind"), ParcelKind.SHOPPING),
                    cb.isNotNull(bid.get("negotiatedGrossEur")));
            return cb.not(root.get("id").in(bids));
        };
    }

    /** Trajets publiés par un autre que ce voyageur ; {@code travelerId} nul : aucun filtre. */
    public static Specification<AnnouncementEntity> notTraveledBy(UUID travelerId) {
        return (root, query, cb) -> travelerId == null
                ? cb.conjunction()
                : cb.notEqual(root.get("travelerId"), travelerId);
    }

    /** Trajets de ces voyageurs ; une collection vide ne matche rien. */
    public static Specification<AnnouncementEntity> travelerIdIn(Collection<UUID> travelerIds) {
        return (root, query, cb) -> {
            if (travelerIds == null || travelerIds.isEmpty()) return cb.disjunction();
            return root.get("travelerId").in(travelerIds);
        };
    }

    public static Specification<AnnouncementEntity> idIn(Collection<UUID> ids) {
        return (root, query, cb) -> {
            if (ids == null || ids.isEmpty()) return cb.disjunction(); // always false → 0 rows
            return root.get("id").in(ids);
        };
    }

    public static Specification<AnnouncementEntity> hasPickupCoordinates() {
        return (root, query, cb) -> cb.and(
            cb.isNotNull(root.get("pickupLat")),
            cb.isNotNull(root.get("pickupLng"))
        );
    }

    /**
     * Excludes "dedicated trips" — trips tied to a specific package_request via
     * /negotiations/{id}/create-dedicated-trip. These must never appear in the
     * public search; they're visible only to the negotiating sender.
     */
    public static Specification<AnnouncementEntity> publicOnly() {
        return (root, query, cb) -> cb.isNull(root.get("linkedPackageRequestId"));
    }

    /**
     * Public search visibility: regular public trips PLUS dedicated trips that
     * have opened their surplus capacity to the public (surplusPublished &&
     * availableKg > 0). Dedicated trips without an open surplus stay hidden.
     *
     * <p>Un trajet caché ({@code hidden}) n'y entre jamais. Pendant SQL EXACT de {@link AnnouncementEntity#isPubliclyVisible()} (utilisé
     * en mémoire par les alertes corridor et la page publique) : toute modification
     * de l'un doit être reportée dans l'autre ({@code AnnouncementSurplusSpecificationTest}
     * vérifie l'accord des deux).
     */
    public static Specification<AnnouncementEntity> publicOrOpenSurplus() {
        return (root, query, cb) -> cb.and(
            cb.isFalse(root.get("hidden")),
            cb.or(
                cb.isNull(root.get("linkedPackageRequestId")),
                cb.and(
                    cb.isTrue(root.get("surplusPublished")),
                    cb.greaterThan(root.get("availableKg"), BigDecimal.ZERO)
                )
            )
        );
    }

    /**
     * Excludes announcements whose traveler is in a block relation (either direction)
     * with the viewer (the searching user). Confidentialité v2.
     * Uses two subqueries on user_blocks to avoid cross-package service injection.
     * When {@code viewerId} is null (unauthenticated context), no filter is applied.
     */
    public static Specification<AnnouncementEntity> notBlockedBy(UUID viewerId) {
        return (root, query, cb) -> {
            if (viewerId == null) return cb.conjunction();

            // Travelers that the viewer has blocked.
            Subquery<UUID> blocked = query.subquery(UUID.class);
            Root<UserBlockEntity> b1 = blocked.from(UserBlockEntity.class);
            blocked.select(b1.<UUID>get("blockedId"))
                   .where(cb.equal(b1.get("blockerId"), viewerId));

            // Travelers that have blocked the viewer.
            Subquery<UUID> blockers = query.subquery(UUID.class);
            Root<UserBlockEntity> b2 = blockers.from(UserBlockEntity.class);
            blockers.select(b2.<UUID>get("blockerId"))
                    .where(cb.equal(b2.get("blockedId"), viewerId));

            return cb.and(
                    cb.not(root.get("travelerId").in(blocked)),
                    cb.not(root.get("travelerId").in(blockers)));
        };
    }
}

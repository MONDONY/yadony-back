package com.yadony.api.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementPriceGridItemEntity;
import com.yadony.api.matching.AnnouncementPriceGridItemRepository;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.CapacityUnit;
import com.yadony.api.matching.PricingMode;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.TripDelayEntity;
import com.yadony.api.matching.TripDelayReason;
import com.yadony.api.matching.TripDelayRepository;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.requests.entity.PackageRequestEntity;
import com.yadony.api.requests.entity.PackageRequestStatus;
import com.yadony.api.requests.entity.ParcelSize;
import com.yadony.api.requests.repository.PackageRequestRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Verrou de non-fuite : un invite ne doit jamais recevoir de donnee reservee.
 *
 * <p>Depuis l'ouverture des endpoints authentifies aux sessions Firebase anonymes, un
 * visiteur recoit exactement les memes DTO qu'un inscrit sur quatre surfaces : recherche
 * de trajets, detail d'un trajet, recherche de colis, detail d'un colis. Ce test verrouille
 * ce qui sort par ces quatre portes.
 *
 * <h2>Trois filets, et pourquoi il en faut trois</h2>
 *
 * <ol>
 *   <li><b>Liste blanche de cles</b> ({@code CLES_AUTORISEES}) : toute cle JSON, a n'importe
 *       quelle profondeur, doit y figurer. C'est le seul filet qui attrape un <em>elargissement
 *       futur</em> d'un DTO : une liste de noms interdits, par construction, ne connait pas le
 *       nom qui n'existe pas encore.</li>
 *   <li><b>Liste noire de noms</b> ({@code CHAMPS_INTERDITS}) : des noms de champ <em>reels</em>
 *       du depot, verifies absents de ces quatre charges. Redondant avec la liste blanche pour
 *       les cles de premier niveau, mais il nomme explicitement ce qui ne doit jamais passer,
 *       et fait echouer le test avec le bon message.</li>
 *   <li><b>Valeurs sentinelles</b> ({@code VALEURS_SENTINELLES}) : des donnees reservees
 *       reellement ecrites en base par ce test. Une fuite sous un nom de cle inattendu, ou
 *       recopiee dans un champ texte libre, se voit ici et nulle part ailleurs.</li>
 * </ol>
 *
 * <h2>Pourquoi les fixtures ne sont pas negociables</h2>
 *
 * <p>Un test qui interroge une base vide est decoratif : la recherche rend zero resultat, aucun
 * champ ne peut apparaitre, et le test est vert sans avoir rien verifie. Chaque cas commence
 * donc par asserter que la reponse porte au moins un element.
 *
 * <h2>Pourquoi {@code authentication(...)} et pas {@code @WithMockUser}</h2>
 *
 * <p>Meme raison que {@link GuestAuthorizationIT} : le filtre reel pose le UID Firebase (une
 * {@code String}) comme principal et les controleurs font {@code (String) auth.getPrincipal()}.
 * {@code @WithMockUser} poserait un {@code UserDetails} et produirait un 500 sans rapport avec
 * la securite. Cucumber est exclu pour la meme raison qu'ailleurs : son harnais surcharge le
 * filtre d'authentification et n'exerce jamais la vraie branche invite.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DisplayName("Non-fuite de donnees vers les invites")
class GuestDataExposureIT {

    // ── Donnees reservees reellement ecrites en base ──────────────────────────
    // Aucune de ces valeurs ne doit ressortir dans une reponse servie a un invite.

    /** Colonne {@code package_requests.recipient_phone}. */
    private static final String TEL_DESTINATAIRE = "+33612345678";
    /** Colonne {@code package_requests.recipient_name}. */
    private static final String NOM_DESTINATAIRE = "Fatou Sentinelle";
    /** Colonne {@code package_requests.recipient_city}. */
    private static final String VILLE_DESTINATAIRE = "Pikine-Sentinelle";
    /** Colonne {@code package_requests.pickup_address_label} : adresse exacte, post-acceptation. */
    private static final String ADRESSE_RETRAIT_EXACTE = "12 rue Sentinelle Batiment C, 75010 Paris";
    /** Colonne {@code package_requests.delivery_address_label} : adresse exacte, post-acceptation. */
    private static final String ADRESSE_LIVRAISON_EXACTE = "Villa 4231 Sentinelle, Sacre-Coeur 3, Dakar";
    /** Colonne {@code package_requests.disclaimer_signed_ip}. */
    private static final String IP_SIGNATURE = "203.0.113.42";
    /** Colonne {@code package_requests.promo_code} : code a usages comptes, reserve au proprietaire. */
    private static final String CODE_PROMO = "SENTINELLE10";
    /** Colonne {@code users.stripe_account_id} du voyageur. */
    private static final String COMPTE_STRIPE = "acct_sentinelle123";
    /** Colonne {@code announcements.arrival_instructions} : point de rendez-vous physique. */
    private static final String INSTRUCTIONS_ARRIVEE = "Sonner interphone 42B, code portail Sentinelle1974";

    /** Net voyageur au kilo du trajet seede. Masque pour un invite, servi a un inscrit. */
    private static final BigDecimal NET_PAR_KG = new BigDecimal("8.00");
    private static final BigDecimal NET_PAR_M3 = new BigDecimal("600.00");
    /** Net voyageur de l'unique ligne de grille du trajet seede. Meme regle. */
    private static final BigDecimal NET_LIGNE_GRILLE = new BigDecimal("45.00");
    /** Budget net de la demande seedee. Servi a TOUS, invites compris (decision A16). */
    private static final BigDecimal NET_COLIS = new BigDecimal("40.00");

    /** Numéro d'immatriculation du voyageur seedé (professionnel) : réservé aux utilisateurs avec compte. */
    private static final String NUMERO_ENTREPRISE = "SENTINELLE-123456";
    private static final String RAISON_SOCIALE = "Acme Express";

    /**
     * Colonne {@code package_requests.parcel_value_amount} : valeur estimée du colis seedé, au-delà de 500 €
     * et signée. Réservée aux comptes inscrits (ruling 8, {@code GuestSession.parcelValueOrNull}).
     */
    private static final BigDecimal VALEUR_COLIS = new BigDecimal("987654.32");

    private static final List<String> VALEURS_SENTINELLES = List.of(
            TEL_DESTINATAIRE, NOM_DESTINATAIRE, VILLE_DESTINATAIRE,
            ADRESSE_RETRAIT_EXACTE, ADRESSE_LIVRAISON_EXACTE,
            IP_SIGNATURE, CODE_PROMO, COMPTE_STRIPE, INSTRUCTIONS_ARRIVEE, NUMERO_ENTREPRISE,
            VALEUR_COLIS.toPlainString());

    /**
     * Noms de champ REELS du depot, tous absents des quatre charges auditees.
     *
     * <p>Aucun n'est invente : un nom invente ne protege de rien. Chacun existe ailleurs dans
     * le code (DTO de bid, de negociation, de paiement, entites), et c'est precisement pour ca
     * qu'il est ici : le jour ou quelqu'un elargit un DTO de recherche en recopiant un champ
     * depuis l'un de ces voisins, ce test tombe.
     *
     * <p>{@code promoCode} y figure a un titre particulier : il FUYAIT reellement sur
     * {@code GET /package-requests/{id}} avant cette tache. Voir
     * {@code PackageRequestService.toResponse(..., boolean isOwner)}.
     *
     * <p>{@code arrivalInstructions} y figure aussi a un titre particulier : c'est un champ
     * LEGITIME de {@code AnnouncementDetailResponse}, mais masque pour qui n'est ni le voyageur
     * proprietaire ni un expediteur engage sur le trajet. Comme la serialisation est en
     * {@code NON_NULL}, la cle disparait quand la valeur est masquee : sa presence signifierait
     * que le masquage a saute.
     *
     * <p>Meme statut pour les TROIS vecteurs du net voyageur, ajoutes par la decision produit du
     * 2026-08-22 : {@code pricePerKg}, {@code unitPriceNet} et {@code convertedPricePerKg}. Ils
     * sont legitimes pour un inscrit et masques pour un invite. Le troisieme est le piege : ce
     * n'est pas un derive du brut mais le net lui-meme dans une autre devise, identique au net
     * quand le lecteur lit dans la devise de l'annonce. Masquer les deux premiers sans lui
     * laissait la fuite ouverte. Voir {@code GuestSession.travelerNetOrNull}.
     */
    private static final List<String> CHAMPS_INTERDITS = List.of(
            // Identite et contact
            "phoneNumber", "recipientPhone", "recipientName", "recipientCity", "email",
            // Adresses exactes et traces
            "pickupAddressLabel", "deliveryAddressLabel", "arrivalInstructions", "disclaimerSignedIp",
            // Adresse precise (rue + coordonnees a 4 decimales) de depot et de remise d'un TRAJET :
            // masquee pour un invite, comme pour la page publique qui ne montre que ville et pays.
            // Les cles filles label/lat/lng ne figurent plus dans les cles autorisees non plus.
            "pickupAddress", "deliveryAddress",
            // Argent et secrets de paiement
            "stripeAccountId", "paymentIntentId", "paymentIntentClientSecret", "clientSecret",
            "totalNetEur", "netEur", "commissionRate",
            // Part nette au volume d'un devis au m³ (BidQuoteResponse, bateau) : un net voyageur comme netEur.
            "volumeNetEur",
            // Net voyageur : ce que touche le transporteur. Le brut (*Display) reste servi.
            "pricePerKg", "unitPriceNet", "convertedPricePerKg",
            // Numero et pays d'immatriculation du voyageur professionnel : visibles des seuls
            // utilisateurs avec compte (statut et raison sociale restent servis aux invites).
            "businessRegistrationNumber", "businessCountry",
            // Reserve au proprietaire
            "promoCode",
            // Regle de versement d'un colis accepte (BidResponse, V383) : moment ou l'argent part vers le
            // transporteur. Servie aux seules parties du colis, jamais sur une surface invite.
            "payoutTrigger",
            // Heure du depot du colis chez le transporteur (BidResponse, etape DEPART) : servie aux seules
            // parties du colis, jamais sur une surface invite.
            "depositedAt");

    /**
     * Toute cle JSON servie a un invite, a n'importe quelle profondeur.
     *
     * <p>Construite en lisant les enregistrements reellement serialises par les quatre
     * endpoints, pas devinee. Le test compare en <em>inclusion</em> et non en egalite : la
     * serialisation est en {@code NON_NULL}, une cle nulle disparait de la charge sans que ce
     * soit une anomalie.
     *
     * <p><b>Que faire quand ce test echoue sur une cle inconnue :</b> ne pas ajouter la cle par
     * reflexe. Se demander d'abord si un visiteur non inscrit a une raison de recevoir cette
     * donnee. Si oui, l'ajouter ici avec le motif ; si non, la rendre conditionnelle au role
     * dans le mapper.
     */
    private static final Set<String> CLES_AUTORISEES = new LinkedHashSet<>(List.of(
            // ── Enveloppes de pagination ──────────────────────────────────────
            // PageResponse (/announcements)
            "content", "page", "size", "totalElements", "totalPages", "last",
            // Page<T> serialise directement (/package-requests)
            "pageable", "number", "numberOfElements", "first", "empty", "sort",
            "pageNumber", "pageSize", "offset", "paged", "unpaged", "sorted", "unsorted",

            // ── AnnouncementSearchResponse + AnnouncementDetailResponse ───────
            "id", "travelerId", "departureCity", "arrivalCity", "departureDate",
            "departureTime", "arrivalTime", "arrivalDate",
            "availableKg", "totalKg",
            // Seul le BRUT est servi a un invite : c'est ce que paierait l'expediteur, donc la
            // seule information qui lui soit utile. Les trois vecteurs du net (pricePerKg,
            // unitPriceNet, convertedPricePerKg) sont en liste NOIRE ci-dessus.
            // convertedCurrency reste : c'est la devise du lecteur, pas un montant.
            // pricePerKgDisplayConverted (decision A16) est le BRUT dans la devise du lecteur :
            // il rend a l'invite la conversion que le masquage du net lui avait retiree, sans
            // rien reveler de plus que pricePerKgDisplay dont il n'est qu'une autre unite.
            "pricePerKgDisplay", "convertedCurrency", "pricePerKgDisplayConverted",
            "transportMode", "status", "bidsCount", "confirmedParcelCount", "traveler",
            // Taille max (S a XL) et poids max par colis fixes par le voyageur (route, lot 2) :
            // limites du trajet que l'expediteur doit connaitre avant de decider, invite compris,
            // au meme titre que availableKg et acceptedContentTypes. Ni identite ni montant.
            "maxItemSize", "maxParcelWeightKg",
            // Bateau (lot 3) : fin de la fourchette d'arrivée estimée, volume proposé et restant, prix au
            // m³ BRUT (pricePerM3Display) : limites et prix du trajet, comme leurs équivalents au kilo.
            // pricePerM3 est le NET au m³ : champ ajouté donc toujours sérialisé, il vaut null pour un
            // invité (même masquage que pricePerKg, GuestSession.travelerNetOrNull). La clé est servie,
            // jamais la valeur : vérifié par unInviteNeRecoitJamaisLeNetAuM3.
            "arrivalDateMax", "volumeCapacityM3", "availableVolumeM3", "pricePerM3Display", "pricePerM3",
            // Dernier retard annoncé (motif, dates, message libre du voyageur) : champ ajouté donc toujours
            // sérialisé, mais à null pour tout lecteur autre que le voyageur propriétaire, invité compris
            // (vérifié par unInviteNeRecoitJamaisLeRetardAnnonce). Les clés internes du retard (reason,
            // announcedAt, message) ne sortent donc jamais vers un invité et ne sont pas listées ici.
            "latestTripDelay",
            // Trajet caché par son voyageur : simple booléen d'état du trajet (jamais de donnée
            // personnelle) ; un trajet caché reste lisible par identifiant, l'app s'en sert pour
            // proposer « Réafficher » au seul propriétaire.
            "hidden",
            "description", "acceptedContentTypes", "refusedTypes", "acceptedPaymentMethods",
            "capacityUnit", "cashAccepted", "createdAt", "updatedAt", "pricingMode",
            "priceGridItems", "reservedKg", "surplusEligible", "surplusPublished",
            "handoverDeadline", "isFavorite", "urgent", "currency", "negotiable",
            "availablePaymentMethods",
            // likeCount : compteur de j'aime servi par la recherche (l'app ne l'affiche qu'après un
            // j'aime, ou au voyageur sur son propre trajet) ; aucune identité. likedByMe : toujours faux pour un invité (aucun j'aime sans
            // compte), champ du contrat de la carte.
            "likeCount", "likedByMe",
            // Fuseau IANA de la ville de départ (PROD-1R) : déduit de la ville, déjà publique ;
            // sert seulement à afficher la date limite à l'heure locale du départ.
            "departureTimezone",
            // Réseaux mobile money acceptés par le voyageur (code opérateur, libellé, marque, pays) :
            // ce que l'expéditeur doit savoir pour choisir de payer, jamais un numéro ni un compte.
            "acceptedMobileMoneyNetworks", "code", "brand", "country",
            // Plus d'AddressDto pour un invite : pickupAddress/deliveryAddress sont en liste noire, lat et lng
            // ne sont plus servis. « label » reste : libelle d'un reseau mobile money accepte.
            "label",
            // TravelerProfileDto
            // identityVerified : PublicTravelerCard de la recherche publique (/public/announcements),
            // booléen dérivé de kycVerified déjà servi ci-dessous ; ni identité ni document.
            "identityVerified",
            "displayName", "averageRating", "totalTrips", "kiloPro", "gpPro", "isProAccount",
            "kycVerified", "avatarUrl", "acceptsUnverified",
            // Statut legal declare et raison sociale : l'expediteur doit les voir avant de
            // decider, invite compris. Le numero et le pays d'immatriculation, eux, sont masques.
            "travelerStatus", "businessName",
            // AnnouncementPriceGridItemResponse : seul le brut survit, comme pour pricePerKg.
            "unitPriceDisplay",

            // ── PackageRequestSearchResponse + PackageRequestResponse ─────────
            "senderId", "departureLat", "departureLng", "arrivalLat", "arrivalLng",
            "desiredDate", "dateToleranceDays", "weightKg", "parcelSize", "contentCategory",
            // Taille declaree du colis (S a XL, facultative) : meme nature que parcelSize et
            // weightKg, que le transporteur doit voir pour decider de la prendre. Aucune donnee
            // personnelle.
            "itemSize",
            // Dimensions (cm) et volume (m3) du colis, demande bateau (lot 3) : meme nature que weightKg
            // et itemSize, que le transporteur doit voir pour decider de la prendre. Aucune donnee
            // personnelle ; le volume est calcule par le serveur.
            "lengthCm", "widthCm", "heightCm", "volumeM3",
            // Valeur estimee du colis, sa devise et la pastille « > 500 € » : reservees aux comptes inscrits
            // (ruling 8, GuestSession.parcelValueOrNull). Champs ajoutes donc toujours serialises, mais a null et
            // false pour un invite, comme pricePerM3 : la cle est servie, jamais la valeur (verifie par
            // assertValeurDuColisMasquee et unInviteNeRecoitJamaisLaValeurDuColis). L'heure de signature
            // douane n'est jamais servie.
            "parcelValue", "parcelValueCurrency", "highValueParcel",
            // targetPriceEur est bien un net, mais AUCUN des deux motifs qui ont fait masquer le
            // net d'un trajet ne s'y applique, verification faite : la recherche de colis ne sert
            // aucun brut a cote (il n'y a donc pas de couple a lire, et le masquer priverait le
            // visiteur du seul prix affichable), et le brut du detail vient de
            // commissionProperties.rate(), le taux GLOBAL, jamais d'un override voyageur prive.
            // S'y ajoute que le lecteur vise de cette surface est le transporteur : ce net est ce
            // que lui-meme percevrait, pas la remuneration d'un tiers. Signale au rapport.
            "targetPriceEur", "grossPriceEur", "photoUrl",
            // Quartier, pas adresse : c'est la granularite volontairement grossiere servie
            // avant accord.
            "pickupNeighborhood", "deliveryNeighborhood",
            "sender", "totalRatings",
            // Le compteur d'incidents de l'expéditeur n'est plus servi (ni à l'invité ni aux connectés).
            "photos", "objectKey", "url",
            "matchScore", "matchedTripId", "matchedTripDepartureDate",
            // Portee au lecteur : null pour un invite, qui n'a aucun fil.
            "viewerThreadId", "viewerThreadStatus",
            // Booleen de moderation : toujours faux pour un invite, une demande retiree n'etant
            // servie qu'a son expediteur (404 pour tout autre lecteur).
            "moderationRemoved"));

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private AnnouncementRepository announcementRepository;
    @Autowired private TripDelayRepository tripDelayRepository;
    @Autowired private AnnouncementPriceGridItemRepository gridItemRepository;
    @Autowired private PackageRequestRepository packageRequestRepository;

    private UUID trajetId;
    private UUID colisId;

    /**
     * Une session anonyme telle que la pose {@code FirebaseTokenFilter} : le UID en principal,
     * la seule autorite {@code ROLE_GUEST}, et aucune ligne {@code users} en base.
     *
     * <p>Le UID varie d'un cas a l'autre parce que {@code searchAnnouncements} est
     * {@code @Cacheable} sur une cle qui inclut le UID du lecteur : un UID partage ferait
     * resservir a un cas le resultat calcule pour le precedent, avant que ce cas n'ait seede
     * ses propres donnees.
     */
    private static UsernamePasswordAuthenticationToken invite(String suffixe) {
        return new UsernamePasswordAuthenticationToken(
                "uid-invite-exposition-" + suffixe, null,
                List.of(new SimpleGrantedAuthority("ROLE_GUEST")));
    }

    @BeforeEach
    void seed() {
        // Ordre impose par les dependances : les demandes et trajets referencent users(id).
        tripDelayRepository.deleteAll();
        packageRequestRepository.deleteAll();
        gridItemRepository.deleteAll();
        announcementRepository.deleteAll();
        userRepository.deleteAll();

        UserEntity voyageur = new UserEntity();
        voyageur.setFirebaseUid("uid-voyageur-exposition");
        voyageur.setFirstName("Moussa");
        voyageur.setLastName("Diallo");
        voyageur.setStatus(UserStatus.ACTIVE);
        voyageur.setKycStatus(KycStatus.VERIFIED);
        voyageur.setRoles(new java.util.HashSet<>(List.of(Role.TRAVELER)));
        voyageur.setStripeAccountId(COMPTE_STRIPE);
        voyageur.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.PROFESSIONAL);
        voyageur.setBusinessName(RAISON_SOCIALE);
        voyageur.setBusinessRegistrationNumber(NUMERO_ENTREPRISE);
        voyageur.setBusinessCountry("FR");
        voyageur = userRepository.save(voyageur);

        UserEntity expediteur = new UserEntity();
        expediteur.setFirebaseUid("uid-expediteur-exposition");
        expediteur.setFirstName("Awa");
        expediteur.setLastName("Ndiaye");
        expediteur.setStatus(UserStatus.ACTIVE);
        expediteur.setKycStatus(KycStatus.VERIFIED);
        expediteur.setRoles(new java.util.HashSet<>(List.of(Role.SENDER)));
        expediteur = userRepository.save(expediteur);

        AnnouncementEntity trajet = new AnnouncementEntity();
        trajet.setTravelerId(voyageur.getId());
        trajet.setDepartureCity("Paris");
        trajet.setArrivalCity("Dakar");
        trajet.setDepartureDate(LocalDate.now().plusDays(12));
        trajet.setDepartureTime(LocalTime.of(10, 30));
        trajet.setArrivalTime(LocalTime.of(15, 45));
        trajet.setTransportMode(TransportMode.PLANE);
        trajet.setPickupAddressLabel("Gare du Nord, Paris");
        trajet.setPickupLat(new BigDecimal("48.880756"));
        trajet.setPickupLng(new BigDecimal("2.354987"));
        trajet.setDeliveryAddressLabel("Aeroport Blaise Diagne, Dakar");
        trajet.setDeliveryLat(new BigDecimal("14.740000"));
        trajet.setDeliveryLng(new BigDecimal("-17.490000"));
        trajet.setAvailableKg(new BigDecimal("18.00"));
        trajet.setTotalKg(new BigDecimal("23.00"));
        trajet.setPricePerKg(NET_PAR_KG);
        trajet.setCurrency("EUR");
        trajet.setTimezone("Europe/Paris");
        trajet.setStatus(AnnouncementStatus.ACTIVE);
        trajet.setDescription("Vol direct, bagage en soute disponible.");
        trajet.setCapacityUnit(CapacityUnit.KG_EXACT);
        // MIXED : c'est le seul mode qui remplit priceGridItems, donc le seul qui expose
        // unitPriceNet. Sans lui, l'audit de ce couple de champs ne serait jamais exerce.
        trajet.setPricingMode(PricingMode.MIXED);
        trajet.setNegotiable(true);
        trajet.setHandoverDeadline(LocalDateTime.now().plusDays(10));
        trajet.setAcceptedContentTypes(List.of("vetements", "documents"));
        trajet.setRefusedTypes(List.of("liquides"));
        trajet.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
        // Point de rendez-vous physique : reserve aux parties du trajet.
        trajet.setArrivalInstructions(INSTRUCTIONS_ARRIVEE);
        trajet = announcementRepository.save(trajet);
        trajetId = trajet.getId();

        AnnouncementPriceGridItemEntity ligne = new AnnouncementPriceGridItemEntity();
        ligne.setAnnouncementId(trajet.getId());
        ligne.setLabel("Valise cabine");
        ligne.setUnitPriceNet(NET_LIGNE_GRILLE);
        ligne.setPosition(0);
        gridItemRepository.save(ligne);

        PackageRequestEntity colis = new PackageRequestEntity();
        colis.setSenderId(expediteur.getId());
        colis.setDepartureCity("Paris");
        colis.setArrivalCity("Dakar");
        colis.setDesiredDate(LocalDate.now().plusDays(14));
        colis.setDateToleranceDays((short) 3);
        colis.setWeightKg(new BigDecimal("4.50"));
        colis.setParcelSize(ParcelSize.SMALL);
        colis.setTransportMode(TransportMode.PLANE);
        colis.setContentCategory("vetements");
        colis.setDescription("Deux pulls et une paire de chaussures.");
        colis.setTargetPriceEur(NET_COLIS);
        colis.setPickupNeighborhood("10e arrondissement");
        colis.setDeliveryNeighborhood("Sacre-Coeur");
        colis.setStatus(PackageRequestStatus.OPEN);
        colis.setCurrency("EUR");
        colis.setNegotiable(true);
        colis.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
        // Donnees reservees : le code promo appartient a l'expediteur, les adresses exactes
        // et le destinataire ne se revelent qu'apres accord, l'IP est une trace de conformite.
        colis.setPromoCode(CODE_PROMO);
        colis.setPickupAddressLabel(ADRESSE_RETRAIT_EXACTE);
        colis.setPickupLat(new BigDecimal("48.874500"));
        colis.setPickupLng(new BigDecimal("2.357800"));
        colis.setDeliveryAddressLabel(ADRESSE_LIVRAISON_EXACTE);
        colis.setDeliveryLat(new BigDecimal("14.712000"));
        colis.setDeliveryLng(new BigDecimal("-17.463000"));
        colis.setRecipientName(NOM_DESTINATAIRE);
        colis.setRecipientPhone(TEL_DESTINATAIRE);
        colis.setRecipientCity(VILLE_DESTINATAIRE);
        colis.setDisclaimerSignedAt(LocalDateTime.now().minusDays(1));
        colis.setDisclaimerSignedIp(IP_SIGNATURE);
        // Valeur estimee au-dela de 500 €, signature douane posee : reservee aux comptes inscrits.
        colis.setParcelValueAmount(VALEUR_COLIS);
        colis.setParcelValueCurrency("EUR");
        colis.setParcelValueEur(new BigDecimal("987654.3200"));
        colis.setCustomsRiskAcknowledgedAt(LocalDateTime.now().minusDays(1));
        colis = packageRequestRepository.save(colis);
        colisId = colis.getId();
    }

    // ── Les quatre surfaces ouvertes a un invite ──────────────────────────────

    @Test
    @DisplayName("recherche de trajets : aucune donnee reservee")
    void rechercheDeTrajetsNExposeRien() throws Exception {
        JsonNode corps = lire(get("/announcements").param("page", "0").param("size", "20"), "trajets-recherche");

        assertThat(corps.path("content")).as(
                "sans resultat, aucun champ ne peut apparaitre et l'audit ne verifie rien")
                .isNotEmpty();
        auditer(corps, "GET /announcements");

        // Masquer le net ne doit pas laisser le visiteur sans prix : le brut reste servi. Sans
        // cette assertion, tout casser passerait pour un succes de non-fuite.
        JsonNode trajet = corps.path("content").get(0);
        assertThat(trajet.path("pricePerKgDisplay").decimalValue())
                .as("le brut est la seule information de prix utile a un visiteur, il doit rester")
                .isGreaterThan(BigDecimal.ZERO);

        // Decision A16 : le champ converti servi a l'invite est le BRUT, jamais le net. La
        // fixture etant en EUR et le lecteur aussi, la conversion est l'identite : l'egalite
        // avec pricePerKgDisplay prouve que c'est bien le brut qui a ete converti, et non le
        // net remis en circulation sous un autre nom.
        assertThat(trajet.path("pricePerKgDisplayConverted").decimalValue())
                .as("un invite doit retrouver un prix converti, et ce prix doit etre le brut")
                .isEqualByComparingTo(trajet.path("pricePerKgDisplay").decimalValue());
    }

    @Test
    @DisplayName("detail d'un trajet : aucune donnee reservee")
    void detailDUnTrajetNExposeRien() throws Exception {
        JsonNode corps = lire(get("/announcements/" + trajetId), "trajet-detail");

        assertThat(corps.path("id").asText()).isEqualTo(trajetId.toString());
        assertThat(corps.path("priceGridItems")).as(
                "la grille tarifaire doit etre servie, sinon unitPriceNet n'est jamais audite")
                .isNotEmpty();
        auditer(corps, "GET /announcements/{id}");

        assertThat(corps.has("trackingActive"))
                .as("trackingActive est reserve au voyageur proprietaire : absent pour un invite")
                .isFalse();

        assertThat(corps.path("pricePerKgDisplay").decimalValue())
                .as("le brut au kilo doit rester servi a un visiteur")
                .isGreaterThan(BigDecimal.ZERO);
        assertThat(corps.path("priceGridItems").get(0).path("unitPriceDisplay").decimalValue())
                .as("le brut de chaque ligne de grille doit rester servi a un visiteur")
                .isGreaterThan(BigDecimal.ZERO);
    }

    @Test
    @DisplayName("un invite ne recoit ni rue ni coordonnees fines du retrait et de la remise (recherche et detail)")
    void unInviteNeRecoitPasLAdresseExacteDUnTrajet() throws Exception {
        JsonNode recherche = lire(get("/announcements").param("page", "0").param("size", "20"), "adresse-recherche");
        JsonNode detail = lire(get("/announcements/" + trajetId), "adresse-detail");

        JsonNode premier = recherche.path("content").get(0);
        assertThat(premier).as("la fixture doit ressortir").isNotNull();
        for (JsonNode corps : List.of(premier, detail)) {
            assertThat(corps.has("pickupAddress")).isFalse();
            assertThat(corps.has("deliveryAddress")).isFalse();
        }
        for (JsonNode corps : List.of(recherche, detail)) {
            String texte = corps.toString();
            assertThat(texte).doesNotContain("Gare du Nord", "Blaise Diagne", "48.88", "2.354", "14.74", "-17.49");
        }
    }

    @Test
    @DisplayName("un compte connecte recoit toujours l'adresse du trajet, inchangee")
    void unConnecteRecoitToujoursLAdresseDuTrajet() throws Exception {
        var inscrit = new UsernamePasswordAuthenticationToken(
                "uid-expediteur-exposition", null, List.of(new SimpleGrantedAuthority("ROLE_SENDER")));

        JsonNode detail = MAPPER.readTree(mockMvc.perform(get("/announcements/" + trajetId)
                        .with(authentication(inscrit)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(detail.path("pickupAddress").path("label").asText()).isEqualTo("Gare du Nord, Paris");
        assertThat(detail.path("pickupAddress").path("lat").asDouble()).isEqualTo(48.880756);
        assertThat(detail.path("deliveryAddress").path("label").asText()).isEqualTo("Aeroport Blaise Diagne, Dakar");
        assertThat(detail.path("deliveryAddress").path("lng").asDouble()).isEqualTo(-17.49);

        JsonNode premier = MAPPER.readTree(mockMvc.perform(get("/announcements")
                        .param("page", "0").param("size", "20").with(authentication(inscrit)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("content").path(0);
        assertThat(premier.path("pickupAddress").path("label").asText()).isEqualTo("Gare du Nord, Paris");
        assertThat(premier.path("deliveryAddress").path("label").asText()).isEqualTo("Aeroport Blaise Diagne, Dakar");
    }

    @Test
    @DisplayName("recherche et detail : un invite voit le statut et la raison sociale, jamais le numero ni le pays")
    void unInviteVoitLeStatutMaisPasLeNumeroDEntreprise() throws Exception {
        JsonNode recherche = lire(get("/announcements").param("page", "0").param("size", "20"), "statut-recherche");
        JsonNode detail = lire(get("/announcements/" + trajetId), "statut-detail");

        for (JsonNode corps : List.of(recherche.path("content").get(0), detail)) {
            JsonNode voyageur = corps.path("traveler");
            assertThat(voyageur.path("travelerStatus").asText()).isEqualTo("PROFESSIONAL");
            assertThat(voyageur.path("businessName").asText()).isEqualTo(RAISON_SOCIALE);
            assertThat(voyageur.has("businessRegistrationNumber")).isFalse();
            assertThat(voyageur.has("businessCountry")).isFalse();
        }
        assertThat(recherche.toString()).doesNotContain(NUMERO_ENTREPRISE);
        assertThat(detail.toString()).doesNotContain(NUMERO_ENTREPRISE);
    }

    /**
     * La recherche est mise en cache 5 minutes sur une cle qui contient le UID du lecteur : la reponse
     * calculee pour un utilisateur connecte (qui porte le numero) ne doit jamais etre resservie a un invite.
     */
    @Test
    @DisplayName("cache de recherche : la reponse d'un connecte, numero compris, n'est jamais resservie a un invite")
    void leCacheNeResertPasLeNumeroAUnInvite() throws Exception {
        var connecte = new UsernamePasswordAuthenticationToken(
                "uid-expediteur-exposition", null, List.of(new SimpleGrantedAuthority("ROLE_SENDER")));
        var reponseConnecte = mockMvc.perform(get("/announcements").param("page", "0").param("size", "20")
                        .with(authentication(connecte))).andReturn().getResponse();
        assertThat(reponseConnecte.getStatus()).isEqualTo(200);
        assertThat(reponseConnecte.getContentAsString(StandardCharsets.UTF_8))
                .as("le connecte, lui, voit le numero").contains(NUMERO_ENTREPRISE);

        JsonNode invite = lire(get("/announcements").param("page", "0").param("size", "20"), "statut-cache");

        assertThat(invite.toString()).doesNotContain(NUMERO_ENTREPRISE);
        assertThat(invite.path("content").get(0).path("traveler").has("businessRegistrationNumber")).isFalse();
    }

    @Test
    @DisplayName("recherche de colis : aucune donnee reservee")
    void rechercheDeColisNExposeRien() throws Exception {
        JsonNode corps = lire(get("/package-requests").param("page", "0").param("size", "20"), "colis-recherche");

        assertThat(corps.path("content")).as(
                "sans resultat, aucun champ ne peut apparaitre et l'audit ne verifie rien")
                .isNotEmpty();
        auditer(corps, "GET /package-requests");

        // Decision A16 : cette surface ne servait que le net, elle annoncait donc un tarif que
        // personne ne paie, et different de celui affiche sur le detail de la meme demande. Le
        // brut y est desormais servi a cote. Comparer les deux plutot qu'asserter une valeur
        // fixe : ce qui doit tenir est que le brut soit VRAIMENT le brut, commission comprise,
        // et non une recopie du net sous un autre nom.
        JsonNode colis = corps.path("content").get(0);
        assertThat(colis.path("grossPriceEur").decimalValue())
                .as("le brut doit etre servi et depasser le net de la commission")
                .isGreaterThan(colis.path("targetPriceEur").decimalValue());
    }

    @Test
    @DisplayName("detail d'un colis : aucune donnee reservee")
    void detailDUnColisNExposeRien() throws Exception {
        JsonNode corps = lire(get("/package-requests/" + colisId), "colis-detail");

        assertThat(corps.path("id").asText()).isEqualTo(colisId.toString());
        auditer(corps, "GET /package-requests/{id}");
    }

    /**
     * Regression nommee de cette tache : le code promo d'une demande fuyait vers tout lecteur.
     *
     * <p>Il est verifie ici en plus de l'audit generique parce que la serialisation est en
     * {@code NON_NULL} : le jour ou quelqu'un remet {@code e.getPromoCode()} sans condition,
     * l'audit generique ne le verrait que si la fixture porte un code promo. Ce cas rend cette
     * dependance explicite plutot qu'accidentelle.
     */
    @Test
    @DisplayName("le code promo d'une demande ne suit jamais le detail servi a un invite")
    void leCodePromoNeSuitPasLeDetailDUnColis() throws Exception {
        assertThat(packageRequestRepository.findById(colisId).orElseThrow().getPromoCode())
                .as("la fixture doit vraiment porter un code promo, sinon ce cas ne prouve rien")
                .isEqualTo(CODE_PROMO);

        JsonNode corps = lire(get("/package-requests/" + colisId), "colis-detail-promo");

        assertThat(corps.has("promoCode"))
                .as("le code promo appartient a l'expediteur, jamais a qui consulte sa demande")
                .isFalse();
    }

    /**
     * Trajet bateau au m³ (lot 3) : le net au m³ suit la règle du net au kilo. La clé
     * {@code pricePerM3} est toujours sérialisée (champ ajouté), mais à null pour un invité ; le
     * brut au m³ reste servi. Un inscrit voit le net.
     */
    @Test
    @DisplayName("trajet bateau au m³ : un invité voit le brut au m³, jamais le net")
    void unInviteNeRecoitJamaisLeNetAuM3() throws Exception {
        UUID voyageurId = userRepository.findByFirebaseUid("uid-voyageur-exposition").orElseThrow().getId();
        AnnouncementEntity bateau = new AnnouncementEntity();
        bateau.setTravelerId(voyageurId);
        bateau.setDepartureCity("Marseille");
        bateau.setArrivalCity("Dakar");
        bateau.setDepartureDate(LocalDate.now().plusDays(12));
        bateau.setDepartureTime(LocalTime.of(10, 0));
        bateau.setArrivalDate(LocalDate.now().plusDays(30));
        bateau.setArrivalDateMax(LocalDate.now().plusDays(40));
        bateau.setTransportMode(TransportMode.BOAT);
        bateau.setPickupAddressLabel("Port de Marseille");
        bateau.setPickupLat(new BigDecimal("43.300000"));
        bateau.setPickupLng(new BigDecimal("5.370000"));
        bateau.setDeliveryAddressLabel("Port de Dakar");
        bateau.setDeliveryLat(new BigDecimal("14.690000"));
        bateau.setDeliveryLng(new BigDecimal("-17.440000"));
        bateau.setVolumeCapacityM3(new BigDecimal("2.500"));
        bateau.setAvailableVolumeM3(new BigDecimal("2.500"));
        bateau.setPricePerM3(NET_PAR_M3);
        bateau.setCurrency("EUR");
        bateau.setTimezone("Europe/Paris");
        bateau.setStatus(AnnouncementStatus.ACTIVE);
        bateau.setCapacityUnit(CapacityUnit.KG_EXACT);
        bateau.setPricingMode(PricingMode.KG);
        bateau.setHandoverDeadline(LocalDateTime.now().plusDays(10));
        bateau.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.CASH));
        UUID bateauId = announcementRepository.save(bateau).getId();

        JsonNode detail = lire(get("/announcements/" + bateauId), "bateau-detail");
        auditer(detail, "GET /announcements/{id} (bateau au m³)");
        assertThat(detail.has("pricePerM3")).as("la clé est toujours servie").isTrue();
        assertThat(detail.get("pricePerM3").isNull()).as("le net au m³ est masqué pour un invité").isTrue();
        assertThat(detail.path("pricePerM3Display").decimalValue())
                .as("le brut au m³ reste servi a un visiteur").isGreaterThan(BigDecimal.ZERO);

        JsonNode recherche = lire(get("/announcements").param("page", "0").param("size", "20"), "bateau-recherche");
        auditer(recherche, "GET /announcements (bateau au m³)");
        JsonNode carte = null;
        for (JsonNode n : recherche.path("content")) {
            if (bateauId.toString().equals(n.path("id").asText())) carte = n;
        }
        assertThat(carte).as("le trajet bateau doit ressortir, sinon ce cas ne prouve rien").isNotNull();
        assertThat(carte.get("pricePerM3").isNull()).isTrue();
        assertThat(carte.path("pricePerM3Display").decimalValue()).isGreaterThan(BigDecimal.ZERO);

        // Recherche publique (PublicAnnouncementCard) : fourchette d'arrivée, volume restant et brut au m³
        // sont servis, jamais le net au m³, la capacité initiale ni l'adresse.
        JsonNode publique = lire(get("/public/announcements").param("departureCity", "Marseille"),
                "bateau-recherche-publique");
        auditer(publique, "GET /public/announcements (bateau au m³)");
        JsonNode cartePublique = null;
        for (JsonNode n : publique.path("content")) {
            if (bateauId.toString().equals(n.path("id").asText())) cartePublique = n;
        }
        assertThat(cartePublique).as("le trajet bateau doit ressortir de la recherche publique").isNotNull();
        assertThat(cartePublique.path("pricePerM3Display").decimalValue()).isGreaterThan(BigDecimal.ZERO);
        assertThat(cartePublique.path("availableVolumeM3").decimalValue()).isEqualByComparingTo("2.500");
        assertThat(cartePublique.has("arrivalDateMax")).isTrue();
        assertThat(cartePublique.has("pricePerM3")).as("jamais le net au m³").isFalse();

        var inscrit = new UsernamePasswordAuthenticationToken(
                "uid-expediteur-exposition", null, List.of(new SimpleGrantedAuthority("ROLE_SENDER")));
        JsonNode detailInscrit = MAPPER.readTree(mockMvc.perform(get("/announcements/" + bateauId)
                        .with(authentication(inscrit)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(detailInscrit.path("pricePerM3").decimalValue())
                .as("un inscrit voit le net au m³").isEqualByComparingTo(NET_PAR_M3);
    }

    /**
     * Valeur estimée du colis (ruling 8) : « visible du voyageur », pas d'un visiteur anonyme. Un invité lit
     * les clés {@code parcelValue} et {@code parcelValueCurrency} à null et {@code highValueParcel} à false, en
     * recherche comme en détail ; un voyageur inscrit et l'expéditeur propriétaire lisent la valeur, sa devise
     * et la pastille.
     */
    @Test
    @DisplayName("valeur du colis : un invité lit null et pas de pastille, un inscrit lit la valeur")
    void unInviteNeRecoitJamaisLaValeurDuColis() throws Exception {
        assertThat(packageRequestRepository.findById(colisId).orElseThrow().getParcelValueAmount())
                .as("la fixture doit vraiment porter une valeur, sinon ce cas ne prouve rien")
                .isEqualByComparingTo(VALEUR_COLIS);

        JsonNode detail = lire(get("/package-requests/" + colisId), "valeur-detail");
        JsonNode recherche = lire(get("/package-requests").param("page", "0").param("size", "20"), "valeur-recherche");
        JsonNode carte = recherche.path("content").path(0);
        assertThat(carte.path("id").asText()).as("la demande seedee doit ressortir").isEqualTo(colisId.toString());
        for (JsonNode corps : List.of(detail, carte)) {
            assertThat(corps.has("parcelValue")).as("la clé est toujours servie").isTrue();
            assertThat(corps.get("parcelValue").isNull()).as("valeur nulle pour un invité").isTrue();
            assertThat(corps.get("parcelValueCurrency").isNull()).as("devise nulle pour un invité").isTrue();
            assertThat(corps.get("highValueParcel").isBoolean()).isTrue();
            assertThat(corps.get("highValueParcel").asBoolean()).as("pas de pastille pour un invité").isFalse();
        }
        assertThat(detail.toString()).doesNotContain(VALEUR_COLIS.toPlainString());
        assertThat(recherche.toString()).doesNotContain(VALEUR_COLIS.toPlainString());

        JsonNode detailVoyageur = MAPPER.readTree(mockMvc.perform(get("/package-requests/" + colisId)
                        .with(authentication(inscritVoyageur())))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode carteVoyageur = MAPPER.readTree(mockMvc.perform(get("/package-requests")
                        .param("page", "0").param("size", "20").with(authentication(inscritVoyageur())))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("content").path(0);
        var proprietaire = new UsernamePasswordAuthenticationToken(
                "uid-expediteur-exposition", null, List.of(new SimpleGrantedAuthority("ROLE_SENDER")));
        JsonNode detailProprietaire = MAPPER.readTree(mockMvc.perform(get("/package-requests/" + colisId)
                        .with(authentication(proprietaire)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        for (JsonNode corps : List.of(detailVoyageur, carteVoyageur, detailProprietaire)) {
            assertThat(corps.path("id").asText()).isEqualTo(colisId.toString());
            assertThat(corps.path("parcelValue").decimalValue())
                    .as("un inscrit lit la valeur du colis").isEqualByComparingTo(VALEUR_COLIS);
            assertThat(corps.path("parcelValueCurrency").asText()).isEqualTo("EUR");
            assertThat(corps.path("highValueParcel").asBoolean()).as("pastille au-delà de 500 €").isTrue();
        }
    }

    /**
     * Retard annoncé (lot 3) : {@code latestTripDelay} sur la fiche d'un trajet est servi au seul voyageur
     * propriétaire. Un invité et un autre inscrit lisent la clé à null : le message libre du voyageur et ses
     * dates de retard ne sortent pas de la fiche publique.
     */
    @Test
    @DisplayName("fiche d'un trajet : le retard annoncé n'est servi qu'au voyageur propriétaire")
    void unInviteNeRecoitJamaisLeRetardAnnonce() throws Exception {
        UUID voyageurId = userRepository.findByFirebaseUid("uid-voyageur-exposition").orElseThrow().getId();
        TripDelayEntity retard = new TripDelayEntity();
        retard.setAnnouncementId(trajetId);
        retard.setReason(TripDelayReason.TRANSPORT_DISRUPTION);
        retard.setNewArrivalDate(LocalDate.now().plusDays(3));
        retard.setNewArrivalDateMax(LocalDate.now().plusDays(6));
        retard.setMessage("MESSAGE-LIBRE-DU-VOYAGEUR");
        retard.setCreatedBy(voyageurId);
        tripDelayRepository.save(retard);

        JsonNode invite = lire(get("/announcements/" + trajetId), "retard-detail-invite");
        auditer(invite, "GET /announcements/{id} (retard annoncé)");
        assertThat(invite.has("latestTripDelay")).as("la clé est toujours servie").isTrue();
        assertThat(invite.get("latestTripDelay").isNull()).as("null pour un invité").isTrue();
        assertThat(invite.toString()).doesNotContain("MESSAGE-LIBRE-DU-VOYAGEUR");

        var autreInscrit = new UsernamePasswordAuthenticationToken(
                "uid-expediteur-exposition", null, List.of(new SimpleGrantedAuthority("ROLE_SENDER")));
        JsonNode inscrit = MAPPER.readTree(mockMvc.perform(get("/announcements/" + trajetId)
                        .with(authentication(autreInscrit)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(inscrit.get("latestTripDelay").isNull()).as("null pour un autre inscrit").isTrue();
        assertThat(inscrit.toString()).doesNotContain("MESSAGE-LIBRE-DU-VOYAGEUR");

        var proprietaire = new UsernamePasswordAuthenticationToken(
                "uid-voyageur-exposition", null, List.of(new SimpleGrantedAuthority("ROLE_TRAVELER")));
        JsonNode pourLeProprietaire = MAPPER.readTree(mockMvc.perform(get("/announcements/" + trajetId)
                        .with(authentication(proprietaire)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(pourLeProprietaire.path("latestTripDelay").path("message").asText())
                .as("le propriétaire lit son retard").isEqualTo("MESSAGE-LIBRE-DU-VOYAGEUR");
        assertThat(pourLeProprietaire.path("latestTripDelay").path("reason").asText())
                .isEqualTo("TRANSPORT_DISRUPTION");
    }

    // ── Non-regression : rien ne change pour un compte inscrit ────────────────

    /**
     * Contrepartie obligatoire du masquage du net : il ne doit toucher QUE les invites.
     *
     * <p>Le masquage est porte par {@code GuestSession}, qui lit l'autorite {@code ROLE_GUEST}
     * du contexte de securite. Une erreur de sens dans ce predicat, ou un masquage pose trop
     * haut dans la chaine, priverait les expediteurs inscrits d'une information qu'ils ont
     * toujours recue. Sans ce cas, la suite resterait verte : les tests de non-fuite ne
     * verifient que l'absence.
     *
     * <p>Les trois vecteurs sont couverts : {@code pricePerKg} en recherche et en detail,
     * {@code unitPriceNet} dans la grille, {@code convertedPricePerKg} en recherche.
     */
    @Test
    @DisplayName("un compte inscrit recoit toujours le net voyageur, sur les trois vecteurs")
    void unInscritRecoitToujoursLeNet() throws Exception {
        var inscrit = new UsernamePasswordAuthenticationToken(
                "uid-expediteur-exposition", null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER")));

        String recherche = mockMvc.perform(get("/announcements")
                        .param("page", "0").param("size", "20")
                        .with(authentication(inscrit)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode premier = MAPPER.readTree(recherche).path("content").path(0);
        assertThat(premier.path("id").isMissingNode())
                .as("la fixture doit ressortir, sinon ce cas ne prouve rien").isFalse();
        assertThat(premier.path("pricePerKg").decimalValue())
                .as("un inscrit doit continuer a voir le net en recherche")
                .isEqualByComparingTo(NET_PAR_KG);
        // Valeur non assertee a l'identique : elle depend de la devise resolue pour le lecteur.
        // Ce qui compte est qu'elle soit toujours servie a un inscrit.
        assertThat(premier.path("convertedPricePerKg").decimalValue())
                .as("un inscrit doit continuer a voir le net converti en recherche")
                .isGreaterThan(BigDecimal.ZERO);

        String detail = mockMvc.perform(get("/announcements/" + trajetId)
                        .with(authentication(inscrit)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode objet = MAPPER.readTree(detail);
        assertThat(objet.path("pricePerKg").decimalValue())
                .as("un inscrit doit continuer a voir le net en detail")
                .isEqualByComparingTo(NET_PAR_KG);
        assertThat(objet.path("priceGridItems").get(0).path("unitPriceNet").decimalValue())
                .as("un inscrit doit continuer a voir le net de chaque ligne de grille")
                .isEqualByComparingTo(NET_LIGNE_GRILLE);

        // Decision A16 : les deux nouveaux champs sont ADDITIFS. Un inscrit garde tout ce
        // qu'il recevait et recoit en plus le brut converti, exactement comme l'invite : ces
        // champs ne sont pas un lot de consolation reserve aux visiteurs.
        // Le `isGreaterThan(ZERO)` n'est pas redondant : une cle absente rend un MissingNode
        // dont decimalValue() vaut ZERO, si bien qu'une simple egalite entre deux champs
        // absents passerait au vert sans rien prouver.
        assertThat(premier.path("pricePerKgDisplayConverted").decimalValue())
                .as("le brut converti est servi a tout le monde, pas seulement aux invites")
                .isGreaterThan(BigDecimal.ZERO)
                .isEqualByComparingTo(premier.path("pricePerKgDisplay").decimalValue());

        String rechercheColis = mockMvc.perform(get("/package-requests")
                        .param("page", "0").param("size", "20")
                        .with(authentication(inscritVoyageur())))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode colis = MAPPER.readTree(rechercheColis).path("content").path(0);
        assertThat(colis.path("id").isMissingNode())
                .as("la demande seedee doit ressortir, sinon ce cas ne prouve rien").isFalse();
        assertThat(colis.path("targetPriceEur").decimalValue())
                .as("le net d'un colis n'est pas masque : aucun taux prive ne s'en deduit")
                .isEqualByComparingTo(NET_COLIS);
        assertThat(colis.path("grossPriceEur").decimalValue())
                .as("un voyageur inscrit voit lui aussi le brut nouvellement ajoute")
                .isGreaterThan(NET_COLIS);
    }

    /**
     * {@code GET /package-requests} exige TRAVELER ou GUEST : un expediteur inscrit n'y a pas
     * acces (asymetrie assumee, amendement A2). Le pendant « compte inscrit » de cette surface
     * est donc un voyageur.
     */
    private static UsernamePasswordAuthenticationToken inscritVoyageur() {
        return new UsernamePasswordAuthenticationToken(
                "uid-voyageur-exposition", null,
                List.of(new SimpleGrantedAuthority("ROLE_TRAVELER")));
    }

    // ── Outillage d'audit ─────────────────────────────────────────────────────

    private JsonNode lire(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder requete,
                          String suffixeUid) throws Exception {
        var reponse = mockMvc.perform(requete.with(authentication(invite(suffixeUid))))
                .andReturn().getResponse();
        assertThat(reponse.getStatus())
                .as("un invite doit atteindre cette surface, sinon l'audit porte sur une erreur")
                .isEqualTo(200);
        String brut = reponse.getContentAsString(StandardCharsets.UTF_8);
        assertThat(brut).as("corps vide : rien a auditer").isNotBlank();
        return MAPPER.readTree(brut);
    }

    private static void auditer(JsonNode corps, String surface) {
        Set<String> cles = new TreeSet<>();
        collecterCles(corps, cles);

        for (String interdit : CHAMPS_INTERDITS) {
            assertThat(cles)
                    .as("%s : le champ « %s » ne doit jamais etre servi a un invite", surface, interdit)
                    .doesNotContain(interdit);
        }

        // pricePerM3 est le NET au m³ : sa clé est autorisée (toujours sérialisée) mais sa valeur doit
        // rester nulle sur toute surface invité, comme pricePerKg l'est par la liste noire.
        assertPricePerM3Masque(corps, surface);
        // Même règle pour la valeur du colis : clés servies, valeur et devise nulles, pastille fausse.
        assertValeurDuColisMasquee(corps, surface);

        Set<String> inconnues = new TreeSet<>(cles);
        inconnues.removeAll(CLES_AUTORISEES);
        assertThat(inconnues).as(
                "%s : cle(s) non auditee(s) dans la charge servie a un invite. "
                        + "Verifier qu'un visiteur non inscrit a une raison de recevoir cette donnee, "
                        + "puis l'ajouter a CLES_AUTORISEES avec son motif, ou la conditionner au role "
                        + "dans le mapper.", surface)
                .isEmpty();

        String brut = corps.toString();
        for (String sentinelle : VALEURS_SENTINELLES) {
            assertThat(brut).as(
                    "%s : la valeur reservee « %s » est ressortie dans la charge servie a un invite",
                    surface, sentinelle)
                    .doesNotContain(sentinelle);
        }
        // Le numero sans indicatif, au cas ou un mapper le normaliserait avant de le servir.
        assertThat(brut.toLowerCase(Locale.ROOT))
                .as("%s : fragment de numero de telephone dans la charge servie a un invite", surface)
                .doesNotContain(TEL_DESTINATAIRE.substring(1));
    }

    private static void assertPricePerM3Masque(JsonNode noeud, String surface) {
        if (noeud.isObject()) {
            for (Map.Entry<String, JsonNode> propriete : noeud.properties()) {
                if ("pricePerM3".equals(propriete.getKey())) {
                    assertThat(propriete.getValue().isNull())
                            .as("%s : le net au m³ (pricePerM3) doit etre nul pour un invite", surface)
                            .isTrue();
                }
                assertPricePerM3Masque(propriete.getValue(), surface);
            }
        } else if (noeud.isArray()) {
            noeud.forEach(enfant -> assertPricePerM3Masque(enfant, surface));
        }
    }

    private static void assertValeurDuColisMasquee(JsonNode noeud, String surface) {
        if (noeud.isObject()) {
            for (Map.Entry<String, JsonNode> propriete : noeud.properties()) {
                String cle = propriete.getKey();
                if ("parcelValue".equals(cle) || "parcelValueCurrency".equals(cle)) {
                    assertThat(propriete.getValue().isNull())
                            .as("%s : la valeur du colis (%s) doit etre nulle pour un invite", surface, cle)
                            .isTrue();
                } else if ("highValueParcel".equals(cle)) {
                    assertThat(propriete.getValue().asBoolean())
                            .as("%s : pas de pastille « Colis > 500 € » pour un invite", surface)
                            .isFalse();
                }
                assertValeurDuColisMasquee(propriete.getValue(), surface);
            }
        } else if (noeud.isArray()) {
            noeud.forEach(enfant -> assertValeurDuColisMasquee(enfant, surface));
        }
    }

    private static void collecterCles(JsonNode noeud, Set<String> accumulateur) {
        if (noeud.isObject()) {
            for (Map.Entry<String, JsonNode> propriete : noeud.properties()) {
                accumulateur.add(propriete.getKey());
                collecterCles(propriete.getValue(), accumulateur);
            }
        } else if (noeud.isArray()) {
            noeud.forEach(enfant -> collecterCles(enfant, accumulateur));
        }
    }
}

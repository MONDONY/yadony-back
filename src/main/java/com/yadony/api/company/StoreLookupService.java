package com.yadony.api.company;

import com.yadony.api.common.tracking.TrackingNumbers;
import com.yadony.api.company.dto.StoreLookupResponse;
import com.yadony.api.company.port.BidsAtStore;
import com.yadony.api.company.port.BidsAtStore.BidAtStore;
import com.yadony.api.company.port.ExternalParcelsAtStore;
import com.yadony.api.company.port.ExternalParcelsAtStore.ExternalAtStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recherche unique du guichet d'un magasin ({@code GET /company/stores/{storeId}/lookup?q=}) : une seule saisie
 * (lecteur de codes-barres ou clavier) reconnaît n'importe quel colis, Yadony ou hors Yadony.
 *
 * <p>Analyse de la saisie : retours chariot retirés et espaces coupés ; l'URL du QR d'un colis Yadony
 * ({@code .../tracking/{uuid}/scan}, l'identifiant est lu dans le chemin quel que soit l'hôte, {@code ?k=} ignoré)
 * cherche l'offre par identifiant ; l'URL d'un colis hors Yadony ({@code .../c/{jeton}}) cherche par jeton (le port
 * compare l'empreinte, le jeton n'est jamais journalisé) ; sinon la saisie est normalisée comme un numéro
 * ({@link TrackingNumbers#normalize}) et cherchée parmi les offres puis les colis hors Yadony. Tout le reste est
 * {@code NOT_FOUND}, sans interroger personne.
 *
 * <p>Ce que la réponse révèle : un colis d'une autre société, un numéro inconnu et une saisie quelconque rendent la même
 * réponse {@code NOT_FOUND}. Un colis de la société qui ne concerne pas ce magasin rend {@code OTHER_STORE} avec le nom
 * du magasin de son prochain geste. Drapeau des colis hors Yadony éteint : les ports rendent vide, rien d'autre ne change.
 * Les droits de lecture sont ceux de « Colis du magasin » ({@link StoreReadAccess}).
 */
@Service
public class StoreLookupService {

    /** Au-delà, ce n'est ni un numéro ni une URL de QR : refusé sans rien chercher. */
    static final int MAX_INPUT_LENGTH = 2048;

    private static final Pattern BID_SCAN_PATH = Pattern.compile(
            "/tracking/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/scan");
    private static final Pattern EXTERNAL_PATH = Pattern.compile("/c/([A-Za-z0-9_-]{43})(?![A-Za-z0-9_-])");

    /** Offres qui ne sont pas (ou plus) des colis : jamais montrées au guichet. */
    private static final Set<String> NOT_PARCELS = Set.of("PENDING", "REJECTED");

    private static final String APP = "APP";
    private static final String EXTERNAL = "EXTERNAL";

    private final StoreReadAccess access;
    private final StoreRepository stores;
    private final BidsAtStore bids;
    private final ExternalParcelsAtStore external;

    public StoreLookupService(StoreReadAccess access, StoreRepository stores, BidsAtStore bids,
                              ExternalParcelsAtStore external) {
        this.access = access;
        this.stores = stores;
        this.bids = bids;
        this.external = external;
    }

    @Transactional(readOnly = true)
    public StoreLookupResponse lookup(UUID callerId, UUID storeId, String q) {
        StoreEntity store = access.readableStore(callerId, storeId);
        return find(q).filter(p -> store.getCompanyId().equals(p.companyId()))
                .map(p -> answer(store, p)).orElseGet(StoreLookupResponse::notFound);
    }

    /** Un colis de l'un ou l'autre type, tel que la recherche le décrit. */
    private record Parcel(String kind, UUID id, String trackingNumber, String status, UUID announcementId,
                          UUID companyId, UUID departureStoreId, UUID arrivalStoreId, String routeLabel,
                          String senderShortName, String recipientShortName, boolean departed,
                          boolean receivedAtArrivalStore) {

        static Parcel of(BidAtStore b) {
            return new Parcel(APP, b.bidId(), b.trackingNumber(), b.status(), b.announcementId(), b.companyId(),
                    b.departureStoreId(), b.arrivalStoreId(), b.routeLabel(), b.senderShortName(),
                    b.recipientShortName(), b.departed(), b.receivedAtArrivalStore());
        }

        static Parcel of(ExternalAtStore e) {
            return new Parcel(EXTERNAL, e.id(), e.trackingNumber(), e.status(), e.announcementId(), e.companyId(),
                    e.departureStoreId(), e.arrivalStoreId(), e.routeLabel(), e.senderShortName(),
                    e.recipientShortName(), false, false);
        }

        boolean isApp() {
            return APP.equals(kind);
        }

        /** Le colis attend encore au magasin de départ : reçu, ou à remettre au voyageur. */
        boolean waitsAtDeparture() {
            return isApp() ? "ACCEPTED".equals(status) || ("HANDED_OVER".equals(status) && !departed)
                    : "AT_DEPARTURE_STORE".equals(status);
        }
    }

    private Optional<Parcel> find(String q) {
        String input = q == null ? "" : q.replace("\r", "").replace("\n", "").trim();
        if (input.isEmpty() || input.length() > MAX_INPUT_LENGTH) {
            return Optional.empty();
        }
        Matcher scan = BID_SCAN_PATH.matcher(input);
        if (scan.find()) {
            return bids.byId(UUID.fromString(scan.group(1))).map(Parcel::of).filter(StoreLookupService::isParcel);
        }
        Matcher token = EXTERNAL_PATH.matcher(input);
        if (token.find()) {
            return external.byPublicToken(token.group(1)).map(Parcel::of);
        }
        Optional<String> number = TrackingNumbers.normalize(input);
        if (number.isEmpty()) {
            return Optional.empty();
        }
        Optional<Parcel> bid = bids.byTrackingNumber(number.get()).map(Parcel::of)
                .filter(StoreLookupService::isParcel);
        return bid.isPresent() ? bid : external.byTrackingNumber(number.get()).map(Parcel::of);
    }

    private static boolean isParcel(Parcel p) {
        return !NOT_PARCELS.contains(p.status());
    }

    private StoreLookupResponse answer(StoreEntity store, Parcel p) {
        String side = side(store.getId(), p);
        if (side == null) {
            return StoreLookupResponse.otherStore(p.kind(), otherStoreName(p));
        }
        boolean arrival = ExternalParcelsAtStore.ARRIVAL.equals(side);
        return new StoreLookupResponse(StoreLookupResponse.FOUND, p.kind(), p.isApp() ? p.id() : null,
                p.isApp() ? null : p.id(), p.trackingNumber(), p.status(), side, p.announcementId(), p.routeLabel(),
                p.senderShortName(), arrival ? p.recipientShortName() : null, null, actions(p, arrival));
    }

    /**
     * Côté de ce magasin pour ce colis, {@code null} s'il n'est ni son magasin de départ ni son magasin d'arrivée.
     * Le départ prime tant que le colis y attend (même magasin aux deux bouts), puis l'arrivée.
     */
    private static String side(UUID storeId, Parcel p) {
        boolean atDeparture = storeId.equals(p.departureStoreId());
        boolean atArrival = storeId.equals(p.arrivalStoreId());
        if (atDeparture && p.waitsAtDeparture()) {
            return ExternalParcelsAtStore.DEPARTURE;
        }
        if (atArrival) {
            return ExternalParcelsAtStore.ARRIVAL;
        }
        return atDeparture ? ExternalParcelsAtStore.DEPARTURE : null;
    }

    /** Nom du magasin du prochain geste (départ tant que le colis y attend, sinon arrivée), s'il y en a un. */
    private String otherStoreName(Parcel p) {
        UUID id = p.waitsAtDeparture() || p.arrivalStoreId() == null ? p.departureStoreId() : p.arrivalStoreId();
        if (id == null) {
            return null;
        }
        return stores.findById(id).filter(s -> s.getCompanyId().equals(p.companyId())).map(StoreEntity::getName)
                .orElse(null);
    }

    /** Ce que le guichet peut faire maintenant ({@link StoreLookupResponse}), vide si rien. */
    private static List<String> actions(Parcel p, boolean arrival) {
        if (!arrival) {
            if (!p.waitsAtDeparture()) {
                return List.of();
            }
            if (p.isApp()) {
                return List.of("ACCEPTED".equals(p.status()) ? "RECEIVE" : "HAND_OVER");
            }
            return List.of("HAND_OVER");
        }
        if (p.isApp()) {
            boolean enRoute = "HANDED_OVER".equals(p.status()) || "IN_TRANSIT".equals(p.status());
            if (enRoute && !p.receivedAtArrivalStore()) {
                return List.of("MARK_ARRIVED");
            }
            return "ARRIVED".equals(p.status()) ? List.of("DELIVER_WITH_CODE") : List.of();
        }
        return switch (p.status()) {
            case "WITH_TRAVELER" -> List.of("MARK_ARRIVED");
            case "ARRIVED" -> List.of("DELIVER");
            default -> List.of();
        };
    }
}

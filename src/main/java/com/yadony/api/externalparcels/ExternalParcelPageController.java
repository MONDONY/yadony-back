package com.yadony.api.externalparcels;

import com.yadony.api.common.StorageService;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.LocalizedDate;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.company.dto.StoreView;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.externalparcels.port.TripPort.Side;
import com.yadony.api.externalparcels.port.TripPort.TripView;
import com.yadony.api.matching.TripStorePort;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Page publique de suivi d'un colis hors Yadony, ouverte par le lien partagé à l'expéditeur et au destinataire
 * ({@code /c/{token}}, {@code permitAll} dans {@code SecurityConfig}), sans compte. Montre le statut, le trajet
 * (villes, date), les étapes avec leur heure, le lieu de retrait (magasin d'arrivée, sinon « comme convenu avec le
 * voyageur »), la photo du colis (URL signée 1 h) et le prénom du destinataire.
 *
 * <p>Ne montre jamais : un téléphone, un nom complet, le voyageur, un montant. Tout texte dynamique passe par
 * {@code th:text} (échappé). Jeton inconnu, mal formé, colis supprimé ou anonymisé, même page générique en 410 : on
 * ne distingue pas ces cas. Ni indexation ni cache ni référent : l'URL donne accès au colis. Les magasins viennent de
 * {@link TripStorePort} et le trajet de {@link TripPort} : ce paquet n'injecte aucun service d'un autre paquet.
 */
@Controller
public class ExternalParcelPageController {

    private static final String VIEW = "external/tracking";
    /** 32 octets en base64url sans remplissage ({@link ExternalParcelTokens#newToken}) : un autre format ne mène nulle part. */
    private static final Duration PHOTO_TTL = Duration.ofHours(1);
    private static final DateTimeFormatter STEP_FR = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final DateTimeFormatter STEP_EN = DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm",
            Locale.ENGLISH);

    private final ExternalParcelRepository parcels;
    private final ExternalParcelTimeline timeline;
    private final ExternalParcelsProperties properties;
    private final TripPort trips;
    private final TripStorePort stores;
    private final StorageService storage;
    private final MessagesResolver messagesResolver;

    public ExternalParcelPageController(ExternalParcelRepository parcels, ExternalParcelTimeline timeline,
                                        ExternalParcelsProperties properties, TripPort trips, TripStorePort stores,
                                        StorageService storage, MessagesResolver messagesResolver) {
        this.parcels = parcels;
        this.timeline = timeline;
        this.properties = properties;
        this.trips = trips;
        this.stores = stores;
        this.storage = storage;
        this.messagesResolver = messagesResolver;
    }

    /** Une étape de l'historique : libellé et heure locale du lieu de l'étape, fuseau nommé. */
    public record Step(String label, String at) {}

    /** Le lieu de retrait : magasin d'arrivée ; {@code null} côté modèle si le voyageur remet le colis lui-même. */
    public record Pickup(String name, String address, boolean open, String nextChange) {}

    @GetMapping("/c/{token}")
    public String page(@PathVariable String token, Model model, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
        response.setHeader("Referrer-Policy", "no-referrer");
        properties.requireEnabled();
        Messages messages = messagesResolver.forRequest();
        model.addAttribute("lang", messages.language().name().toLowerCase(Locale.ROOT));

        Optional<ExternalParcelEntity> found = ExternalParcelTokens.isWellFormed(token)
                ? parcels.findByPublicTokenHash(ExternalParcelTokens.hash(token)) : Optional.empty();
        if (found.isEmpty() || found.get().getAnonymizedAt() != null) {
            response.setStatus(HttpServletResponse.SC_GONE);
            model.addAttribute("valid", false);
            return VIEW;
        }
        ExternalParcelEntity parcel = found.get();
        model.addAttribute("valid", true);
        model.addAttribute("statusLabel", messages.get("externalparcel.page.status." + parcel.getStatus().name()));
        model.addAttribute("delivered", parcel.getStatus() == ExternalParcelStatus.DELIVERED);
        model.addAttribute("trackingNumber", parcel.getTrackingNumber());
        model.addAttribute("recipientFirstName", firstName(parcel.getRecipientName()));
        Optional<TripView> trip = trips.findForPublicPage(parcel.getAnnouncementId());
        model.addAttribute("steps", steps(parcel, messages, trip));
        model.addAttribute("photoUrl", photoUrlOf(parcel));
        model.addAttribute("appToken", token);
        model.addAttribute("downloadUrl", properties.appDownloadUrl());

        model.addAttribute("departureCity", trip.map(TripView::departureCity).orElse(null));
        model.addAttribute("arrivalCity", trip.map(TripView::arrivalCity).orElse(null));
        model.addAttribute("departureDate", trip.map(TripView::departureAt).map(at ->
                messages.get("externalparcel.page.departure", new LocalizedDate(at.toLocalDate()))).orElse(null));
        model.addAttribute("pickup", trip.map(TripView::arrivalStoreId).map(id -> stores.view(id, false))
                .map(ExternalParcelPageController::pickupOf).orElse(null));
        return VIEW;
    }

    /**
     * Les étapes, chacune à l'heure locale du lieu où elle se passe : ville de départ pour l'enregistrement, la remise
     * au voyageur et l'annulation ; ville d'arrivée pour l'arrivée et la livraison ; un retour à l'expéditeur après une
     * arrivée à l'heure d'arrivée, avant elle à l'heure de départ. Le lecteur (expéditeur ou destinataire, en Afrique
     * de l'Ouest ou en Europe) lit l'heure de chez lui, nommée (« heure de Dakar »). Fuseau inconnu : l'heure UTC,
     * dite comme telle, jamais une heure sans fuseau.
     */
    private List<Step> steps(ExternalParcelEntity parcel, Messages messages, Optional<TripView> trip) {
        DateTimeFormatter format = messages.language() == AppLanguage.EN ? STEP_EN : STEP_FR;
        List<ExternalParcelTimeline.Entry> entries = timeline.of(parcel.getId(), messages);
        Map<Side, Optional<TripPort.LocalZone>> zones = new EnumMap<>(Side.class);
        List<Step> steps = new ArrayList<>(entries.size());
        boolean arrived = false;
        for (ExternalParcelTimeline.Entry e : entries) {
            arrived |= ExternalParcelEventType.ARRIVED.name().equals(e.type());
            Side side = sideOf(e.type(), arrived);
            Optional<TripPort.LocalZone> zone = zones.computeIfAbsent(side,
                    s -> trips.knownZone(parcel.getAnnouncementId(), s));
            String city = trip.map(t -> side == Side.DEPARTURE ? t.departureCity() : t.arrivalCity()).orElse(null);
            steps.add(new Step(e.label(), localTime(e.at(), zone, city, format, messages)));
        }
        return steps;
    }

    /** Côté du trajet où l'étape a lieu ; un retour est au départ tant que le colis n'est pas arrivé. */
    static Side sideOf(String type, boolean arrivedBefore) {
        return switch (ExternalParcelEventType.valueOf(type)) {
            case ARRIVED, DELIVERED -> Side.ARRIVAL;
            case RETURNED -> arrivedBefore ? Side.ARRIVAL : Side.DEPARTURE;
            case CREATED, HANDED_TO_TRAVELER, CANCELLED -> Side.DEPARTURE;
        };
    }

    /**
     * Instant de l'étape (UTC en base) à l'heure du fuseau : « 19/12/2026 17:40 (heure de Paris) ». Fuseau qui n'est
     * pas sûrement celui de la ville (fuseau principal d'un pays qui en a plusieurs) ou ville inconnue : l'abréviation
     * du fuseau, « 19/12/2026 11:40 (EST) », jamais le nom d'une ville qui vivrait à une autre heure. Fuseau inconnu :
     * « 19/12/2026 16:40 UTC ».
     */
    static String localTime(LocalDateTime utc, Optional<TripPort.LocalZone> zone, String city,
                            DateTimeFormatter format, Messages messages) {
        if (zone.isEmpty()) {
            return messages.get("externalparcel.page.step.utc", utc.format(format));
        }
        ZonedDateTime local = utc.atZone(ZoneOffset.UTC).withZoneSameInstant(zone.get().zone());
        String at = local.format(format);
        if (!zone.get().cityTime() || city == null || city.isBlank()) {
            return messages.get("externalparcel.page.step.zone", at,
                    local.format(DateTimeFormatter.ofPattern("zzz", messages.locale())));
        }
        String name = city.trim();
        boolean elided = messages.language() == AppLanguage.FR && startsWithVowel(name);
        return messages.get(elided ? "externalparcel.page.step.local.elided" : "externalparcel.page.step.local",
                at, name);
    }

    /** « heure d'Abidjan », « heure de Dakar », « heure de Yaoundé » (le « y » consonne n'élide pas). */
    private static boolean startsWithVowel(String name) {
        char first = Character.toLowerCase(java.text.Normalizer.normalize(name.substring(0, 1),
                java.text.Normalizer.Form.NFD).charAt(0));
        return "aeiou".indexOf(first) >= 0;
    }

    private String photoUrlOf(ExternalParcelEntity parcel) {
        String key = parcel.getPhotoKey();
        return key == null || key.isBlank() ? null : storage.generatePresignedUrl(key, PHOTO_TTL);
    }

    private static Pickup pickupOf(StoreView store) {
        return new Pickup(store.name(), store.addressLabel(), store.openNow(), store.nextChangeLabel());
    }

    /** Premier mot du nom : la page ne dit jamais le nom complet. */
    static String firstName(String fullName) {
        if (fullName == null || fullName.isBlank()) {
            return null;
        }
        return fullName.trim().split("\\s+")[0];
    }
}

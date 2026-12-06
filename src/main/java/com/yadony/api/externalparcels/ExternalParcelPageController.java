package com.yadony.api.externalparcels;

import com.yadony.api.common.StorageService;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.LocalizedDate;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.company.dto.StoreView;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.externalparcels.port.TripPort.TripView;
import com.yadony.api.matching.TripStorePort;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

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
    private static final Pattern TOKEN_FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Duration PHOTO_TTL = Duration.ofHours(1);
    private static final DateTimeFormatter STEP_FR = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final DateTimeFormatter STEP_EN = DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm",
            Locale.ENGLISH);

    private final ExternalParcelRepository parcels;
    private final ExternalParcelEventRepository events;
    private final ExternalParcelsProperties properties;
    private final TripPort trips;
    private final TripStorePort stores;
    private final StorageService storage;
    private final MessagesResolver messagesResolver;

    public ExternalParcelPageController(ExternalParcelRepository parcels, ExternalParcelEventRepository events,
                                        ExternalParcelsProperties properties, TripPort trips, TripStorePort stores,
                                        StorageService storage, MessagesResolver messagesResolver) {
        this.parcels = parcels;
        this.events = events;
        this.properties = properties;
        this.trips = trips;
        this.stores = stores;
        this.storage = storage;
        this.messagesResolver = messagesResolver;
    }

    /** Une étape de l'historique : libellé et heure (UTC). */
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

        Optional<ExternalParcelEntity> found = TOKEN_FORMAT.matcher(token).matches()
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
        model.addAttribute("steps", steps(parcel, messages));
        model.addAttribute("photoUrl", photoUrlOf(parcel));
        model.addAttribute("appToken", token);
        model.addAttribute("downloadUrl", properties.appDownloadUrl());

        Optional<TripView> trip = trips.findForPublicPage(parcel.getAnnouncementId());
        model.addAttribute("departureCity", trip.map(TripView::departureCity).orElse(null));
        model.addAttribute("arrivalCity", trip.map(TripView::arrivalCity).orElse(null));
        model.addAttribute("departureDate", trip.map(TripView::departureAt).map(at ->
                messages.get("externalparcel.page.departure", new LocalizedDate(at.toLocalDate()))).orElse(null));
        model.addAttribute("pickup", trip.map(TripView::arrivalStoreId).map(id -> stores.view(id, false))
                .map(ExternalParcelPageController::pickupOf).orElse(null));
        return VIEW;
    }

    private List<Step> steps(ExternalParcelEntity parcel, Messages messages) {
        DateTimeFormatter format = messages.language() == AppLanguage.EN ? STEP_EN : STEP_FR;
        return events.findByExternalParcelIdOrderByOccurredAtAsc(parcel.getId()).stream()
                .map(e -> new Step(messages.get("externalparcel.page.event." + e.getType().name()),
                        e.getOccurredAt().format(format) + " UTC"))
                .toList();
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

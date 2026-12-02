package com.yadony.api.signalements;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.tracking.TrackingSide;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Signalement d'incidents depuis l'app (tout utilisateur authentifié) :
 * upload de captures d'écran puis création du signalement.
 */
@RestController
@RequestMapping("/reports")
public class ReportController {

    private final ReportService reportService;
    private final StoreParcelIssueService parcelIssueService;

    public ReportController(ReportService reportService, StoreParcelIssueService parcelIssueService) {
        this.reportService = reportService;
        this.parcelIssueService = parcelIssueService;
    }

    @PostMapping("/photos")
    public ResponseEntity<Map<String, String>> uploadPhoto(@RequestParam("file") MultipartFile file) {
        String key = reportService.uploadPhoto(requireFirebaseUid(), file);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("key", key));
    }

    /**
     * Problème constaté au guichet d'un magasin (spec §9). Le contrôle réel (magasinier du bon côté, société ou
     * porteur) est dans le service : tout compte authentifié peut appeler, seuls ceux qui ont un droit sur le colis
     * aboutissent.
     */
    @PostMapping("/parcel-issue")
    public ResponseEntity<Map<String, String>> parcelIssue(@Valid @RequestBody ParcelIssueRequest request) {
        StoreParcelIssueService.Outcome outcome = parcelIssueService.report(requireFirebaseUid(), request.bidId(),
                request.reason(), request.photoKey(), request.side());
        // 200 : un signalement ouvert identique existait déjà, c'est le sien.
        return ResponseEntity.status(outcome.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(Map.of("id", outcome.report().getId().toString()));
    }

    @PostMapping
    public ResponseEntity<Map<String, String>> create(@Valid @RequestBody CreateReportRequest request) {
        // Les motifs du guichet n'ont de sens qu'avec le contrôle du droit sur le colis : POST /reports/parcel-issue.
        if (request.reason() != null && request.reason().isParcelIssue()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "reason-not-applicable",
                    "problem.reason-not-applicable");
        }
        ReportEntity report = reportService.createReport(
                requireFirebaseUid(),
                request.targetType(),
                request.targetId(),
                request.reason(),
                request.description(),
                request.photoKeys(),
                request.screenRoute(),
                request.messageId());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Map.of("id", report.getId().toString()));
    }

    private String requireFirebaseUid() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            throw YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized", "problem.auth.token-required");
        }
        return (String) auth.getPrincipal();
    }

    /**
     * @param photoKey clé d'une photo déjà envoyée par {@code POST /reports/photos}, facultative
     * @param side     {@code DEPARTURE} ou {@code ARRIVAL}, facultatif (voir {@link StoreParcelIssueService})
     */
    public record ParcelIssueRequest(
            @NotNull UUID bidId,
            @NotNull ReportReason reason,
            @Size(max = 300) String photoKey,
            TrackingSide side
    ) {}

    public record CreateReportRequest(
            @NotNull ReportTargetType targetType,
            UUID targetId,
            @NotNull ReportReason reason,
            @Size(max = 4000) String description,
            @Size(max = ReportService.MAX_PHOTOS) List<String> photoKeys,
            /** Route de l'écran d'origine (scarabée), facultative, cible APP seulement. */
            @Size(max = ReportService.SCREEN_ROUTE_MAX_LENGTH) String screenRoute,
            /**
             * Identifiant Firestore du message signalé, cible MESSAGE seulement ({@code targetId}
             * est alors la conversation). Facultatif : sans lui, le message reste introuvable
             * côté admin et seules les actions « traité » et « rejeté » sont proposées.
             */
            @Size(max = ReportService.MESSAGE_ID_MAX_LENGTH) String messageId
    ) {}
}

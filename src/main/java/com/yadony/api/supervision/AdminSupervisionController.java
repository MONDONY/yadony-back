package com.yadony.api.supervision;

import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.supervision.dto.ExchangesResponse;
import com.yadony.api.supervision.dto.HistoryResponse;
import com.yadony.api.supervision.dto.SupervisionResponse;
import com.yadony.api.supervision.dto.UsageResponse;
import com.yadony.api.supervision.history.SupervisionHistory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/** Page « En direct » de la console : lecture seule, aucune action sur les services. */
@RestController
@RequestMapping(AdminSupervisionController.PATH)
public class AdminSupervisionController {

    static final String PATH = "/admin/supervision";

    private final SupervisionService supervision;
    private final SupervisionHistory history;

    public AdminSupervisionController(SupervisionService supervision, SupervisionHistory history) {
        this.supervision = supervision;
        this.history = history;
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('CONFIG_MANAGE')")
    public ResponseEntity<SupervisionResponse> snapshot() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(supervision.snapshot());
    }

    /**
     * Échanges ajoutés ou complétés depuis la dernière lecture.
     *
     * @param after      {@code revision} de la réponse précédente, 0 au premier appel
     * @param everything faux : actions et échecs ; vrai : aussi les lectures d'écran
     */
    @GetMapping("/exchanges")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('CONFIG_MANAGE')")
    public ResponseEntity<ExchangesResponse> exchanges(@RequestParam(defaultValue = "0") long after,
                                                       @RequestParam(defaultValue = "false") boolean everything) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(supervision.exchanges(after, everything));
    }

    /** Nombre d'appels de chaque service sur une période, 31 jours au plus. */
    @GetMapping("/usage")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('CONFIG_MANAGE')")
    public ResponseEntity<UsageResponse> usage(@RequestParam Instant from, @RequestParam Instant to) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(history.usage(from, to));
    }

    /**
     * Échanges enregistrés d'une période, par pages.
     *
     * @param service     seulement ceux qui sont passés par ce service
     * @param everything  aussi les lectures d'écran, gardées moins longtemps
     * @param failed      seulement ceux où quelque chose a échoué
     * @param oldestFirst ordre du rejeu ; sinon le plus récent d'abord
     * @param cursor      {@code next} de la page précédente
     */
    @GetMapping("/history")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('CONFIG_MANAGE')")
    public ResponseEntity<HistoryResponse> history(@RequestParam Instant from, @RequestParam Instant to,
                                                   @RequestParam(required = false) ObservedService service,
                                                   @RequestParam(defaultValue = "false") boolean everything,
                                                   @RequestParam(defaultValue = "false") boolean failed,
                                                   @RequestParam(defaultValue = "false") boolean oldestFirst,
                                                   @RequestParam(required = false) String cursor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(history.exchanges(from, to, service, everything, failed, oldestFirst, cursor));
    }
}

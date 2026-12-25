package com.yadony.api.supervision;

import com.yadony.api.supervision.dto.SupervisionResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Page « En direct » de la console : lecture seule, aucune action sur les services. */
@RestController
@RequestMapping(AdminSupervisionController.PATH)
public class AdminSupervisionController {

    static final String PATH = "/admin/supervision";

    private final SupervisionService supervision;

    public AdminSupervisionController(SupervisionService supervision) {
        this.supervision = supervision;
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('CONFIG_MANAGE')")
    public ResponseEntity<SupervisionResponse> snapshot() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(supervision.snapshot());
    }
}

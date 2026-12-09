package com.yadony.api.vitrine;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.vitrine.dto.TaglineRequest;
import com.yadony.api.vitrine.dto.VitrineResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** « Ma vitrine » du GP Pro : affiche de couverture et phrase d'accroche. Réservé aux GP Pro. */
@RestController
@RequestMapping("/me/vitrine")
public class VitrineController {

    private final VitrineService service;

    public VitrineController(VitrineService service) {
        this.service = service;
    }

    @GetMapping
    public VitrineResponse get(@AuthenticationPrincipal String firebaseUid) {
        return service.view(requireUid(firebaseUid));
    }

    /** Multipart : {@code file} (image, 5 Mo au plus) et {@code focalY} (0 = haut, 1 = bas ; 0,5 par défaut). */
    @PostMapping("/poster")
    public VitrineResponse submitPoster(@AuthenticationPrincipal String firebaseUid,
                                        @RequestParam(value = "file", required = false) MultipartFile file,
                                        @RequestParam(value = "focalY", required = false) Double focalY) {
        return service.submitPoster(requireUid(firebaseUid), file, focalY);
    }

    @PutMapping("/tagline")
    public VitrineResponse updateTagline(@AuthenticationPrincipal String firebaseUid,
                                         @RequestBody(required = false) TaglineRequest request) {
        return service.updateTagline(requireUid(firebaseUid), request == null ? null : request.tagline());
    }

    private static String requireUid(String firebaseUid) {
        if (firebaseUid == null || firebaseUid.isBlank()) {
            throw YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized",
                    "problem.auth.token-required");
        }
        return firebaseUid;
    }
}

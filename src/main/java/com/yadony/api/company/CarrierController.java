package com.yadony.api.company;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.dto.AssignedTripDetailResponse;
import com.yadony.api.company.dto.AssignedTripResponse;
import com.yadony.api.company.dto.CarrierAssignmentRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Porteur d'un trajet : la société l'associe ou le retire, le porteur voit les trajets qui lui sont confiés. */
@RestController
@PreAuthorize("hasRole('TRAVELER')")
public class CarrierController {

    private final CarrierAssignmentService service;
    private final CompanyCaller caller;

    public CarrierController(CarrierAssignmentService service, CompanyCaller caller) {
        this.service = service;
        this.caller = caller;
    }

    /** {@code {"carrierId": "..."}} associe ou change le porteur ; {@code {"carrierId": null}} le retire. */
    @PutMapping("/announcements/{id}/carrier")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void assign(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID id,
                       @RequestBody CarrierAssignmentRequest request) {
        service.assign(id, currentId(firebaseUid), request.carrierId());
    }

    /**
     * « Mes trajets assignés ». Servie dès que les magasins OU les écrans du porteur sont allumés (correctifs app,
     * point g) : la liste des porteurs (#805) ne dépend pas des magasins, l'app masque la ligne quand le détail répond
     * 404. Les deux éteints : 404 {@code announcement-not-found}, comme le détail.
     */
    @GetMapping("/me/carrier-assignments")
    public List<AssignedTripResponse> mine(@AuthenticationPrincipal String firebaseUid) {
        if (!service.storesEnabled() && !service.carrierUiEnabled()) {
            throw CarrierAssignmentService.tripNotFound();
        }
        return service.assignedTrips(currentId(firebaseUid));
    }

    /** Détail d'un trajet confié (écran 32) : colis sans nom, téléphone ni montant ; 404 si ce n'est pas le sien. */
    @GetMapping("/me/carrier-assignments/{announcementId}")
    public AssignedTripDetailResponse detail(@AuthenticationPrincipal String firebaseUid,
                                             @PathVariable UUID announcementId) {
        return service.assignedTrip(currentId(firebaseUid), announcementId);
    }

    private UUID currentId(String firebaseUid) {
        return caller.currentId(firebaseUid, () -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND,
                "user-not-found", "problem.user-not-found"));
    }
}

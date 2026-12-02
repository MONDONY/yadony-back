package com.yadony.api.company;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.dto.AssignedTripResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * « Mes trajets assignés » ({@code GET /me/carrier-assignments}) selon les drapeaux (correctifs app, point g, reprise) :
 * servie dès que les magasins OU les écrans du porteur sont allumés (la liste des porteurs de #805 ne dépend pas des
 * magasins) ; les deux éteints, 404 {@code announcement-not-found} comme le détail.
 */
class CarrierControllerFlagsTest {

    private final CarrierAssignmentService service = mock(CarrierAssignmentService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final UUID carrierId = UUID.randomUUID();
    private final List<AssignedTripResponse> trips = List.of();

    private CarrierController controller(boolean stores, boolean carrierUi) {
        when(service.storesEnabled()).thenReturn(stores);
        when(service.carrierUiEnabled()).thenReturn(carrierUi);
        when(users.findIdByFirebaseUid("uid")).thenReturn(Optional.of(carrierId));
        when(service.assignedTrips(carrierId)).thenReturn(trips);
        return new CarrierController(service, new CompanyCaller(users, CompanyProperties.defaults(carrierUi, stores)));
    }

    @Test
    void stores_off_carrier_ui_on_list_is_served() {
        assertThat(controller(false, true).mine("uid")).isSameAs(trips);
    }

    @Test
    void stores_on_carrier_ui_off_list_is_served() {
        assertThat(controller(true, false).mine("uid")).isSameAs(trips);
    }

    @Test
    void both_off_404_like_the_detail() {
        CarrierController controller = controller(false, false);

        assertThatThrownBy(() -> controller.mine("uid"))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.getErrorCode()).isEqualTo("announcement-not-found");
                });
        verify(service, never()).assignedTrips(any());
    }
}

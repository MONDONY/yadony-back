package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.PublicPriceGridResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class PublicPriceGridControllerTest {

    @Autowired MockMvc mockMvc;
    @MockBean PublicPriceGridService publicPriceGridService;
    @MockBean UserRepository userRepository;

    private static final UUID TRAVELER_ID = UUID.randomUUID();
    private static final String VIEWER_UID = "uid-viewer-public-grid";

    private static UsernamePasswordAuthenticationToken asRole(String role) {
        return new UsernamePasswordAuthenticationToken(
                VIEWER_UID, null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    @Test
    void servesTheDisplayedPricesWithoutTheNet() throws Exception {
        UUID viewerId = UUID.randomUUID();
        UserEntity viewer = mock(UserEntity.class);
        when(viewer.getId()).thenReturn(viewerId);
        when(userRepository.findByFirebaseUid(VIEWER_UID)).thenReturn(Optional.of(viewer));
        when(publicPriceGridService.getPublicGrid(TRAVELER_ID, viewerId)).thenReturn(new PublicPriceGridResponse(
                "EUR", true, List.of(new PublicPriceGridResponse.Item("Téléphone", new BigDecimal("40.00")))));

        mockMvc.perform(get("/travelers/{travelerId}/price-grid", TRAVELER_ID)
                        .with(authentication(asRole("SENDER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("EUR"))
                .andExpect(jsonPath("$.priceBeforeServiceFee").value(true))
                .andExpect(jsonPath("$.items[0].label").value("Téléphone"))
                .andExpect(jsonPath("$.items[0].unitPriceDisplay").value(40.00))
                .andExpect(jsonPath("$.items[0].unitPriceNet").doesNotExist());
    }

    @Test
    void notGpProOrBlocked_returns404() throws Exception {
        when(userRepository.findByFirebaseUid(VIEWER_UID)).thenReturn(Optional.empty());
        when(publicPriceGridService.getPublicGrid(eq(TRAVELER_ID), any()))
                .thenThrow(new YadonyBusinessException(HttpStatus.NOT_FOUND, "user-not-found", "Not Found", "x"));

        mockMvc.perform(get("/travelers/{travelerId}/price-grid", TRAVELER_ID)
                        .with(authentication(asRole("TRAVELER"))))
                .andExpect(status().isNotFound());
    }

    @Test
    void withoutRole_isRefused() throws Exception {
        mockMvc.perform(get("/travelers/{travelerId}/price-grid", TRAVELER_ID)
                        .with(authentication(asRole("GUEST"))))
                .andExpect(status().isForbidden());
    }
}

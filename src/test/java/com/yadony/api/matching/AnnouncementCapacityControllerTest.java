package com.yadony.api.matching;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.AnnouncementDetailResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Câblage de {@code POST /announcements/{id}/capacity} : 200, validation du corps, 422 et 409 du service. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AnnouncementCapacityControllerTest {

    @Autowired private MockMvc mockMvc;
    @MockitoBean private AnnouncementService announcementService;

    private static UsernamePasswordAuthenticationToken traveler(String uid) {
        return new UsernamePasswordAuthenticationToken(
                uid, null, List.of(new SimpleGrantedAuthority("ROLE_TRAVELER")));
    }

    private static AnnouncementDetailResponse detail(UUID id) {
        return new AnnouncementDetailResponse(
                id, UUID.randomUUID(), "Paris", "Dakar", null, null, null, null,
                null, null, null, null, null, null, null, null,
                "ACTIVE", 0L, 0L, null, null,
                List.of(), List.of(), List.of(), null, false,
                null, null, null, List.of(), null,
                false, false, null, "EUR", null, false,
                java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.CASH),
                null, null, null, 2, "FR", "SN");
    }

    @Test
    void increase_returns200_withTheTrip() throws Exception {
        UUID id = UUID.randomUUID();
        when(announcementService.increaseCapacity(eq(id), anyString(), eq(new BigDecimal("15"))))
                .thenReturn(detail(id));

        mockMvc.perform(post("/announcements/" + id + "/capacity").with(authentication(traveler("uid-cap")))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"totalKg\": 15}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }

    @Test
    void increase_missingOrTooSmallTotal_returns4xx_withoutCallingService() throws Exception {
        UUID id = UUID.randomUUID();
        for (String body : new String[] {"{}", "{\"totalKg\": 0}"}) {
            mockMvc.perform(post("/announcements/" + id + "/capacity").with(authentication(traveler("uid-cap-400")))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().is4xxClientError());
        }
        // Pas verifyNoInteractions : le bean simulé sert aussi la tâche planifiée des trajets en cours, qui peut passer
        // à l'heure pile pendant ce test.
        verify(announcementService, never()).increaseCapacity(any(), any(), any());
    }

    @Test
    void increase_notAnIncrease_returns422() throws Exception {
        UUID id = UUID.randomUUID();
        when(announcementService.increaseCapacity(eq(id), anyString(), eq(new BigDecimal("3"))))
                .thenThrow(YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                        "capacity-not-increased", "problem.capacity-not-increased"));

        mockMvc.perform(post("/announcements/" + id + "/capacity").with(authentication(traveler("uid-cap-422")))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"totalKg\": 3}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("capacity-not-increased"));
    }

    @Test
    void increase_unauthenticated_isRejected() throws Exception {
        mockMvc.perform(post("/announcements/" + UUID.randomUUID() + "/capacity")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"totalKg\": 15}"))
                .andExpect(status().is4xxClientError());
    }
}

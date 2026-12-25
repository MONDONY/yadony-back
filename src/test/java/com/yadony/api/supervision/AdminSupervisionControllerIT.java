package com.yadony.api.supervision;

import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCalls;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AdminSupervisionControllerIT {

    @Autowired MockMvc mockMvc;

    @BeforeEach
    @AfterEach
    void reset() {
        ServiceCalls.reset();
    }

    @Test
    void adminSeesServicesAndErrors() throws Exception {
        ServiceCalls.failure(ObservedService.STRIPE, 40, "502");

        mockMvc.perform(get("/admin/supervision")
                        .with(user("admin").authorities(() -> "ROLE_ADMIN", () -> "CONFIG_MANAGE")))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.services", hasSize(ObservedService.values().length)))
                .andExpect(jsonPath("$.services[?(@.service=='STRIPE')].state").value("UNSTABLE"))
                .andExpect(jsonPath("$.errors[0].service").value("STRIPE"))
                .andExpect(jsonPath("$.errors[0].code").value("502"))
                .andExpect(jsonPath("$.startedAt").exists());
    }

    @Test
    void refusedWithoutPermission() throws Exception {
        mockMvc.perform(get("/admin/supervision").with(user("admin").authorities(() -> "ROLE_ADMIN")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/admin/supervision").with(user("client").authorities(() -> "CONFIG_MANAGE")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/admin/supervision")).andExpect(status().is4xxClientError());
    }
}

package com.yadony.api.supervision;

import com.yadony.api.common.supervision.ExchangeKind;
import com.yadony.api.common.supervision.ExchangeTrace;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCalls;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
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
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping routes;
    @Autowired AsyncConfigurer async;

    @BeforeEach
    @AfterEach
    void reset() {
        ServiceCalls.reset();
        ExchangeTrace.reset();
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

    @Test
    void exchangesFollowARequestAndItsDeferredWork() throws Exception {
        ExchangeTrace.begin("req-1", "Dart/3.9");
        ExchangeTrace.finish("POST", "/announcements", 201, 40);
        CompletableFuture.runAsync(() -> ServiceCalls.success(ObservedService.NOTIFICATIONS, 3),
                async.getAsyncExecutor()).get();
        ExchangeTrace.clear();

        mockMvc.perform(get("/admin/supervision/exchanges")
                        .with(user("admin").authorities(() -> "ROLE_ADMIN", () -> "CONFIG_MANAGE")))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.revision").value(2))
                .andExpect(jsonPath("$.exchanges", hasSize(1)))
                .andExpect(jsonPath("$.exchanges[0].kind").value("TRIP_PUBLISHED"))
                .andExpect(jsonPath("$.exchanges[0].origin").value("TRAVELER_APP"))
                .andExpect(jsonPath("$.exchanges[0].result").value("DONE"))
                .andExpect(jsonPath("$.exchanges[0].steps[0].service").value("NOTIFICATIONS"))
                .andExpect(jsonPath("$.exchanges[0].steps[0].deferred").value(true));
        mockMvc.perform(get("/admin/supervision/exchanges?after=2")
                        .with(user("admin").authorities(() -> "ROLE_ADMIN", () -> "CONFIG_MANAGE")))
                .andExpect(jsonPath("$.exchanges", hasSize(0)));
        mockMvc.perform(get("/admin/supervision/exchanges").with(user("admin").authorities(() -> "ROLE_ADMIN")))
                .andExpect(status().isForbidden());
    }

    /** Une route renommée ferait disparaître son action de la console sans rien signaler. */
    @Test
    void everyActionRouteExists() {
        Set<String> existing = routes.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getMethodsCondition().getMethods().stream()
                        .flatMap(m -> info.getPatternValues().stream().map(p -> m + " " + p)))
                .collect(Collectors.toSet());
        assertThat(existing).containsAll(
                Arrays.stream(ExchangeKind.values()).flatMap(k -> k.routes().stream()).toList());
    }

    @Test
    void historyIsOffInTestsButItsContractHolds() throws Exception {
        var admin = user("admin").authorities(() -> "ROLE_ADMIN", () -> "CONFIG_MANAGE");
        String period = "?from=2030-01-01T10:00:00Z&to=2030-01-01T11:00:00Z";
        mockMvc.perform(get("/admin/supervision/usage" + period).with(admin))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.services", hasSize(0)));
        mockMvc.perform(get("/admin/supervision/history" + period + "&service=SMS&oldestFirst=true").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false));
        mockMvc.perform(get("/admin/supervision/usage?from=2030-01-02T10:00:00Z&to=2030-01-01T10:00:00Z").with(admin))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("supervision-invalid-period"));
        for (String path : new String[] {"usage", "history"}) {
            mockMvc.perform(get("/admin/supervision/" + path + period)
                    .with(user("admin").authorities(() -> "ROLE_ADMIN"))).andExpect(status().isForbidden());
        }
    }
}

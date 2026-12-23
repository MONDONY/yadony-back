package com.yadony.api.rewards.wheel;

import com.yadony.api.common.PageResponse;
import com.yadony.api.common.YadonyNotFoundException;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.dto.MyRewardResponse;
import com.yadony.api.rewards.wheel.dto.MyWheelsResponse;
import com.yadony.api.rewards.wheel.dto.WheelAgeConfirmationRequest;
import com.yadony.api.rewards.wheel.dto.WheelDisplayRequest;
import com.yadony.api.rewards.wheel.dto.WheelReminderRequest;
import com.yadony.api.rewards.wheel.dto.WheelRulesResponse;
import com.yadony.api.rewards.wheel.dto.WheelSpinRequest;
import com.yadony.api.rewards.wheel.dto.WheelSpinResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;

/**
 * La roue et les récompenses du compte connecté, toujours lu depuis le jeton. {@code POST .../spins} est limité
 * à 20 par minute et par compte ({@code RateLimitRule.WHEEL_SPIN}), les affichages et le rappel à 30
 * ({@code WHEEL_WRITE}).
 */
@RestController
@PreAuthorize("hasAnyRole('SENDER', 'TRAVELER')")
public class WheelController {

    private final WheelStateService stateService;
    private final WheelSpinService spinService;
    private final MyRewardsService rewardsService;
    private final WheelAgeService ageService;
    private final WheelReminderService reminderService;
    private final WheelDisplayService displayService;

    public WheelController(WheelStateService stateService, WheelSpinService spinService,
                           MyRewardsService rewardsService, WheelAgeService ageService,
                           WheelReminderService reminderService, WheelDisplayService displayService) {
        this.stateService = stateService;
        this.spinService = spinService;
        this.rewardsService = rewardsService;
        this.ageService = ageService;
        this.reminderService = reminderService;
        this.displayService = displayService;
    }

    @GetMapping("/me/wheels")
    public MyWheelsResponse wheels(Authentication auth) {
        return stateService.mine(auth.getName());
    }

    @PostMapping("/me/wheels/{wheel}/spins")
    public WheelSpinResponse spin(Authentication auth, @PathVariable String wheel,
                                  @Valid @RequestBody WheelSpinRequest request) {
        return spinService.spin(auth.getName(), kind(wheel), request.idempotencyKey());
    }

    @GetMapping("/me/wheels/{wheel}/rules")
    public WheelRulesResponse rules(Authentication auth, @PathVariable String wheel) {
        return stateService.rules(auth.getName(), kind(wheel));
    }

    /** 204, idempotent ; {@code adult: false} : 422 {@code wheel-age-required}, rien n'est enregistré. */
    @PutMapping("/me/wheels/age-confirmation")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void confirmAge(Authentication auth, @Valid @RequestBody WheelAgeConfirmationRequest request) {
        ageService.confirm(auth.getName(), request.adult());
    }

    /** Rappel « roue prête », éteint par défaut. 204, idempotent. */
    @PutMapping("/me/wheels/reminder")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reminder(Authentication auth, @Valid @RequestBody WheelReminderRequest request) {
        reminderService.setEnabled(auth.getName(), request.enabled());
    }

    /** Compte une fenêtre montrée et ce qu'elle est devenue ; 422 {@code wheel-display-invalid} avec {@code field}. */
    @PostMapping("/me/wheels/displays")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void display(Authentication auth, @RequestBody WheelDisplayRequest request) {
        displayService.record(auth.getName(), request.moment(), request.action());
    }

    @GetMapping("/me/rewards")
    public PageResponse<MyRewardResponse> rewards(Authentication auth,
                                                  @RequestParam(required = false) MyRewardResponse.Status status,
                                                  @RequestParam(defaultValue = "0") int page,
                                                  @RequestParam(defaultValue = "20") int size) {
        return rewardsService.list(auth.getName(), status, page, size);
    }

    private static WheelKind kind(String path) {
        return Arrays.stream(WheelKind.values()).filter(k -> k.path().equals(path)).findFirst()
                .orElseThrow(() -> new YadonyNotFoundException("Wheel not found: " + path));
    }
}

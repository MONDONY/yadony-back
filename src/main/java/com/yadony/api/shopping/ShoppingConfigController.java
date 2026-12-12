package com.yadony.api.shopping;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * État public du drapeau shopping, sous {@code /config} (public sans authentification, comme tout
 * {@code /config/**}, {@code SecurityConfig}). Lecture seule : l'app masque ou montre le choix « Je l'achète en ligne »
 * selon {@code enabled}, et lit les réglages qu'elle affiche ou applique à son choix de date : délai minimal entre la
 * livraison et le départ ({@code minDaysBeforeDeparture}), report maximal ({@code deferralMaxDays}), délai de retrait
 * d'un carton orphelin ({@code strayPickupDays}).
 */
@RestController
@RequestMapping("/config")
public class ShoppingConfigController {

    private final ShoppingProperties properties;

    public ShoppingConfigController(ShoppingProperties properties) {
        this.properties = properties;
    }

    @GetMapping("/shopping-enabled")
    public ResponseEntity<Map<String, Object>> get() {
        return ResponseEntity.ok(Map.of(
                "enabled", properties.enabled(),
                "minDaysBeforeDeparture", properties.minDaysBeforeDeparture(),
                "deferralMaxDays", properties.deferralMaxDays(),
                "strayPickupDays", properties.strayPickupDays()));
    }
}

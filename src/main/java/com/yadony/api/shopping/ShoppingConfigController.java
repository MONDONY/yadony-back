package com.yadony.api.shopping;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * État public du drapeau shopping, sous {@code /config} (public sans authentification, comme tout
 * {@code /config/**}, {@code SecurityConfig}). Lecture seule : l'app masque ou montre les parcours d'achat
 * selon {@code enabled}.
 */
@RestController
@RequestMapping("/config")
public class ShoppingConfigController {

    private final ShoppingProperties properties;

    public ShoppingConfigController(ShoppingProperties properties) {
        this.properties = properties;
    }

    @GetMapping("/shopping-enabled")
    public ResponseEntity<Map<String, Boolean>> get() {
        return ResponseEntity.ok(Map.of("enabled", properties.enabled()));
    }
}

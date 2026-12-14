package com.yadony.api.messaging;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.messaging.dto.VoiceMessageResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.UUID;

/**
 * Messages vocaux (YADO-2249).
 *
 * <p>Contrôleur séparé de {@link ConversationController}, comme {@link ConversationMediaController} :
 * ouvert à tout compte authentifié (hors invité, règle finale de SecurityConfig), le destinataire
 * d'un colis n'ayant pas à porter un rôle SENDER ou TRAVELER. L'autorisation réelle (participant,
 * politique de médias) est vérifiée par {@link ConversationVoiceService}.
 */
@RestController
@RequestMapping("/conversations")
@PreAuthorize("isAuthenticated()")
public class ConversationVoiceController {

    private static final MediaType AUDIO_MP4 = MediaType.parseMediaType("audio/mp4");

    private final ConversationVoiceService voiceService;
    private final UserRepository userRepository;

    public ConversationVoiceController(ConversationVoiceService voiceService, UserRepository userRepository) {
        this.voiceService = voiceService;
        this.userRepository = userRepository;
    }

    // POST /conversations/{id}/voice — multipart : file, durationMs (+ replyToId optionnel) → 201 {messageId}
    @PostMapping(path = "/{id}/voice", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<VoiceMessageResponse> sendVoice(
            @AuthenticationPrincipal String firebaseUid,
            @PathVariable UUID id,
            @RequestPart("file") MultipartFile file,
            @RequestParam("durationMs") int durationMs,
            @RequestParam(value = "replyToId", required = false) String replyToId) {
        UserEntity sender = resolve(firebaseUid);
        String messageId = voiceService.sendVoice(id, sender, file, durationMs, replyToId);
        return ResponseEntity.status(HttpStatus.CREATED).body(new VoiceMessageResponse(messageId));
    }

    // GET /conversations/{id}/messages/{messageId}/voice
    @GetMapping("/{id}/messages/{messageId}/voice")
    public ResponseEntity<byte[]> getVoice(
            @AuthenticationPrincipal String firebaseUid,
            @PathVariable UUID id,
            @PathVariable String messageId) {
        UserEntity user = resolve(firebaseUid);
        byte[] bytes = voiceService.loadVoice(id, user.getId(), messageId);
        return ResponseEntity.ok()
                .contentType(AUDIO_MP4)
                // Un vocal ne change jamais sous un même identifiant : même cache que les photos.
                .cacheControl(ConversationMediaController.IMAGE_CACHE)
                .body(bytes);
    }

    private UserEntity resolve(String firebaseUid) {
        if (firebaseUid == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.auth.user-not-found");
        }
        return userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found",
                        "problem.auth.user-not-found"));
    }
}

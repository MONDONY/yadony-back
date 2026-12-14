package com.yadony.api.common;

import com.yadony.api.common.media.MediaPurpose;
import com.yadony.api.common.media.MediaUploadEntity;
import com.yadony.api.common.media.MediaUploadRepository;
import com.yadony.api.config.PlatformSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("StorageService — messages vocaux (YADO-2249)")
class StorageServiceMessagingVoiceTest {

    static final int TWO_MIB = 2 * 1024 * 1024;

    @Mock private MediaUploadRepository uploads;
    @Mock private PlatformSettingsService settings;
    @Mock private S3Client s3Client;
    @Mock private S3Presigner s3Presigner;

    private StorageService storageService;

    @BeforeEach
    void setUp() throws Exception {
        storageService = new StorageService(s3Client, s3Presigner, new ImageProcessingService(), uploads, settings);
        var field = StorageService.class.getDeclaredField("bucket");
        field.setAccessible(true);
        field.set(storageService, "test-bucket");
        lenient().when(settings.photoUploadDailyQuota()).thenReturn(60);
    }

    /** Fichier MP4/M4A : taille de boîte (4 octets), « ftyp », marque « M4A », puis du remplissage. */
    static byte[] m4a(int totalSize) {
        byte[] bytes = new byte[totalSize];
        byte[] head = {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'M', '4', 'A', ' '};
        System.arraycopy(head, 0, bytes, 0, Math.min(head.length, totalSize));
        return bytes;
    }

    static MockMultipartFile voice(String contentType, byte[] bytes) {
        return new MockMultipartFile("file", "voice.m4a", contentType, bytes);
    }

    private static void assertInvalidVoice(Throwable e) {
        assertThat(e).isInstanceOfSatisfying(YadonyBusinessException.class, b -> {
            assertThat(b.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(b.getErrorCode()).isEqualTo("invalid-voice");
        });
    }

    @Test
    @DisplayName("validateVoiceUpload : un M4A valide est accepté, 2 Mio pile compris")
    void validateVoiceUpload_acceptsM4a() {
        assertThatCode(() -> storageService.validateVoiceUpload(voice("audio/mp4", m4a(4096))))
                .doesNotThrowAnyException();
        assertThatCode(() -> storageService.validateVoiceUpload(voice("audio/x-m4a", m4a(TWO_MIB))))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("validateVoiceUpload : fichier vide → 422 invalid-voice")
    void validateVoiceUpload_rejectsEmpty() {
        assertThatThrownBy(() -> storageService.validateVoiceUpload(voice("audio/mp4", new byte[0])))
                .satisfies(StorageServiceMessagingVoiceTest::assertInvalidVoice);
    }

    @Test
    @DisplayName("validateVoiceUpload : 2 Mio + 1 octet → 422 invalid-voice")
    void validateVoiceUpload_rejectsTooLarge() {
        assertThatThrownBy(() -> storageService.validateVoiceUpload(voice("audio/mp4", m4a(TWO_MIB + 1))))
                .satisfies(StorageServiceMessagingVoiceTest::assertInvalidVoice);
    }

    @Test
    @DisplayName("validateVoiceUpload : octets 4 à 7 différents de « ftyp » → 422 invalid-voice")
    void validateVoiceUpload_rejectsContentWithoutFtyp() {
        byte[] spoofed = m4a(4096);
        spoofed[4] = 'x';
        assertThatThrownBy(() -> storageService.validateVoiceUpload(voice("audio/mp4", spoofed)))
                .satisfies(StorageServiceMessagingVoiceTest::assertInvalidVoice);
        assertThatThrownBy(() -> storageService.validateVoiceUpload(voice("audio/mp4", "%PDF-1.7 pas un audio".getBytes())))
                .satisfies(StorageServiceMessagingVoiceTest::assertInvalidVoice);
    }

    @Test
    @DisplayName("validateVoiceUpload : fichier de moins de 8 octets → 422 invalid-voice")
    void validateVoiceUpload_rejectsTooShortToValidate() {
        assertThatThrownBy(() -> storageService.validateVoiceUpload(voice("audio/mp4", new byte[]{0, 0, 0, 0x20, 'f', 't'})))
                .satisfies(StorageServiceMessagingVoiceTest::assertInvalidVoice);
    }

    @Test
    @DisplayName("validateVoiceUpload : type déclaré hors audio MP4 → 422 invalid-voice")
    void validateVoiceUpload_rejectsOtherDeclaredType() {
        assertThatThrownBy(() -> storageService.validateVoiceUpload(voice("image/jpeg", m4a(4096))))
                .satisfies(StorageServiceMessagingVoiceTest::assertInvalidVoice);
        assertThatThrownBy(() -> storageService.validateVoiceUpload(voice(null, m4a(4096))))
                .satisfies(StorageServiceMessagingVoiceTest::assertInvalidVoice);
    }

    @Test
    @DisplayName("storeMessagingVoice : clé _voice.m4a sous le préfixe, type audio/mp4, octets tels quels")
    void storeMessagingVoice_writesTheFileAsIs() throws Exception {
        byte[] bytes = m4a(5000);
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

        String key = storageService.storeMessagingVoice("messaging/conv_1/", "AbC123", bytes, UUID.randomUUID());

        assertThat(key).isEqualTo("messaging/conv_1/AbC123_voice.m4a");
        ArgumentCaptor<PutObjectRequest> req = ArgumentCaptor.forClass(PutObjectRequest.class);
        ArgumentCaptor<RequestBody> body = ArgumentCaptor.forClass(RequestBody.class);
        verify(s3Client).putObject(req.capture(), body.capture());
        assertThat(req.getValue().key()).isEqualTo(key);
        assertThat(req.getValue().contentType()).isEqualTo("audio/mp4");
        assertThat(req.getValue().contentLength()).isEqualTo(5000L);
        try (var in = body.getValue().contentStreamProvider().newStream()) {
            assertThat(in.readAllBytes()).isEqualTo(bytes);
        }
    }

    @Test
    @DisplayName("storeMessagingVoice : préfixe hors liste blanche → 400, rien n'est écrit")
    void storeMessagingVoice_rejectsUnknownPrefix() {
        assertThatThrownBy(() -> storageService.storeMessagingVoice("evil/", "x", m4a(100), UUID.randomUUID()))
                .isInstanceOf(YadonyBusinessException.class);
        verifyNoInteractions(s3Client);
    }

    @Test
    @DisplayName("storeMessagingVoice : quota journalier atteint → 429, aucun putObject")
    void storeMessagingVoice_quotaReached_is429() {
        UUID owner = UUID.randomUUID();
        when(uploads.countByOwnerIdAndPurposeNotAndCreatedAtAfter(eq(owner), eq(MediaPurpose.TRACKING), any()))
                .thenReturn(60L);

        assertThatThrownBy(() -> storageService.storeMessagingVoice("messaging/conv_1/", "AbC123", m4a(100), owner))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        verifyNoInteractions(s3Client);
    }

    @Test
    @DisplayName("storeMessagingVoice : inscrit au registre MESSAGING avec sa taille réelle")
    void storeMessagingVoice_recordsUpload() {
        UUID owner = UUID.randomUUID();
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

        storageService.storeMessagingVoice("messaging/conv_1/", "AbC123", m4a(7000), owner);

        ArgumentCaptor<MediaUploadEntity> row = ArgumentCaptor.forClass(MediaUploadEntity.class);
        verify(uploads).saveAndFlush(row.capture());
        assertThat(row.getValue().getObjectKey()).isEqualTo("messaging/conv_1/AbC123_voice.m4a");
        assertThat(row.getValue().getOwnerId()).isEqualTo(owner);
        assertThat(row.getValue().getPurpose()).isEqualTo(MediaPurpose.MESSAGING);
        assertThat(row.getValue().getSizeBytes()).isEqualTo(7000L);
    }

    @Test
    @DisplayName("storeMessagingVoice : échec R2 → la réservation du registre est supprimée et l'erreur remonte")
    void storeMessagingVoice_putFails_releasesReservation() {
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().message("boom").build());

        assertThatThrownBy(() -> storageService.storeMessagingVoice(
                "messaging/conv_1/", "AbC123", m4a(100), UUID.randomUUID()))
                .isInstanceOf(S3Exception.class);
        verify(uploads).delete(any(MediaUploadEntity.class));
    }
}

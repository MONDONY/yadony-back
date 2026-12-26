package com.yadony.api.config;

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sans réglage, firebase-admin attend sans fin (délai 0). Un Firebase muet bloquerait alors les fils du
 * pool {@code @Async} un par un, notifications et paiements compris.
 */
@DisplayName("FirebaseConfig : délais des appels sortants")
class FirebaseTimeoutsTest {

    @Test
    @DisplayName("connexion 5 s, lecture 15 s")
    void callsAreBounded() {
        GoogleCredentials credentials = GoogleCredentials.create(
                new AccessToken("test", new Date(System.currentTimeMillis() + 60_000)));

        FirebaseOptions options = FirebaseConfig.options(credentials);

        assertThat(options.getConnectTimeout()).isEqualTo(5_000);
        assertThat(options.getReadTimeout()).isEqualTo(15_000);
    }
}

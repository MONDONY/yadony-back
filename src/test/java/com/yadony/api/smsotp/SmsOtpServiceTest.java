package com.yadony.api.smsotp;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.FirebaseContactService.DeletionOutcome;
import com.yadony.api.auth.FirebaseContactService.PhoneHolder;
import com.yadony.api.auth.PhoneOwnershipService;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.notifications.InvalidSmsRecipientException;
import com.yadony.api.notifications.SmsService;
import com.yadony.api.notifications.TwilioVerifyService;
import com.yadony.api.notifications.TwilioVerifyService.VerifyUnavailableException;
import com.google.firebase.auth.AuthErrorCode;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.UserRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("SmsOtpService — tests unitaires")
class SmsOtpServiceTest {

    @Mock private SmsOtpRepository smsOtpRepository;
    @Mock private PasswordEncoder passwordEncoder;
    @Mock private SmsService smsService;
    // Instance réelle et non un mock : ces seuils sont la règle métier vérifiée
    // ici. Un mock renverrait 0 partout et ferait passer les tests contre des
    // valeurs choisies par le test au lieu de celles de la production.
    @org.mockito.Spy private SmsOtpProperties properties = new SmsOtpProperties();
    @Mock private FirebaseAuth firebaseAuth;
    @Mock private UserRepository userRepository;
    @Mock private FirebaseContactService firebaseContact;
    @Mock private AuditService auditService;
    @Mock private Environment environment;
    // Mock muet par défaut : handles() rend faux, donc tous les tests historiques restent
    // sur la route SMS classique. Seul le groupe « Twilio Verify » l'active.
    @Mock private TwilioVerifyService twilioVerify;
    // Instance réelle et non un mock : messagesResolver.forRequest().get("sms.otp", ...)
    // doit lire le vrai RequestContextHolder posé par TestMessages, pas un mock muet.
    private final MessagesResolver messagesResolver = TestMessages.resolver();
    // Le rattachement délègue à une vraie instance, construite sur les mêmes mocks : la
    // règle de libération des numéros fantômes est vérifiée ici, de bout en bout.
    @Mock private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private PhoneOwnershipService phoneOwnership() {
        return new PhoneOwnershipService(firebaseContact, userRepository, auditService, transactionManager);
    }

    private static final String PHONE = "+221701234567";

    private SmsOtpService newService() {
        when(environment.getActiveProfiles()).thenReturn(new String[] {"test"});
        return new SmsOtpService(smsOtpRepository, passwordEncoder, smsService, properties,
                firebaseAuth, userRepository, firebaseContact, auditService, environment, messagesResolver,
                twilioVerify, phoneOwnership());
    }

    @AfterEach
    void clearRequestLanguage() {
        TestMessages.clearRequest();
    }

    @Nested
    @DisplayName("sendOtp")
    class SendOtp {

        @Test
        @DisplayName("succès — sauvegarde token et envoie SMS, texte français exact, sans configuration")
        void success() {
            SmsOtpService service = newService();
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(smsService.isEnabled()).thenReturn(true);

            var result = service.sendOtp(PHONE);

            assertThat(result).isNotNull();
            verify(smsOtpRepository).save(argThat(e ->
                    PHONE.equals(e.getPhoneNumber()) && "$2a$10$hashed".equals(e.getCodeHash())));
            verify(smsService).sendOrThrow(eq(PHONE), argThat(msg ->
                    msg.matches("Votre code Yadony est : \\d{6}\\. Valable 10 minutes\\.")));
        }

        @Test
        @DisplayName("succès — Accept-Language: en envoie le texte anglais")
        void success_english() {
            TestMessages.requestWithAcceptLanguage("en");
            SmsOtpService service = newService();
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(smsService.isEnabled()).thenReturn(true);

            service.sendOtp(PHONE);

            verify(smsService).sendOrThrow(eq(PHONE), argThat(msg ->
                    msg.matches("Your Yadony code is: \\d{6}\\. Valid for 10 minutes\\.")));
        }

        @Test
        @DisplayName("numéro refusé par le transporteur → 422 invalid-phone-number, pas de « code envoyé » fantôme")
        void invalidRecipient_throws422() {
            // Sentry YADONY-BACK-STAGING-2 : Twilio refusait le numéro (21211), SmsService
            // l'avalait en log.error et l'utilisateur voyait « code envoyé » sans jamais rien
            // recevoir. L'exception métier fait aussi rollback de la ligne OTP.
            SmsOtpService service = newService();
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(smsService.isEnabled()).thenReturn(true);
            doThrow(new InvalidSmsRecipientException(21211)).when(smsService).sendOrThrow(eq(PHONE), anyString());

            assertThatThrownBy(() -> service.sendOtp(PHONE))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        assertThat(((YadonyBusinessException) e).getStatus())
                                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(((YadonyBusinessException) e).getErrorCode())
                                .isEqualTo("invalid-phone-number");
                    });
        }

        @Test
        @DisplayName("transporteur en panne (Twilio suspendu, route refusée) → 503 sms-otp-disabled, repli email")
        void carrierFailure_throws503_smsOtpDisabled() {
            // Sentry YADONY-BACK-PROD-G, 08/11/2026 : compte Twilio suspendu (401) et route
            // refusée (21612) avalés par SmsService, l'app annonçait « code envoyé ». Le code
            // d'erreur est celui des SMS coupés, que l'application sait déjà afficher.
            SmsOtpService service = newService();
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(smsService.isEnabled()).thenReturn(true);
            doThrow(new com.yadony.api.notifications.SmsDeliveryException("HTTP 401"))
                    .when(smsService).sendOrThrow(eq(PHONE), anyString());

            assertThatThrownBy(() -> service.sendOtp(PHONE))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(ex.getErrorCode()).isEqualTo("sms-otp-disabled");
                        assertThat(ex.getMessage()).contains("e-mail");
                    });
        }

        @Test
        @DisplayName("un renvoi passe après le premier code (2 par fenêtre de 5 min)")
        void onePreviousSendStillAllowsAResend() {
            // Budget abaissé de 5 à 2 le 08/11/2026 (pompage, compte Twilio suspendu) :
            // le premier code et un renvoi, chaque SMS étant facturé.
            SmsOtpService service = newService();
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(1L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(smsService.isEnabled()).thenReturn(true);

            assertThat(service.sendOtp(PHONE)).isNotNull();
            verify(smsService).sendOrThrow(eq(PHONE), anyString());
        }

        @Test
        @DisplayName("429 — 2 envois ou plus dans la fenêtre de 5 min")
        void rateLimitExceeded() {
            SmsOtpService service = newService();
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(2L);

            assertThatThrownBy(() -> service.sendOtp(PHONE))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

            verify(smsOtpRepository, never()).save(any());
            verify(smsService, never()).sendOrThrow(any(), any());
        }

        @Test
        @DisplayName("staging n'est pas un poste de dev : SMS coupés → 503, jamais de code relayé en log")
        void stagingIsNotDev() {
            // L'ancienne condition « pas prod » classait staging comme dev : le code OTP à six
            // chiffres partait en clair dans Loki et Sentry à côté du numéro de vrais testeurs.
            Environment stagingEnvironment = mock(Environment.class);
            when(stagingEnvironment.getActiveProfiles()).thenReturn(new String[] {"staging"});
            SmsOtpService service = new SmsOtpService(smsOtpRepository, passwordEncoder, smsService,
                    properties, firebaseAuth, userRepository, firebaseContact, auditService, stagingEnvironment, messagesResolver,
                    twilioVerify, phoneOwnership());
            when(smsService.isEnabled()).thenReturn(false);

            assertThatThrownBy(() -> service.sendOtp(PHONE))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("sms-otp-disabled"));
            verify(smsOtpRepository, never()).save(any());
        }

        @Test
        @DisplayName("503 — SMS désactivé en prod (flag pas encore activé alors que l'écran reste accessible)")
        void smsDisabledInProd() {
            Environment prodEnvironment = mock(Environment.class);
            when(prodEnvironment.getActiveProfiles()).thenReturn(new String[] {"prod"});
            SmsOtpService service = new SmsOtpService(smsOtpRepository, passwordEncoder, smsService,
                    properties, firebaseAuth, userRepository, firebaseContact, auditService, prodEnvironment,
                    messagesResolver, twilioVerify, phoneOwnership());
            when(smsService.isEnabled()).thenReturn(false);

            assertThatThrownBy(() -> service.sendOtp(PHONE))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

            verify(smsOtpRepository, never()).countByPhoneSince(any(), any());
            verify(smsOtpRepository, never()).save(any());
            verify(smsService, never()).sendOrThrow(any(), any());
        }

        @Test
        @DisplayName("succès — SMS désactivé en dev/test (repli log, pas de blocage)")
        void smsDisabledInDevStillSucceeds() {
            SmsOtpService service = newService();
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(smsService.isEnabled()).thenReturn(false);

            var result = service.sendOtp(PHONE);

            assertThat(result).isNotNull();
            verify(smsService).sendOrThrow(eq(PHONE), anyString());
        }
    }

    @Nested
    @DisplayName("verifyOtp")
    class VerifyOtp {

        private SmsOtpEntity validToken() {
            SmsOtpEntity t = new SmsOtpEntity();
            t.setPhoneNumber(PHONE);
            t.setCodeHash("$2a$10$hash");
            t.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5));
            t.setAttempts(0);
            return t;
        }

        private void givenValidOtp() {
            when(smsOtpRepository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(PHONE))
                    .thenReturn(Optional.of(validToken()));
            when(passwordEncoder.matches("123456", "$2a$10$hash")).thenReturn(true);
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        }

        @Test
        @DisplayName("succès — numéro déjà rattaché à un UID Firebase existant (SDK natif ou passage précédent)")
        void success_existingFirebaseUser_reusesUid() throws Exception {
            SmsOtpService service = newService();
            givenValidOtp();
            UserRecord existing = mock(UserRecord.class);
            when(existing.getUid()).thenReturn("native-phone-uid");
            when(firebaseAuth.getUserByPhoneNumber(PHONE)).thenReturn(existing);
            when(firebaseAuth.createCustomToken("native-phone-uid", Map.of("otp_channel", "sms")))
                    .thenReturn("firebase-custom-token");

            String result = service.verifyOtp(PHONE, "123456");

            assertThat(result).isEqualTo("firebase-custom-token");
            verify(firebaseAuth, never()).createUser(any());
        }

        @Test
        @DisplayName("succès — numéro tout neuf, crée un UID Firebase avant de minter le token")
        void success_newNumber_createsFirebaseUser() throws Exception {
            SmsOtpService service = newService();
            givenValidOtp();
            FirebaseAuthException notFound = mock(FirebaseAuthException.class);
            when(notFound.getAuthErrorCode()).thenReturn(AuthErrorCode.USER_NOT_FOUND);
            when(firebaseAuth.getUserByPhoneNumber(PHONE)).thenThrow(notFound);
            UserRecord created = mock(UserRecord.class);
            when(created.getUid()).thenReturn("new-uid");
            when(firebaseAuth.createUser(any(UserRecord.CreateRequest.class))).thenReturn(created);
            when(firebaseAuth.createCustomToken("new-uid", Map.of("otp_channel", "sms")))
                    .thenReturn("firebase-token-new-user");

            String result = service.verifyOtp(PHONE, "123456");

            assertThat(result).isEqualTo("firebase-token-new-user");
        }

        @Test
        @DisplayName("succès — course concurrente : createUser échoue (déjà créé entre-temps), relit l'UID gagnant")
        void success_raceOnCreate_reReadsWinningUid() throws Exception {
            SmsOtpService service = newService();
            givenValidOtp();
            FirebaseAuthException notFound = mock(FirebaseAuthException.class);
            when(notFound.getAuthErrorCode()).thenReturn(AuthErrorCode.USER_NOT_FOUND);
            FirebaseAuthException alreadyExists = mock(FirebaseAuthException.class);
            when(alreadyExists.getAuthErrorCode()).thenReturn(AuthErrorCode.PHONE_NUMBER_ALREADY_EXISTS);
            UserRecord winning = mock(UserRecord.class);
            when(winning.getUid()).thenReturn("winning-uid");

            when(firebaseAuth.getUserByPhoneNumber(PHONE))
                    .thenThrow(notFound)
                    .thenReturn(winning);
            when(firebaseAuth.createUser(any(UserRecord.CreateRequest.class))).thenThrow(alreadyExists);
            when(firebaseAuth.createCustomToken("winning-uid", Map.of("otp_channel", "sms")))
                    .thenReturn("firebase-token-race");

            String result = service.verifyOtp(PHONE, "123456");

            assertThat(result).isEqualTo("firebase-token-race");
            verify(firebaseAuth, times(2)).getUserByPhoneNumber(PHONE);
        }

        @Test
        @DisplayName("500 — getUserByPhoneNumber échoue avec une erreur autre que USER_NOT_FOUND")
        void unexpectedErrorOnLookup_throws500() throws Exception {
            SmsOtpService service = newService();
            givenValidOtp();
            FirebaseAuthException unexpected = mock(FirebaseAuthException.class);
            when(unexpected.getAuthErrorCode()).thenReturn(AuthErrorCode.CERTIFICATE_FETCH_FAILED);
            when(firebaseAuth.getUserByPhoneNumber(PHONE)).thenThrow(unexpected);

            assertThatThrownBy(() -> service.verifyOtp(PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        }

        @Test
        @DisplayName("500 — createUser échoue avec une erreur autre que PHONE_NUMBER_ALREADY_EXISTS")
        void unexpectedErrorOnCreate_throws500() throws Exception {
            SmsOtpService service = newService();
            givenValidOtp();
            FirebaseAuthException notFound = mock(FirebaseAuthException.class);
            when(notFound.getAuthErrorCode()).thenReturn(AuthErrorCode.USER_NOT_FOUND);
            when(firebaseAuth.getUserByPhoneNumber(PHONE)).thenThrow(notFound);
            FirebaseAuthException unexpected = mock(FirebaseAuthException.class);
            when(unexpected.getAuthErrorCode()).thenReturn(AuthErrorCode.UID_ALREADY_EXISTS);
            when(firebaseAuth.createUser(any(UserRecord.CreateRequest.class))).thenThrow(unexpected);

            assertThatThrownBy(() -> service.verifyOtp(PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        }

        @Test
        @DisplayName("400 — aucun token non utilisé")
        void noTokenFound() {
            SmsOtpService service = newService();
            when(smsOtpRepository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(PHONE))
                    .thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.verifyOtp(PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        @DisplayName("429 — le budget d'essais survit au renvoi d'un nouveau code")
        void attemptsBudgetSurvivesResend() {
            SmsOtpService service = newService();
            when(smsOtpRepository.sumAttemptsByPhoneSince(eq(PHONE), any())).thenReturn(5L);

            assertThatThrownBy(() -> service.verifyOtp(PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            verify(smsOtpRepository, never())
                    .findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(any());
        }

        @Test
        @DisplayName("429 — trop de tentatives échouées")
        void tooManyAttempts() {
            SmsOtpService service = newService();
            SmsOtpEntity token = validToken();
            token.setAttempts(5);
            when(smsOtpRepository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(PHONE))
                    .thenReturn(Optional.of(token));

            assertThatThrownBy(() -> service.verifyOtp(PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        }

        @Test
        @DisplayName("400 — token expiré")
        void tokenExpired() {
            SmsOtpService service = newService();
            SmsOtpEntity token = validToken();
            token.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
            when(smsOtpRepository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(PHONE))
                    .thenReturn(Optional.of(token));

            assertThatThrownBy(() -> service.verifyOtp(PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        @Test
        @DisplayName("400 — code BCrypt invalide, incrémente attempts")
        void invalidCode() {
            SmsOtpService service = newService();
            SmsOtpEntity token = validToken();
            when(smsOtpRepository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(PHONE))
                    .thenReturn(Optional.of(token));
            when(passwordEncoder.matches("000000", "$2a$10$hash")).thenReturn(false);

            assertThatThrownBy(() -> service.verifyOtp(PHONE, "000000"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.BAD_REQUEST);

            // Incrément hors de la transaction de l'appelant, que l'exception annule.
            verify(smsOtpRepository).incrementAttempts(token.getId());
            verify(smsOtpRepository, never()).save(any());
        }

        @Test
        @DisplayName("succès — retourne null si firebaseAuth non disponible (mode test)")
        void firebaseAuth_null_returnsNull() {
            when(environment.getActiveProfiles()).thenReturn(new String[] {"test"});
            SmsOtpService serviceWithoutFirebase = new SmsOtpService(
                    smsOtpRepository, passwordEncoder, smsService, properties, null,
                    userRepository, firebaseContact, auditService, environment, null, twilioVerify, phoneOwnership());
            givenValidOtp();

            String result = serviceWithoutFirebase.verifyOtp(PHONE, "123456");

            assertThat(result).isNull();
        }

        @Test
        @DisplayName("500 — FirebaseAuthException lors de createCustomToken")
        void firebaseAuthException_onCreateCustomToken() throws Exception {
            SmsOtpService service = newService();
            givenValidOtp();
            UserRecord existing = mock(UserRecord.class);
            when(existing.getUid()).thenReturn("uid");
            when(firebaseAuth.getUserByPhoneNumber(PHONE)).thenReturn(existing);
            doThrow(mock(FirebaseAuthException.class))
                    .when(firebaseAuth).createCustomToken("uid", Map.of("otp_channel", "sms"));

            assertThatThrownBy(() -> service.verifyOtp(PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    @Nested
    @DisplayName("attachPhoneToAccount")
    class AttachPhone {

        private static final String UID = "uid-inscrit-par-email";

        private SmsOtpEntity validToken() {
            SmsOtpEntity t = new SmsOtpEntity();
            t.setPhoneNumber(PHONE);
            t.setCodeHash("$2a$10$hash");
            t.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5));
            t.setAttempts(0);
            return t;
        }

        private void givenValidOtp() {
            when(smsOtpRepository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(PHONE))
                    .thenReturn(Optional.of(validToken()));
            when(passwordEncoder.matches("123456", "$2a$10$hash")).thenReturn(true);
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        }

        private UserEntity account() {
            UserEntity u = new UserEntity();
            u.setFirebaseUid(UID);
            org.springframework.test.util.ReflectionTestUtils.setField(u, "id", java.util.UUID.randomUUID());
            return u;
        }

        @Test
        @DisplayName("compte sans numéro + code valide → écrit le numéro dans Firebase")
        void attach_success() {
            SmsOtpService service = newService();
            when(userRepository.findByFirebaseUid(UID)).thenReturn(Optional.of(account()));
            givenValidOtp();
            when(firebaseContact.getContact(UID)).thenReturn(FirebaseContactService.Contact.EMPTY);
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.empty());

            when(firebaseContact.issueSessionToken(UID)).thenReturn("session-token");

            String sessionToken = service.attachPhoneToAccount(UID, PHONE, "123456");

            verify(firebaseContact).updatePhone(UID, PHONE);
            // Firebase révoque la session à l'écriture : le client reçoit de quoi la rouvrir (FLUTTER-4C)
            assertThat(sessionToken).isEqualTo("session-token");
            verify(auditService).log(eq("USER"), any(), eq("USER_PHONE_ATTACHED"), any(), any());
        }

        @Test
        @DisplayName("numéro rattaché → UserPhoneAttachedEvent publié (rattrapage des réceptions)")
        void attach_success_publishesPhoneAttachedEvent() {
            SmsOtpService service = newService();
            org.springframework.context.ApplicationEventPublisher publisher =
                    org.mockito.Mockito.mock(org.springframework.context.ApplicationEventPublisher.class);
            service.setEventPublisher(publisher);
            UserEntity account = account();
            when(userRepository.findByFirebaseUid(UID)).thenReturn(Optional.of(account));
            givenValidOtp();
            when(firebaseContact.getContact(UID)).thenReturn(FirebaseContactService.Contact.EMPTY);
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.empty());

            service.attachPhoneToAccount(UID, PHONE, "123456");

            verify(publisher).publishEvent(new com.yadony.api.auth.events.UserPhoneAttachedEvent(account.getId()));
        }

        @Test
        @DisplayName("numéro déjà défini → aucun événement")
        void attach_phoneAlreadySet_publishesNothing() {
            SmsOtpService service = newService();
            org.springframework.context.ApplicationEventPublisher publisher =
                    org.mockito.Mockito.mock(org.springframework.context.ApplicationEventPublisher.class);
            service.setEventPublisher(publisher);
            when(userRepository.findByFirebaseUid(UID)).thenReturn(Optional.of(account()));
            givenValidOtp();
            when(firebaseContact.getContact(UID)).thenReturn(
                    new FirebaseContactService.Contact("+221700000000", null));

            assertThatThrownBy(() -> service.attachPhoneToAccount(UID, PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class);
            verify(publisher, never()).publishEvent(any(Object.class));
        }

        @Test
        @DisplayName("code faux → aucune écriture : la preuve de possession est exigée")
        void attach_wrongCode_writesNothing() {
            SmsOtpService service = newService();
            when(userRepository.findByFirebaseUid(UID)).thenReturn(Optional.of(account()));
            when(smsOtpRepository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(PHONE))
                    .thenReturn(Optional.of(validToken()));
            when(passwordEncoder.matches("000000", "$2a$10$hash")).thenReturn(false);

            assertThatThrownBy(() -> service.attachPhoneToAccount(UID, PHONE, "000000"))
                    .isInstanceOf(YadonyBusinessException.class);

            verify(firebaseContact, never()).updatePhone(anyString(), anyString());
        }

        @Test
        @DisplayName("compte portant déjà un numéro → 409, pas de remplacement")
        void attach_phoneAlreadySet_conflict() {
            SmsOtpService service = newService();
            when(userRepository.findByFirebaseUid(UID)).thenReturn(Optional.of(account()));
            givenValidOtp();
            when(firebaseContact.getContact(UID)).thenReturn(
                    new FirebaseContactService.Contact("+221700000000", null));

            assertThatThrownBy(() -> service.attachPhoneToAccount(UID, PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("phone-already-set");
                    });
            verify(firebaseContact, never()).updatePhone(anyString(), anyString());
        }

        // ── YADONY-FLUTTER-PROD-Y : numéro porté par un autre compte Firebase ──────────

        private static final String OTHER_UID = "uid-porteur-du-numero";

        private PhoneHolder phoneOnlyHolder() {
            return new PhoneHolder(OTHER_UID, null, java.util.Set.of("phone"));
        }

        private UserEntity holderRow(UserStatus status, boolean anonymized) {
            UserEntity u = new UserEntity();
            u.setFirebaseUid(OTHER_UID);
            u.setStatus(status);
            org.springframework.test.util.ReflectionTestUtils.setField(u, "id", java.util.UUID.randomUUID());
            if (anonymized) {
                u.setDeletedAt(LocalDateTime.now(ZoneOffset.UTC).minusDays(1));
            }
            return u;
        }

        private UserEntity givenAccountWithoutPhone() {
            UserEntity me = account();
            when(userRepository.findByFirebaseUid(UID)).thenReturn(Optional.of(me));
            givenValidOtp();
            when(firebaseContact.getContact(UID)).thenReturn(FirebaseContactService.Contact.EMPTY);
            return me;
        }

        private void assertConflict(SmsOtpService service, String expectedCode) {
            assertThatThrownBy(() -> service.attachPhoneToAccount(UID, PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo(expectedCode);
                    });
            verify(firebaseContact, never()).deleteAccount(anyString());
            verify(firebaseContact, never()).clearPhone(anyString());
            verify(firebaseContact, never()).updatePhone(anyString(), anyString());
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> reclaimAuditPayload() {
            org.mockito.ArgumentCaptor<Map<String, Object>> payload = org.mockito.ArgumentCaptor.forClass(Map.class);
            verify(auditService).log(eq("USER"), any(), eq("USER_PHONE_RECLAIMED"), any(), payload.capture());
            return payload.getValue();
        }

        @Test
        @DisplayName("fantôme sans ligne users (inscription abandonnée) → supprimé puis numéro rattaché, audit sans numéro")
        void attach_phantomWithoutUserRow_isReclaimed() {
            SmsOtpService service = newService();
            UserEntity me = givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID)).thenReturn(Optional.empty());
            when(firebaseContact.deleteAccount(OTHER_UID)).thenReturn(DeletionOutcome.DELETED);
            when(firebaseContact.issueSessionToken(UID)).thenReturn("session-token");

            String token = service.attachPhoneToAccount(UID, PHONE, "123456");

            assertThat(token).isEqualTo("session-token");
            org.mockito.InOrder order = inOrder(firebaseContact);
            order.verify(firebaseContact).deleteAccount(OTHER_UID);
            order.verify(firebaseContact).updatePhone(UID, PHONE);
            verify(firebaseContact, never()).clearPhone(anyString());
            Map<String, Object> payload = reclaimAuditPayload();
            assertThat(payload)
                    .containsEntry("releasedFirebaseUid", OTHER_UID)
                    .containsEntry("holderAccount", "NONE")
                    .containsEntry("releaseMethod", "FIREBASE_USER_DELETED");
            // Aucune valeur ni clé ne porte le numéro : audit_log est immuable.
            assertThat(payload.values()).doesNotContain(PHONE);
            assertThat(payload.toString()).doesNotContain(PHONE).doesNotContain("701234567");
            verify(auditService).log(eq("USER"), eq(me.getId()), eq("USER_PHONE_ATTACHED"), eq(me.getId()), any());
            // La trace de libération part dans sa propre transaction (survit à un échec qui suit).
            verify(transactionManager).getTransaction(argThat(def ->
                    def.getPropagationBehavior() == org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW));
        }

        @Test
        @DisplayName("fantôme d'un compte anonymisé (deleted_at posé, suppression Firebase ratée) → récupéré")
        void attach_phantomOfAnonymizedAccount_isReclaimed() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            UserEntity anonymized = holderRow(UserStatus.PENDING_DELETION, true);
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID)).thenReturn(Optional.of(anonymized));
            when(firebaseContact.deleteAccount(OTHER_UID)).thenReturn(DeletionOutcome.DELETED);

            service.attachPhoneToAccount(UID, PHONE, "123456");

            verify(firebaseContact).updatePhone(UID, PHONE);
            assertThat(reclaimAuditPayload())
                    .containsEntry("holderAccount", "ANONYMIZED")
                    .containsEntry("releasedUserId", anonymized.getId());
        }

        @Test
        @DisplayName("fantôme impossible à supprimer → numéro retiré du fantôme, puis rattaché")
        void attach_phantomDeleteFails_clearsPhoneInstead() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID)).thenReturn(Optional.empty());
            when(firebaseContact.deleteAccount(OTHER_UID)).thenReturn(DeletionOutcome.FAILED);
            when(firebaseContact.clearPhone(OTHER_UID)).thenReturn(true);

            service.attachPhoneToAccount(UID, PHONE, "123456");

            verify(firebaseContact).updatePhone(UID, PHONE);
            assertThat(reclaimAuditPayload()).containsEntry("releaseMethod", "PHONE_CLEARED");
        }

        @Test
        @DisplayName("fantôme ni supprimable ni modifiable → 503 phone-release-failed, rien rattaché")
        void attach_phantomCannotBeReleased_503() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID)).thenReturn(Optional.empty());
            when(firebaseContact.deleteAccount(OTHER_UID)).thenReturn(DeletionOutcome.FAILED);
            when(firebaseContact.clearPhone(OTHER_UID)).thenReturn(false);

            assertThatThrownBy(() -> service.attachPhoneToAccount(UID, PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(ex.getErrorCode()).isEqualTo("phone-release-failed");
                    });
            verify(firebaseContact, never()).updatePhone(anyString(), anyString());
            verify(auditService, never()).log(any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("2e écriture refusée une fois → nouvel essai qui aboutit")
        void attach_afterReclaim_secondWriteRetried() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID)).thenReturn(Optional.empty());
            when(firebaseContact.deleteAccount(OTHER_UID)).thenReturn(DeletionOutcome.DELETED);
            doThrow(new YadonyBusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "firebase-error", "Firebase Error", "x"))
                    .doNothing()
                    .when(firebaseContact).updatePhone(UID, PHONE);

            service.attachPhoneToAccount(UID, PHONE, "123456");

            verify(firebaseContact, times(2)).updatePhone(UID, PHONE);
            verify(auditService).log(eq("USER"), any(), eq("USER_PHONE_ATTACHED"), any(), any());
        }

        @Test
        @DisplayName("2e écriture refusée deux fois → 503 phone-attach-failed, pas d'audit de rattachement ni de jeton")
        void attach_afterReclaim_secondWriteFailsTwice_503() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID)).thenReturn(Optional.empty());
            when(firebaseContact.deleteAccount(OTHER_UID)).thenReturn(DeletionOutcome.DELETED);
            doThrow(new YadonyBusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "firebase-error", "Firebase Error", "x"))
                    .when(firebaseContact).updatePhone(UID, PHONE);

            assertThatThrownBy(() -> service.attachPhoneToAccount(UID, PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(ex.getErrorCode()).isEqualTo("phone-attach-failed");
                    });
            verify(firebaseContact, times(2)).updatePhone(UID, PHONE);
            // La libération est tracée (transaction indépendante), le rattachement non.
            reclaimAuditPayload();
            verify(auditService, never()).log(any(), any(), eq("USER_PHONE_ATTACHED"), any(), any());
            verify(firebaseContact, never()).issueSessionToken(anyString());
        }

        @Test
        @DisplayName("sans libération, un refus Firebase n'est pas réessayé (comportement inchangé)")
        void attach_noReclaim_writeFailure_propagates() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.empty());
            doThrow(new YadonyBusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "firebase-error", "Firebase Error", "x"))
                    .when(firebaseContact).updatePhone(UID, PHONE);

            assertThatThrownBy(() -> service.attachPhoneToAccount(UID, PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("firebase-error"));
            verify(firebaseContact, times(1)).updatePhone(UID, PHONE);
        }

        @Test
        @DisplayName("compte en cours de suppression (PENDING_DELETION) → 409 phone-pending-deletion, rien supprimé")
        void attach_holderPendingDeletion_conflict() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID))
                    .thenReturn(Optional.of(holderRow(UserStatus.PENDING_DELETION, false)));

            assertConflict(service, "phone-pending-deletion");
        }

        @Test
        @DisplayName("message 409 phone-pending-deletion : explique comment annuler la suppression")
        void attach_holderPendingDeletion_detail() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID))
                    .thenReturn(Optional.of(holderRow(UserStatus.PENDING_DELETION, false)));

            assertThatThrownBy(() -> service.attachPhoneToAccount(UID, PHONE, "123456"))
                    .hasMessageContaining("Connectez-vous avec ce numéro pour annuler la suppression");
        }

        @Test
        @DisplayName("vrai compte Yadony actif → 409 phone-already-exists, jamais supprimé")
        void attach_holderActive_conflict() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID))
                    .thenReturn(Optional.of(holderRow(UserStatus.ACTIVE, false)));

            assertConflict(service, "phone-already-exists");
        }

        @Test
        @DisplayName("compte suspendu (ligne non supprimée) → 409 phone-already-exists")
        void attach_holderSuspended_conflict() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID))
                    .thenReturn(Optional.of(holderRow(UserStatus.SUSPENDED, false)));

            assertConflict(service, "phone-already-exists");
        }

        @Test
        @DisplayName("message 409 phone-already-exists : oriente vers la connexion ou le support")
        void attach_holderActive_detail() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(phoneOnlyHolder()));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID))
                    .thenReturn(Optional.of(holderRow(UserStatus.ACTIVE, false)));

            assertThatThrownBy(() -> service.attachPhoneToAccount(UID, PHONE, "123456"))
                    .hasMessageContaining("contactez le support pour regrouper vos comptes");
        }

        @Test
        @DisplayName("fantôme avec e-mail (sans ligne users) → 409 phone-already-exists, jamais supprimé")
        void attach_holderWithEmail_conflict() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(
                    new PhoneHolder(OTHER_UID, "awa@example.com", java.util.Set.of("phone", "password"))));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID)).thenReturn(Optional.empty());

            assertConflict(service, "phone-already-exists");
        }

        @Test
        @DisplayName("fantôme connecté avec Google (sans e-mail exposé) → 409 phone-already-exists")
        void attach_holderWithGoogle_conflict() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(
                    new PhoneHolder(OTHER_UID, null, java.util.Set.of("phone", "google.com"))));
            when(userRepository.findByFirebaseUidIncludingDeleted(OTHER_UID))
                    .thenReturn(Optional.of(holderRow(UserStatus.ACTIVE, true)));

            assertConflict(service, "phone-already-exists");
        }

        @Test
        @DisplayName("le porteur est l'utilisateur courant → pas de libération, écriture directe")
        void attach_holderIsCurrentUser_noReclaim() {
            SmsOtpService service = newService();
            givenAccountWithoutPhone();
            when(firebaseContact.findPhoneHolder(PHONE)).thenReturn(Optional.of(
                    new PhoneHolder(UID, null, java.util.Set.of("phone"))));

            service.attachPhoneToAccount(UID, PHONE, "123456");

            verify(firebaseContact, never()).deleteAccount(anyString());
            verify(userRepository, never()).findByFirebaseUidIncludingDeleted(anyString());
            verify(firebaseContact).updatePhone(UID, PHONE);
            verify(auditService, never()).log(any(), any(), eq("USER_PHONE_RECLAIMED"), any(), any());
        }

        @Test
        @DisplayName("compte inconnu → 404")
        void attach_unknownAccount_404() {
            SmsOtpService service = newService();
            when(userRepository.findByFirebaseUid(UID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.attachPhoneToAccount(UID, PHONE, "123456"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }
    }

    @Nested
    @DisplayName("longueur du SMS OTP")
    class SmsLength {

        /**
         * Alphabet GSM 03.38 de base (simplifié aux caractères latins usuels) : tant que
         * le texte n'en sort pas, un SMS reste encodé en 7 bits et tient dans 160
         * caractères (contre 70 en UCS-2 dès qu'un seul caractère en sort, un accent par
         * exemple). Les deux textes ne doivent pas changer de classe d'encodage par
         * rapport à l'ancien texte français (déjà sans accent).
         */
        private static final String GSM7_BASIC =
                "@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞ ÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡"
                        + "ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñü à";

        private boolean isGsm7(String text) {
            return text.chars().allMatch(c -> GSM7_BASIC.indexOf(c) >= 0);
        }

        @Test
        @DisplayName("français — texte inchangé, GSM-7, un seul segment (<=160)")
        void french_staysGsm7SingleSegment() {
            String text = TestMessages.fr().get("sms.otp", "123456");

            assertThat(text).isEqualTo("Votre code Yadony est : 123456. Valable 10 minutes.");
            assertThat(isGsm7(text)).as("le texte français doit rester encodable en GSM-7").isTrue();
            assertThat(text.length()).as("longueur du SMS français").isLessThanOrEqualTo(160);
        }

        @Test
        @DisplayName("anglais — GSM-7, un seul segment (<=160), même classe que le français")
        void english_sameLengthClassAsFrench() {
            String fr = TestMessages.fr().get("sms.otp", "123456");
            String en = TestMessages.en().get("sms.otp", "123456");

            assertThat(en).isEqualTo("Your Yadony code is: 123456. Valid for 10 minutes.");
            assertThat(isGsm7(en)).as("le texte anglais doit rester encodable en GSM-7").isTrue();
            assertThat(en.length()).as("longueur du SMS anglais").isLessThanOrEqualTo(160);
            // Même classe d'encodage (GSM-7) et même classe de segmentation (1 segment
            // <=160 caractères GSM-7) que le français : ni l'un ni l'autre ne bascule
            // en UCS-2 (limite 70) ni en SMS multipart (limite 153/segment).
            assertThat(isGsm7(fr)).isEqualTo(isGsm7(en));
            assertThat(fr.length() <= 160).isEqualTo(en.length() <= 160);
        }
    }

    /**
     * Numéros +1 : les opérateurs américains bloquent les SMS de notre numéro local non
     * enregistré A2P 10DLC (un testeur de Houston ne recevait jamais son code, 27/09). Twilio
     * Verify génère, envoie et contrôle le code ; yadony garde la ligne pour ses budgets.
     */
    @Nested
    @DisplayName("Twilio Verify (+1)")
    class ViaTwilioVerify {

        private static final String US_PHONE = "+17135550123";

        private SmsOtpEntity usToken() {
            SmsOtpEntity t = new SmsOtpEntity();
            t.setPhoneNumber(US_PHONE);
            t.setCodeHash("$2a$10$random");
            t.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5));
            t.setAttempts(0);
            return t;
        }

        @Test
        @DisplayName("envoi — passe par Verify dans la langue de la requête, jamais par un SMS classique")
        void send_usesVerify() {
            TestMessages.requestWithAcceptLanguage("en");
            SmsOtpService service = newService();
            when(smsService.isEnabled()).thenReturn(true);
            when(twilioVerify.handles(US_PHONE)).thenReturn(true);
            when(smsOtpRepository.countByPhoneSince(eq(US_PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$random");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            assertThat(service.sendOtp(US_PHONE)).isNotNull();

            verify(twilioVerify).start(eq(US_PHONE), anyString(), any());
            verify(smsService, never()).sendOrThrow(any(), any());
            // La ligne est gardée : elle porte le budget anti-spam et le budget de tentatives.
            verify(smsOtpRepository).save(argThat(e -> US_PHONE.equals(e.getPhoneNumber())));
        }

        @Test
        @DisplayName("envoi — la ligne ne porte pas un code à 6 chiffres devinable")
        void send_storesNoGuessableCode() {
            SmsOtpService service = newService();
            when(smsService.isEnabled()).thenReturn(true);
            when(twilioVerify.handles(US_PHONE)).thenReturn(true);
            when(smsOtpRepository.countByPhoneSince(eq(US_PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$random");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            service.sendOtp(US_PHONE);

            verify(passwordEncoder).encode(argThat(raw -> !raw.toString().matches("\\d{6}")));
        }

        @Test
        @DisplayName("envoi — numéro refusé par Verify → 422 invalid-phone-number")
        void send_invalidRecipient() {
            SmsOtpService service = newService();
            when(smsService.isEnabled()).thenReturn(true);
            when(twilioVerify.handles(US_PHONE)).thenReturn(true);
            when(smsOtpRepository.countByPhoneSince(eq(US_PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$random");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            doThrow(new InvalidSmsRecipientException(60200)).when(twilioVerify).start(eq(US_PHONE), anyString(), any());

            assertThatThrownBy(() -> service.sendOtp(US_PHONE))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getErrorCode())
                    .isEqualTo("invalid-phone-number");
        }

        @Test
        @DisplayName("envoi — Verify en panne → 503 sms-otp-unavailable, pas de « code envoyé » fantôme")
        void send_verifyDown() {
            SmsOtpService service = newService();
            when(smsService.isEnabled()).thenReturn(true);
            when(twilioVerify.handles(US_PHONE)).thenReturn(true);
            when(smsOtpRepository.countByPhoneSince(eq(US_PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$random");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            doThrow(new VerifyUnavailableException()).when(twilioVerify).start(eq(US_PHONE), anyString(), any());

            assertThatThrownBy(() -> service.sendOtp(US_PHONE))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        assertThat(((YadonyBusinessException) e).getStatus())
                                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(((YadonyBusinessException) e).getErrorCode())
                                .isEqualTo("sms-otp-unavailable");
                    });
        }

        @Test
        @DisplayName("SMS coupés (dev) → reste en local même pour un +1, pour que le code soit relayé")
        void smsDisabled_staysLocal() {
            SmsOtpService service = newService();
            when(smsService.isEnabled()).thenReturn(false);
            when(smsOtpRepository.countByPhoneSince(eq(US_PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            service.sendOtp(US_PHONE);

            verify(twilioVerify, never()).start(any(), any(), any());
            verify(smsService).sendOrThrow(eq(US_PHONE), anyString());
        }

        @Test
        @DisplayName("vérification — code approuvé par Twilio → consommé, sans BCrypt")
        void check_approved() {
            SmsOtpService service = newService();
            SmsOtpEntity token = usToken();
            when(smsService.isEnabled()).thenReturn(true);
            when(twilioVerify.handles(US_PHONE)).thenReturn(true);
            when(smsOtpRepository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(US_PHONE))
                    .thenReturn(Optional.of(token));
            when(twilioVerify.check(US_PHONE, "482913")).thenReturn(true);
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            service.consumeOtp(US_PHONE, "482913");

            assertThat(token.getUsedAt()).isNotNull();
            verify(passwordEncoder, never()).matches(any(), any());
        }

        @Test
        @DisplayName("vérification — code refusé par Twilio → 400 et une tentative décomptée")
        void check_rejected_countsAttempt() {
            SmsOtpService service = newService();
            SmsOtpEntity token = usToken();
            when(smsService.isEnabled()).thenReturn(true);
            when(twilioVerify.handles(US_PHONE)).thenReturn(true);
            when(smsOtpRepository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(US_PHONE))
                    .thenReturn(Optional.of(token));
            when(twilioVerify.check(US_PHONE, "000000")).thenReturn(false);

            assertThatThrownBy(() -> service.consumeOtp(US_PHONE, "000000"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getErrorCode())
                    .isEqualTo("phone-otp-invalid");
            verify(smsOtpRepository).incrementAttempts(token.getId());
            assertThat(token.getUsedAt()).isNull();
        }

        @Test
        @DisplayName("vérification — Verify en panne → 503, la tentative n'est pas décomptée")
        void check_verifyDown() {
            SmsOtpService service = newService();
            SmsOtpEntity token = usToken();
            when(smsService.isEnabled()).thenReturn(true);
            when(twilioVerify.handles(US_PHONE)).thenReturn(true);
            when(smsOtpRepository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(US_PHONE))
                    .thenReturn(Optional.of(token));
            when(twilioVerify.check(US_PHONE, "482913")).thenThrow(new VerifyUnavailableException());

            assertThatThrownBy(() -> service.consumeOtp(US_PHONE, "482913"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            verify(smsOtpRepository, never()).incrementAttempts(any());
        }
    }

    /**
     * API SMS Retriever : Android ne remet le SMS à l'app que s'il contient son empreinte.
     * Le code se remplit alors sans que l'utilisateur ouvre Messages, où iOS et Android
     * rangent les codes d'expéditeurs inconnus hors de la liste principale.
     */
    @Nested
    @DisplayName("empreinte Android (SMS Retriever)")
    class AndroidAppHash {

        private static final String DEBUG_HASH = "QR5XSgGkFEN";
        private static final String PLAY_HASH = "Ab+/Cd12Ef3";

        private void givenSendable() {
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(smsService.isEnabled()).thenReturn(true);
        }

        @Test
        @DisplayName("les empreintes configurées suivent le texte, sur une ligne à part")
        void appendsConfiguredHashes() {
            properties.setAndroidAppHashes(java.util.List.of(PLAY_HASH, DEBUG_HASH));
            SmsOtpService service = newService();
            givenSendable();

            service.sendOtp(PHONE);

            verify(smsService).sendOrThrow(eq(PHONE), argThat(msg -> msg.matches(
                    "Votre code Yadony est : \\d{6}\\. Valable 10 minutes\\.\n"
                            + java.util.regex.Pattern.quote(PLAY_HASH + " " + DEBUG_HASH))));
        }

        @Test
        @DisplayName("sans empreinte configurée, le SMS reste inchangé")
        void noHash_unchangedText() {
            SmsOtpService service = newService();
            givenSendable();

            service.sendOtp(PHONE);

            verify(smsService).sendOrThrow(eq(PHONE), argThat(msg ->
                    msg.matches("Votre code Yadony est : \\d{6}\\. Valable 10 minutes\\.")));
        }

        @Test
        @DisplayName("une valeur mal copiée est écartée, les bonnes restent")
        void invalidHashesAreDropped() {
            properties.setAndroidAppHashes(java.util.List.of(" " + DEBUG_HASH + " ", "trop-court", "", DEBUG_HASH));

            assertThat(properties.getAndroidAppHashes()).containsExactly(DEBUG_HASH);
            assertThat(properties.getRejectedAndroidAppHashes()).containsExactly("trop-court");
        }

        @Test
        @DisplayName("SMS Retriever exige au plus 140 octets : tenu avec deux empreintes, dans les deux langues")
        void fitsRetrieverLimitWithTwoHashes() {
            java.util.List<String> hashes = java.util.List.of(PLAY_HASH, DEBUG_HASH);
            for (String text : java.util.List.of(
                    TestMessages.fr().get("sms.otp", "123456"),
                    TestMessages.en().get("sms.otp", "123456"))) {
                String sms = SmsOtpService.withAppHashes(text, hashes);
                assertThat(sms.getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                        .as(sms).isLessThanOrEqualTo(140);
            }
        }

        @Test
        @DisplayName("Twilio Verify (+1) reçoit la première empreinte en AppHash")
        void verifyRouteGetsFirstHash() {
            properties.setAndroidAppHashes(java.util.List.of(PLAY_HASH, DEBUG_HASH));
            SmsOtpService service = newService();
            String usPhone = "+17135550123";
            when(smsService.isEnabled()).thenReturn(true);
            when(twilioVerify.handles(usPhone)).thenReturn(true);
            when(smsOtpRepository.countByPhoneSince(eq(usPhone), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$random");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            service.sendOtp(usPhone);

            verify(twilioVerify).start(eq(usPhone), anyString(), eq(PLAY_HASH));
        }
    }

    /**
     * Demande du propriétaire (08/11/2026) : un compte qui demande des codes pour plusieurs
     * numéros différents est suspendu automatiquement, et le back-office alerté.
     */
    @Nested
    @DisplayName("sendOtp — compte qui vise plusieurs numéros")
    class NumberHopping {

        private static final String UID = "uid-hopper";
        private final org.springframework.context.ApplicationEventPublisher publisher =
                mock(org.springframework.context.ApplicationEventPublisher.class);

        private SmsOtpService trackedService() {
            SmsOtpService service = newService();
            service.setEventPublisher(publisher);
            when(smsService.isEnabled()).thenReturn(true);
            lenient().when(smsOtpRepository.countByPhoneSince(anyString(), any())).thenReturn(0L);
            lenient().when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            lenient().when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            return service;
        }

        @Test
        @DisplayName("deux numéros (une faute de frappe) → codes envoyés, aucune suspension")
        void twoNumbers_allowed() {
            SmsOtpService service = trackedService();

            service.sendOtp("+33600000001", UID);
            service.sendOtp("+33600000002", UID);
            service.sendOtp("+33600000002", UID); // renvoi du même numéro : ne compte pas

            verify(smsService, times(3)).sendOrThrow(anyString(), anyString());
            verifyNoInteractions(publisher);
        }

        @Test
        @DisplayName("3e numéro différent → 403 account-suspended, événement de suspension, aucun SMS")
        void thirdNumber_suspends() {
            SmsOtpService service = trackedService();
            service.sendOtp("+33600000001", UID);
            service.sendOtp("+33600000002", UID);

            assertThatThrownBy(() -> service.sendOtp("+33600000003", UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("account-suspended");
                    });

            verify(publisher).publishEvent(new SmsOtpNumberHoppingEvent(UID, 3, 3));
            verify(smsService, never()).sendOrThrow(eq("+33600000003"), anyString());
        }

        @Test
        @DisplayName("compte réactivé par l'admin → repart de zéro, pas resuspendu à la demande suivante")
        void reactivatedAccount_startsFromZero() {
            SmsOtpService service = trackedService();
            service.sendOtp("+33600000001", UID);
            service.sendOtp("+33600000002", UID);
            assertThatThrownBy(() -> service.sendOtp("+33600000003", UID))
                    .isInstanceOf(YadonyBusinessException.class);

            // L'admin clique « Réactiver » : le compte redemande un code pour son numéro.
            assertThat(service.sendOtp("+33600000004", UID)).isNotNull();

            verify(publisher, times(1)).publishEvent(any(SmsOtpNumberHoppingEvent.class));
            verify(smsService).sendOrThrow(eq("+33600000004"), anyString());
        }

        @Test
        @DisplayName("les demandes refusées comptent aussi (numéros inconnus en mode « inscrits »)")
        void refusedRequestsCount() {
            properties.setRegisteredNumbersOnly(true);
            SmsOtpService service = trackedService();
            when(firebaseContact.findUidByPhone(anyString())).thenReturn(Optional.empty());
            when(userRepository.findByFirebaseUid(UID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.sendOtp("+2250100000001", UID)).hasMessageContaining("e-mail");
            assertThatThrownBy(() -> service.sendOtp("+2250100000002", UID)).hasMessageContaining("e-mail");
            assertThatThrownBy(() -> service.sendOtp("+2250100000003", UID))
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("account-suspended"));

            verify(publisher).publishEvent(new SmsOtpNumberHoppingEvent(UID, 3, 3));
        }

        @Test
        @DisplayName("sans compte connecté (invité, aucun jeton) → jamais compté")
        void withoutAccount_neverTracked() {
            SmsOtpService service = trackedService();

            service.sendOtp("+33600000001");
            service.sendOtp("+33600000002");
            service.sendOtp("+33600000003");

            verifyNoInteractions(publisher);
        }

        @Test
        @DisplayName("seuil réglé dans le back-office (2) → suspension dès le 2e numéro")
        void thresholdFromAdminSetting() {
            com.yadony.api.config.PlatformSettingsService settings =
                    mock(com.yadony.api.config.PlatformSettingsService.class);
            when(settings.smsOtpMaxNumbersPerAccount()).thenReturn(2);
            // Plafond global du back-office : large, ce test ne porte pas dessus.
            lenient().when(settings.smsOtpMaxSendsPerHourGlobal()).thenReturn(1000);
            lenient().when(settings.smsOtpMaxSendsPerDayGlobal()).thenReturn(10000);
            SmsOtpService service = trackedService();
            service.setPlatformSettings(settings);
            service.sendOtp("+33600000001", UID);

            assertThatThrownBy(() -> service.sendOtp("+33600000002", UID))
                    .isInstanceOf(YadonyBusinessException.class);

            verify(publisher).publishEvent(new SmsOtpNumberHoppingEvent(UID, 2, 2));
        }
    }

    /** Plafond global des SMS de code réglé dans le back-office (08/11/2026). */
    @Nested
    @DisplayName("sendOtp — plafond global réglé dans le back-office")
    class GlobalBudgetFromAdmin {

        private com.yadony.api.config.PlatformSettingsService settings(int perHour, int perDay) {
            com.yadony.api.config.PlatformSettingsService settings =
                    mock(com.yadony.api.config.PlatformSettingsService.class);
            when(settings.smsOtpMaxSendsPerHourGlobal()).thenReturn(perHour);
            when(settings.smsOtpMaxSendsPerDayGlobal()).thenReturn(perDay);
            return settings;
        }

        @Test
        @DisplayName("plafond horaire du back-office atteint → 503 sms-otp-budget-exceeded, aucun SMS")
        void adminHourlyCap_reached() {
            SmsOtpService service = newService();
            service.setPlatformSettings(settings(1, 1000));
            when(smsService.isEnabled()).thenReturn(true);
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(smsOtpRepository.countByChannelSince(eq(CodeChannel.SMS), any())).thenReturn(1L);

            assertThatThrownBy(() -> service.sendOtp(PHONE))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("sms-otp-budget-exceeded"));
            verify(smsService, never()).sendOrThrow(any(), any());
        }

        @Test
        @DisplayName("plafond relevé dans le back-office → le même trafic passe")
        void adminRaisedCap_allows() {
            SmsOtpService service = newService();
            service.setPlatformSettings(settings(1000, 10000));
            when(smsService.isEnabled()).thenReturn(true);
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(smsOtpRepository.countByChannelSince(eq(CodeChannel.SMS), any())).thenReturn(40L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            assertThat(service.sendOtp(PHONE)).isNotNull();

            verify(smsService).sendOrThrow(eq(PHONE), anyString());
        }
    }

    /**
     * Pompage du 28/12/2026 : 43 codes vers 28 numéros ivoiriens en 8 minutes, aucun validé, depuis
     * des adresses qui tournaient. Ni la limite par numéro, ni celle par adresse, ni le plafond
     * global (50 / h) ne l'ont arrêté avant la suspension du compte Twilio.
     */
    @Nested
    @DisplayName("sendOtp — rafale de nouveaux numéros vers un même pays")
    class CountryBurst {

        private static final String CI_PHONE = "+2250700000001";
        private final org.springframework.context.ApplicationEventPublisher publisher =
                mock(org.springframework.context.ApplicationEventPublisher.class);

        /** 5 nouveaux numéros par heure (20 par 24 h), France et Côte d'Ivoire desservies. */
        private SmsOtpService burstService(long lastHour, long lastDay) {
            properties.setAllowedCountryCodes(java.util.List.of("33", "225"));
            properties.setMaxNewNumbersPerCountryPerHour(5);
            SmsOtpService service = newService();
            service.setEventPublisher(publisher);
            when(smsService.isEnabled()).thenReturn(true);
            lenient().when(smsOtpRepository.countOtherUnverifiedNumbersSince(eq("+225"), eq(CI_PHONE), any()))
                    .thenAnswer(i -> {
                        LocalDateTime since = i.getArgument(2);
                        return since.isAfter(LocalDateTime.now(ZoneOffset.UTC).minusHours(2)) ? lastHour : lastDay;
                    });
            lenient().when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            lenient().when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            return service;
        }

        private void assertRefused(Runnable call) {
            assertThatThrownBy(call::run)
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        // Code que les versions installées de l'app affichent déjà en bandeau.
                        assertThat(ex.getErrorCode()).isEqualTo("sms-otp-disabled");
                        assertThat(ex.getMessage()).contains("e-mail", "Google", "Apple");
                    });
            verify(smsOtpRepository, never()).save(any());
            verify(smsService, never()).sendOrThrow(any(), any());
        }

        @Test
        @DisplayName("sous le plafond → code envoyé, sans alerte ni recherche de compte")
        void underTheCap_sends() {
            SmsOtpService service = burstService(4, 4);

            assertThat(service.sendOtp(CI_PHONE)).isNotNull();

            verify(smsService).sendOrThrow(eq(CI_PHONE), anyString());
            verifyNoInteractions(publisher, firebaseContact);
        }

        @Test
        @DisplayName("plafond horaire atteint, numéro inconnu → 503, aucun SMS, alerte")
        void hourlyCapReached_refusesAndAlerts() {
            SmsOtpService service = burstService(5, 5);
            when(firebaseContact.findUidByPhone(CI_PHONE)).thenReturn(Optional.empty());

            assertRefused(() -> service.sendOtp(CI_PHONE));

            verify(publisher).publishEvent(new SmsOtpCountryBurstEvent("225", 5, 5, 1, CodeChannel.SMS));
        }

        @Test
        @DisplayName("attaque lente : 4 fois le plafond horaire sur 24 h → 503 et alerte")
        void slowAttack_dailyCapReached() {
            SmsOtpService service = burstService(2, 20);
            when(firebaseContact.findUidByPhone(CI_PHONE)).thenReturn(Optional.empty());

            assertRefused(() -> service.sendOtp(CI_PHONE));

            verify(publisher).publishEvent(new SmsOtpCountryBurstEvent("225", 20, 20, 24, CodeChannel.SMS));
        }

        @Test
        @DisplayName("plafond atteint, numéro déjà inscrit → il se connecte quand même")
        void registeredNumber_stillReceivesCode() {
            SmsOtpService service = burstService(50, 50);
            when(firebaseContact.findUidByPhone(CI_PHONE)).thenReturn(Optional.of("uid-inscrit"));

            assertThat(service.sendOtp(CI_PHONE)).isNotNull();

            verify(smsService).sendOrThrow(eq(CI_PHONE), anyString());
        }

        @Test
        @DisplayName("rafale vers la Côte d'Ivoire → un nouveau numéro français passe toujours")
        void otherCountry_notAffected() {
            SmsOtpService service = burstService(50, 50);

            assertThat(service.sendOtp("+33600000001")).isNotNull();

            verify(smsService).sendOrThrow(eq("+33600000001"), anyString());
        }

        @Test
        @DisplayName("le plafond du back-office fait autorité sur la propriété")
        void adminSetting_overridesProperty() {
            SmsOtpService service = burstService(5, 5);
            com.yadony.api.config.PlatformSettingsService settings =
                    mock(com.yadony.api.config.PlatformSettingsService.class);
            when(settings.smsOtpMaxNewNumbersPerCountryPerHour()).thenReturn(10);
            when(settings.smsOtpMaxSendsPerHourGlobal()).thenReturn(1000);
            when(settings.smsOtpMaxSendsPerDayGlobal()).thenReturn(10000);
            service.setPlatformSettings(settings);

            assertThat(service.sendOtp(CI_PHONE)).isNotNull();

            verify(smsService).sendOrThrow(eq(CI_PHONE), anyString());
        }
    }

    /**
     * Demande du propriétaire (08/11/2026) : alerte quand un même téléphone SANS compte (écran de
     * connexion) demande des codes pour plusieurs numéros. Alerte seulement, rien n'est bloqué.
     */
    @Nested
    @DisplayName("sendOtp — téléphone sans compte qui vise plusieurs numéros")
    class DeviceNumberHopping {

        private static final String DEVICE = "device:3f2b8c1e-9a4d-4e7b-8c2f-1a2b3c4d5e6f";
        private final org.springframework.context.ApplicationEventPublisher publisher =
                mock(org.springframework.context.ApplicationEventPublisher.class);

        private SmsOtpService watchedService() {
            SmsOtpService service = newService();
            service.setEventPublisher(publisher);
            when(smsService.isEnabled()).thenReturn(true);
            lenient().when(smsOtpRepository.countByPhoneSince(anyString(), any())).thenReturn(0L);
            lenient().when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            lenient().when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            return service;
        }

        @Test
        @DisplayName("deux numéros → codes envoyés, aucune alerte")
        void twoNumbers_noAlert() {
            SmsOtpService service = watchedService();

            service.sendOtp("+33600000001", null, DEVICE);
            service.sendOtp("+33600000002", null, DEVICE);

            verify(smsService, times(2)).sendOrThrow(anyString(), anyString());
            verifyNoInteractions(publisher);
        }

        @Test
        @DisplayName("3e numéro différent → alerte, et le code part quand même (rien n'est bloqué)")
        void thirdNumber_alertsWithoutBlocking() {
            SmsOtpService service = watchedService();
            service.sendOtp("+33600000001", null, DEVICE);
            service.sendOtp("+33600000002", null, DEVICE);

            assertThat(service.sendOtp("+33600000003", null, DEVICE)).isNotNull();

            verify(publisher).publishEvent(new SmsOtpDeviceNumberHoppingEvent(DEVICE, 3, 3));
            verify(smsService).sendOrThrow(eq("+33600000003"), anyString());
        }

        @Test
        @DisplayName("numéros sans compte refusés (mode « inscrits ») → comptés quand même, alerte au 3e")
        void refusedUnknownNumbers_stillCounted() {
            properties.setRegisteredNumbersOnly(true);
            SmsOtpService service = watchedService();
            when(firebaseContact.findUidByPhone(anyString())).thenReturn(Optional.empty());

            for (String phone : java.util.List.of("+2250100000001", "+2250100000002", "+2250100000003")) {
                assertThatThrownBy(() -> service.sendOtp(phone, null, DEVICE))
                        .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                                .isEqualTo("sms-otp-disabled"));
            }

            verify(publisher).publishEvent(new SmsOtpDeviceNumberHoppingEvent(DEVICE, 3, 3));
            verify(smsService, never()).sendOrThrow(any(), any());
        }

        @Test
        @DisplayName("après l'alerte, le téléphone repart de zéro : pas une alerte à chaque demande")
        void afterAlert_counterRestarts() {
            SmsOtpService service = watchedService();
            service.sendOtp("+33600000001", null, DEVICE);
            service.sendOtp("+33600000002", null, DEVICE);
            service.sendOtp("+33600000003", null, DEVICE);

            service.sendOtp("+33600000004", null, DEVICE);
            service.sendOtp("+33600000005", null, DEVICE);

            verify(publisher, times(1)).publishEvent(any(SmsOtpDeviceNumberHoppingEvent.class));
        }

        @Test
        @DisplayName("compte connecté → suivi comme compte (suspension), jamais comme téléphone")
        void signedInAccount_notWatchedAsDevice() {
            SmsOtpService service = watchedService();

            service.sendOtp("+33600000001", "uid-account", DEVICE);
            service.sendOtp("+33600000002", "uid-account", DEVICE);

            verify(publisher, never()).publishEvent(any(SmsOtpDeviceNumberHoppingEvent.class));
        }

        @Test
        @DisplayName("téléphone inconnu (ni identifiant ni session) → jamais compté")
        void unknownDevice_neverWatched() {
            SmsOtpService service = watchedService();

            service.sendOtp("+33600000001", null, null);
            service.sendOtp("+33600000002", null, null);
            service.sendOtp("+33600000003", null, null);

            verifyNoInteractions(publisher);
        }
    }

    /**
     * Pompage du 08/11/2026 : des dizaines de numéros inconnus qui se suivaient, un code
     * chacun. Avec {@code registered-numbers-only}, seul un numéro déjà inscrit, ou celui
     * qu'un compte connecté ajoute à son profil, reçoit un SMS.
     */
    @Nested
    @DisplayName("sendOtp — numéros inscrits seulement")
    class RegisteredNumbersOnly {

        private static final String CALLER_UID = "uid-email-account";

        private SmsOtpService registeredOnlyService() {
            properties.setRegisteredNumbersOnly(true);
            return newService();
        }

        private void stubSuccessfulSend() {
            when(smsService.isEnabled()).thenReturn(true);
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        }

        private void assertRefusedWithoutSms(Runnable call) {
            assertThatThrownBy(call::run)
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(ex.getErrorCode()).isEqualTo("sms-otp-disabled");
                        assertThat(ex.getMessage()).contains("e-mail", "Google", "Apple", "vous");
                    });
            verify(smsOtpRepository, never()).save(any());
            verify(smsService, never()).sendOrThrow(any(), any());
        }

        @Test
        @DisplayName("numéro déjà porté par un compte → code envoyé (connexion d'un inscrit)")
        void registeredNumber_receivesCode() {
            SmsOtpService service = registeredOnlyService();
            stubSuccessfulSend();
            when(firebaseContact.findUidByPhone(PHONE)).thenReturn(Optional.of("uid-phone-user"));

            assertThat(service.sendOtp(PHONE)).isNotNull();

            verify(smsService).sendOrThrow(eq(PHONE), anyString());
            verifyNoInteractions(userRepository);
        }

        @Test
        @DisplayName("numéro inconnu sans compte connecté → 503 sms-otp-disabled, ni ligne ni SMS")
        void unknownNumber_withoutAccount_refused() {
            SmsOtpService service = registeredOnlyService();
            when(smsService.isEnabled()).thenReturn(true);
            when(firebaseContact.findUidByPhone(PHONE)).thenReturn(Optional.empty());

            assertRefusedWithoutSms(() -> service.sendOtp(PHONE));
            verify(smsOtpRepository, never()).countByPhoneSince(any(), any());
        }

        @Test
        @DisplayName("numéro inconnu demandé par un compte connecté sans numéro → code envoyé (ajout au profil)")
        void unknownNumber_attachFromSignedInAccount_receivesCode() {
            SmsOtpService service = registeredOnlyService();
            stubSuccessfulSend();
            when(firebaseContact.findUidByPhone(PHONE)).thenReturn(Optional.empty());
            when(userRepository.findByFirebaseUid(CALLER_UID)).thenReturn(Optional.of(new UserEntity()));
            when(firebaseContact.getContact(CALLER_UID))
                    .thenReturn(new FirebaseContactService.Contact(null, "a@b.fr"));

            assertThat(service.sendOtp(PHONE, CALLER_UID)).isNotNull();

            verify(smsService).sendOrThrow(eq(PHONE), anyString());
        }

        @Test
        @DisplayName("compte connecté qui a déjà un numéro → refus pour un autre numéro inconnu")
        void unknownNumber_accountAlreadyHasPhone_refused() {
            // Un compte qui a déjà son numéro ne peut pas en ajouter un autre (409 à l'attach) :
            // lui envoyer des codes vers des inconnus ne servirait qu'au pompage.
            SmsOtpService service = registeredOnlyService();
            when(smsService.isEnabled()).thenReturn(true);
            when(firebaseContact.findUidByPhone(PHONE)).thenReturn(Optional.empty());
            when(userRepository.findByFirebaseUid(CALLER_UID)).thenReturn(Optional.of(new UserEntity()));
            when(firebaseContact.getContact(CALLER_UID))
                    .thenReturn(new FirebaseContactService.Contact("+33600000000", null));

            assertRefusedWithoutSms(() -> service.sendOtp(PHONE, CALLER_UID));
        }

        @Test
        @DisplayName("compte Firebase sans fiche Yadony → refus (l'attach répondrait 404)")
        void unknownNumber_callerWithoutYadonyUser_refused() {
            SmsOtpService service = registeredOnlyService();
            when(smsService.isEnabled()).thenReturn(true);
            when(firebaseContact.findUidByPhone(PHONE)).thenReturn(Optional.empty());
            when(userRepository.findByFirebaseUid(CALLER_UID)).thenReturn(Optional.empty());

            assertRefusedWithoutSms(() -> service.sendOtp(PHONE, CALLER_UID));
        }

        @Test
        @DisplayName("compte de revue des stores → jamais bloqué, aucune recherche Firebase")
        void reviewAccount_bypassesRegistrationCheck() {
            properties.setReviewAccounts(java.util.List.of(PHONE + ":123456"));
            SmsOtpService service = registeredOnlyService();
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            assertThat(service.sendOtp(PHONE)).isNotNull();

            verify(firebaseContact, never()).findUidByPhone(any());
        }

        @Test
        @DisplayName("réglage du back-office prioritaire : activé dans l'admin, propriété à faux → numéro inconnu refusé")
        void adminSettingOn_overridesProperty() {
            com.yadony.api.config.PlatformSettingsService settings =
                    mock(com.yadony.api.config.PlatformSettingsService.class);
            when(settings.smsOtpRegisteredNumbersOnly()).thenReturn(true);
            SmsOtpService service = newService(); // propriété à faux (défaut)
            service.setPlatformSettings(settings);
            when(smsService.isEnabled()).thenReturn(true);
            when(firebaseContact.findUidByPhone(PHONE)).thenReturn(Optional.empty());

            assertRefusedWithoutSms(() -> service.sendOtp(PHONE));
        }

        @Test
        @DisplayName("réglage du back-office prioritaire : désactivé dans l'admin, propriété à vrai → numéro inconnu servi")
        void adminSettingOff_overridesProperty() {
            com.yadony.api.config.PlatformSettingsService settings =
                    mock(com.yadony.api.config.PlatformSettingsService.class);
            when(settings.smsOtpRegisteredNumbersOnly()).thenReturn(false);
            // Plafond global du back-office : large, ce test ne porte pas dessus.
            when(settings.smsOtpMaxSendsPerHourGlobal()).thenReturn(1000);
            when(settings.smsOtpMaxSendsPerDayGlobal()).thenReturn(10000);
            SmsOtpService service = registeredOnlyService(); // propriété à vrai
            service.setPlatformSettings(settings);
            stubSuccessfulSend();

            assertThat(service.sendOtp(PHONE)).isNotNull();

            verify(firebaseContact, never()).findUidByPhone(any());
            verify(smsService).sendOrThrow(eq(PHONE), anyString());
        }

        @Test
        @DisplayName("réglage désactivé → numéro inconnu servi sans recherche Firebase (inscription par SMS ouverte)")
        void settingOff_noLookup() {
            SmsOtpService service = newService();
            stubSuccessfulSend();

            assertThat(service.sendOtp(PHONE)).isNotNull();

            verify(firebaseContact, never()).findUidByPhone(any());
            verify(smsService).sendOrThrow(eq(PHONE), anyString());
        }
    }

    /**
     * Pays dont les SMS n'arrivent pas (Twilio les facture et les dit « Delivered », 08/11/2026),
     * bloqués depuis le back-office ({@code sms_blocked_country_codes}).
     */
    @Nested
    @DisplayName("sendOtp — pays bloqué depuis le back-office")
    class CountryBlocked {

        private static final String PHONE_CI = "+2250701020304";
        private static final String UID = "uid-email-account";

        private com.yadony.api.config.PlatformSettingsService settings;

        private SmsOtpService blockingService(String callingCode) {
            settings = mock(com.yadony.api.config.PlatformSettingsService.class);
            lenient().when(settings.smsBlockedCallingCode(anyString())).thenReturn(Optional.of(callingCode));
            lenient().when(settings.smsOtpMaxNumbersPerAccount()).thenReturn(3);
            SmsOtpService service = newService();
            service.setPlatformSettings(settings);
            // Lenient : un compte de revue ne lit même pas l'état des SMS.
            lenient().when(smsService.isEnabled()).thenReturn(true);
            return service;
        }

        private YadonyBusinessException refusal(Runnable call) {
            Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(call::run);
            assertThat(thrown).isInstanceOf(YadonyBusinessException.class);
            YadonyBusinessException ex = (YadonyBusinessException) thrown;
            assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            // Code gardé : les versions installées de l'app affichent déjà leur texte « indisponible ».
            assertThat(ex.getErrorCode()).isEqualTo("sms-otp-disabled");
            return ex;
        }

        private void assertNothingWrittenNorSent() {
            verify(smsOtpRepository, never()).save(any());
            verify(smsOtpRepository, never()).invalidateActive(any(), any());
            verify(smsOtpRepository, never()).countByPhoneSince(any(), any());
            verify(smsService, never()).sendOrThrow(any(), any());
            verify(smsService, never()).send(any(), any());
            verifyNoInteractions(twilioVerify);
            verify(firebaseContact, never()).findUidByPhone(any());
        }

        @Test
        @DisplayName("sans compte connecté → 503 sms-otp-disabled, reason country-blocked, texte FR qui nomme le pays")
        void guest_french() {
            SmsOtpService service = blockingService("225");

            YadonyBusinessException ex = refusal(() -> service.sendOtp(PHONE_CI));

            assertThat(ex.getMessage()).isEqualTo("Les codes SMS n'arrivent pas en ce moment en Côte d'Ivoire. "
                    + "Connectez-vous avec votre adresse e-mail, Google ou Apple.");
            assertThat(ex.getProperties())
                    .containsEntry("reason", "country-blocked")
                    .containsEntry("callingCode", "225");
            assertNothingWrittenNorSent();
        }

        @Test
        @DisplayName("sans compte connecté, Accept-Language: en → texte anglais")
        void guest_english() {
            TestMessages.requestWithAcceptLanguage("en");
            SmsOtpService service = blockingService("225");

            YadonyBusinessException ex = refusal(() -> service.sendOtp(PHONE_CI));

            assertThat(ex.getMessage()).isEqualTo("SMS codes aren't reaching phones in Côte d'Ivoire right now. "
                    + "Sign in with your email address, Google or Apple.");
        }

        @Test
        @DisplayName("compte connecté qui ajoute un numéro → texte FR « numéros de Côte d'Ivoire (+225) »")
        void signedIn_french() {
            SmsOtpService service = blockingService("225");

            YadonyBusinessException ex = refusal(() -> service.sendOtp(PHONE_CI, UID));

            assertThat(ex.getMessage()).isEqualTo(
                    "La vérification par SMS n'est pas disponible pour le moment pour les numéros "
                            + "de Côte d'Ivoire (+225).");
            assertThat(ex.getProperties()).containsEntry("callingCode", "225");
            assertNothingWrittenNorSent();
        }

        @Test
        @DisplayName("compte connecté, Accept-Language: en → texte anglais")
        void signedIn_english() {
            TestMessages.requestWithAcceptLanguage("en");
            SmsOtpService service = blockingService("225");

            YadonyBusinessException ex = refusal(() -> service.sendOtp(PHONE_CI, UID));

            assertThat(ex.getMessage()).isEqualTo(
                    "SMS verification isn't available right now for numbers from Côte d'Ivoire (+225).");
        }

        @Test
        @DisplayName("grammaire française par pays : « au Sénégal », « du Cameroun »")
        void frenchCountryForms() {
            SmsOtpService senegal = blockingService("221");
            assertThat(refusal(() -> senegal.sendOtp(PHONE)).getMessage()).contains("en ce moment au Sénégal.");

            SmsOtpService cameroon = blockingService("237");
            assertThat(refusal(() -> cameroon.sendOtp("+237612345678", UID)).getMessage())
                    .contains("pour les numéros du Cameroun (+237).");
        }

        @Test
        @DisplayName("indicatif sans nom traduit → repli neutre « dans ce pays » / « de ce pays »")
        void unknownCallingCode_neutralFallback() {
            SmsOtpService service = blockingService("27");
            assertThat(refusal(() -> service.sendOtp("+27821234567")).getMessage())
                    .contains("en ce moment dans ce pays.");
            assertThat(refusal(() -> service.sendOtp("+27821234567", UID)).getMessage())
                    .contains("pour les numéros de ce pays (+27).");

            TestMessages.requestWithAcceptLanguage("en");
            assertThat(refusal(() -> service.sendOtp("+27821234567")).getMessage())
                    .contains("reaching phones in this country right now");
        }

        @Test
        @DisplayName("chaque pays du défaut, FR et EN, invité et connecté : une ligne, 200 caractères au plus, sans accolade")
        void everyDefaultCountry_displayableByTheApp() {
            for (String code : com.yadony.api.config.PlatformSettingKey.DEFAULT_SMS_BLOCKED_COUNTRY_CODES.split(",")) {
                for (String language : java.util.List.of("fr", "en")) {
                    TestMessages.requestWithAcceptLanguage(language);
                    SmsOtpService service = blockingService(code);
                    for (String uid : java.util.Arrays.asList(null, UID)) {
                        String detail = refusal(() -> service.sendOtp("+" + code + "70000000", uid)).getMessage();
                        assertThat(detail).as(code + " " + language + " " + uid)
                                .hasSizeLessThanOrEqualTo(200)
                                .doesNotContain("{", "}", "\n", "''", "ce pays", "this country")
                                // L'app vouvoie partout : jamais de tutoiement dans un detail affiché.
                                .doesNotContain("-toi", " ton ", " ta ", " tes ");
                    }
                }
            }
        }

        @Test
        @DisplayName("compte de revue des stores → jamais bloqué, réglage pas même lu")
        void reviewAccount_notBlocked() {
            properties.setReviewAccounts(java.util.List.of(PHONE_CI + ":123456"));
            SmsOtpService service = blockingService("225");
            when(settings.smsOtpMaxSendsPerHourGlobal()).thenReturn(1000);
            when(settings.smsOtpMaxSendsPerDayGlobal()).thenReturn(10000);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            assertThat(service.sendOtp(PHONE_CI)).isNotNull();

            verify(settings, never()).smsBlockedCallingCode(any());
            verify(smsService, never()).sendOrThrow(any(), any());
        }

        @Test
        @DisplayName("pays non bloqué → envoi inchangé")
        void notBlockedCountry_unchanged() {
            settings = mock(com.yadony.api.config.PlatformSettingsService.class);
            when(settings.smsBlockedCallingCode("+33612345678")).thenReturn(Optional.empty());
            when(settings.smsOtpMaxSendsPerHourGlobal()).thenReturn(1000);
            when(settings.smsOtpMaxSendsPerDayGlobal()).thenReturn(10000);
            SmsOtpService service = newService();
            service.setPlatformSettings(settings);
            when(smsService.isEnabled()).thenReturn(true);
            when(smsOtpRepository.countByPhoneSince(eq("+33612345678"), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            assertThat(service.sendOtp("+33612345678")).isNotNull();

            verify(smsService).sendOrThrow(eq("+33612345678"), anyString());
        }

        @Test
        @DisplayName("pays hors liste blanche → toujours 422 phone-country-not-supported, avant le blocage")
        void countryNotAllowed_checkedFirst() {
            properties.setAllowedCountryCodes(java.util.List.of("33"));
            SmsOtpService service = blockingService("225");

            assertThatThrownBy(() -> service.sendOtp(PHONE_CI))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("phone-country-not-supported"));
            verify(settings, never()).smsBlockedCallingCode(any());
        }
    }

    /** Les autres refus 503 sms-otp-disabled passent aussi par les messages FR/EN : l'app affiche le detail. */
    @Nested
    @DisplayName("sendOtp — details sms-otp-disabled traduits")
    class TranslatedDisabledDetails {

        @Test
        @DisplayName("SMS coupés en prod → FR puis EN")
        void smsDisabled() {
            Environment prodEnvironment = mock(Environment.class);
            when(prodEnvironment.getActiveProfiles()).thenReturn(new String[] {"prod"});
            SmsOtpService service = new SmsOtpService(smsOtpRepository, passwordEncoder, smsService,
                    properties, firebaseAuth, userRepository, firebaseContact, auditService, prodEnvironment,
                    messagesResolver, twilioVerify, phoneOwnership());
            when(smsService.isEnabled()).thenReturn(false);

            assertThatThrownBy(() -> service.sendOtp(PHONE))
                    .hasMessage("L'authentification par SMS n'est pas encore disponible");
            TestMessages.requestWithAcceptLanguage("en");
            assertThatThrownBy(() -> service.sendOtp(PHONE))
                    .hasMessage("Sign-in by SMS isn't available yet");
        }

        @Test
        @DisplayName("numéros inscrits seulement → EN")
        void registeredOnly_english() {
            TestMessages.requestWithAcceptLanguage("en");
            properties.setRegisteredNumbersOnly(true);
            SmsOtpService service = newService();
            when(smsService.isEnabled()).thenReturn(true);
            when(firebaseContact.findUidByPhone(PHONE)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.sendOtp(PHONE))
                    .hasMessage("Phone sign-in is only for accounts that already have a number: sign up with "
                            + "email, Google or Apple, then add your number to your profile");
        }

        @Test
        @DisplayName("transporteur en panne → EN")
        void deliveryFailed_english() {
            TestMessages.requestWithAcceptLanguage("en");
            SmsOtpService service = newService();
            when(smsService.isEnabled()).thenReturn(true);
            when(smsOtpRepository.countByPhoneSince(eq(PHONE), any())).thenReturn(0L);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hashed");
            when(smsOtpRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            doThrow(new com.yadony.api.notifications.SmsDeliveryException("HTTP 401"))
                    .when(smsService).sendOrThrow(eq(PHONE), anyString());

            assertThatThrownBy(() -> service.sendOtp(PHONE))
                    .isInstanceOf(YadonyBusinessException.class)
                    .hasMessage("Sending the code by SMS is temporarily unavailable, sign in with email, "
                            + "Google or Apple");
        }
    }
}

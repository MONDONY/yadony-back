package com.yadony.api.smsotp;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.config.PlatformSettingsService;
import com.yadony.api.notifications.SmsService;
import com.yadony.api.notifications.TwilioVerifyService;
import com.yadony.api.notifications.WhatsAppCodeSender;
import com.yadony.api.notifications.WhatsAppDeliveryException;
import com.yadony.api.notifications.WhatsAppRecipientException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Le pays décide du canal : WhatsApp pour ceux réglés dans le back-office, même bloqués pour les SMS,
 * et jamais de SMS de secours. Le code, les limites et le contrôle restent ceux de Yadony.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("SmsOtpService : codes par WhatsApp")
class SmsOtpWhatsAppTest {

    private static final String CI = "+2250700000001";
    private static final String FR = "+33612345678";

    @Mock SmsOtpRepository repository;
    @Mock PasswordEncoder passwordEncoder;
    @Mock SmsService smsService;
    @Mock UserRepository userRepository;
    @Mock FirebaseContactService firebaseContact;
    @Mock AuditService auditService;
    @Mock Environment environment;
    @Mock TwilioVerifyService twilioVerify;
    @Mock WhatsAppCodeSender whatsApp;
    @Mock PlatformSettingsService settings;
    @Mock ApplicationEventPublisher publisher;

    private final SmsOtpProperties properties = new SmsOtpProperties();
    private SmsOtpService service;

    @BeforeEach
    void build() {
        when(environment.getActiveProfiles()).thenReturn(new String[] {"prod"});
        properties.setAllowedCountryCodes(List.of("33", "225"));
        service = new SmsOtpService(repository, passwordEncoder, smsService, properties, null, userRepository,
                firebaseContact, auditService, environment, TestMessages.resolver(), twilioVerify, null);
        service.setPlatformSettings(settings);
        service.setEventPublisher(publisher);
        service.setWhatsAppCodeSender(whatsApp);
        when(smsService.isEnabled()).thenReturn(true);
        when(settings.smsBlockedCallingCode(CI)).thenReturn(Optional.of("225"));
        when(settings.smsBlockedCallingCode(FR)).thenReturn(Optional.empty());
        when(settings.smsOtpMaxNumbersPerAccount()).thenReturn(3);
        when(settings.smsOtpMaxNewNumbersPerCountryPerHour()).thenReturn(5);
        when(settings.smsOtpMaxSendsPerHourGlobal()).thenReturn(10);
        when(settings.smsOtpMaxSendsPerDayGlobal()).thenReturn(30);
        when(settings.whatsappOtpMaxSendsPerHourGlobal()).thenReturn(100);
        when(settings.whatsappOtpMaxSendsPerDayGlobal()).thenReturn(250);
        when(whatsApp.handles(CI)).thenReturn(true);
        when(whatsApp.send(anyString(), anyString(), any())).thenReturn("wamid.ABC");
        when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hash");
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    @AfterEach
    void clear() {
        TestMessages.clearRequest();
    }

    private static void assertProblem(Runnable call, HttpStatus status, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
    }

    @Test
    @DisplayName("pays servi par WhatsApp et bloqué en SMS → code par WhatsApp, haché, identifiant gardé, aucun SMS")
    void servedCountry_goesThroughWhatsApp() {
        SentCode sent = service.sendOtp(CI, null, null);

        assertThat(sent.channel()).isEqualTo(CodeChannel.WHATSAPP);
        assertThat(sent.expiresAt()).isNotNull();
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(whatsApp).send(eq(CI), code.capture(), any());
        assertThat(code.getValue()).matches("\\d{6}");
        verify(passwordEncoder).encode(code.getValue());
        ArgumentCaptor<SmsOtpEntity> saved = ArgumentCaptor.forClass(SmsOtpEntity.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getChannel()).isEqualTo(CodeChannel.WHATSAPP);
        assertThat(saved.getValue().getProviderMessageId()).isEqualTo("wamid.ABC");
        verify(smsService, never()).sendOrThrow(anyString(), anyString());
        verify(twilioVerify, never()).start(any(), any(), any());
    }

    @Test
    @DisplayName("WhatsApp passe avant Twilio Verify quand les deux couvrent le pays")
    void whatsAppWinsOverVerify() {
        when(twilioVerify.handles(CI)).thenReturn(true);

        assertThat(service.sendOtp(CI, null, null).channel()).isEqualTo(CodeChannel.WHATSAPP);

        verify(twilioVerify, never()).start(any(), any(), any());
        verify(whatsApp).send(eq(CI), argThat(c -> c.matches("\\d{6}")), any());
    }

    @Test
    @DisplayName("pays non servi et bloqué → 503 country-blocked, comme avant")
    void notServed_staysBlocked() {
        when(whatsApp.handles(CI)).thenReturn(false);

        assertThatThrownBy(() -> service.sendOtp(CI, null, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("sms-otp-disabled");
                    assertThat(e.getProperties()).containsEntry("reason", "country-blocked");
                });
        verify(whatsApp, never()).send(any(), any(), any());
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("France → SMS, canal SMS")
    void france_staysOnSms() {
        assertThat(service.sendOtp(FR, null, null).channel()).isEqualTo(CodeChannel.SMS);

        verify(smsService).sendOrThrow(eq(FR), anyString());
        verify(repository).save(argThat(e -> e.getChannel() == CodeChannel.SMS && e.getProviderMessageId() == null));
        verify(whatsApp, never()).send(any(), any(), any());
    }

    @Test
    @DisplayName("sms_enabled coupé → plus de connexion par téléphone, WhatsApp compris")
    void masterSwitchOff_cutsWhatsAppToo() {
        when(smsService.isEnabled()).thenReturn(false);

        assertProblem(() -> service.sendOtp(CI, null, null), HttpStatus.SERVICE_UNAVAILABLE, "sms-otp-disabled");
        verify(whatsApp, never()).send(any(), any(), any());
    }

    @Test
    @DisplayName("Meta en panne → 503 avec les autres moyens, jamais de SMS de secours")
    void metaDown_noSmsFallback() {
        when(whatsApp.send(anyString(), anyString(), any())).thenThrow(new WhatsAppDeliveryException("HTTP 401, code 190"));

        assertThatThrownBy(() -> service.sendOtp(CI, null, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(e.getErrorCode()).isEqualTo("sms-otp-disabled");
                    assertThat(e.getMessage()).contains("WhatsApp", "e-mail", "Google", "Apple");
                });
        verify(smsService, never()).sendOrThrow(anyString(), anyString());
    }

    @Test
    @DisplayName("numéro sans WhatsApp → 422 phone-not-on-whatsapp")
    void recipientWithoutWhatsApp() {
        when(whatsApp.send(anyString(), anyString(), any())).thenThrow(new WhatsAppRecipientException(131026));

        assertProblem(() -> service.sendOtp(CI, null, null), HttpStatus.UNPROCESSABLE_ENTITY, "phone-not-on-whatsapp");
        verify(smsService, never()).sendOrThrow(anyString(), anyString());
    }

    @Test
    @DisplayName("plafond de SMS atteint → WhatsApp part quand même")
    void smsBudgetSpent_whatsAppStillSends() {
        when(repository.countByChannelSince(eq(CodeChannel.SMS), any())).thenReturn(1000L);

        assertThat(service.sendOtp(CI, null, null).channel()).isEqualTo(CodeChannel.WHATSAPP);
        assertProblem(() -> service.sendOtp(FR, null, null), HttpStatus.SERVICE_UNAVAILABLE, "sms-otp-budget-exceeded");
    }

    @Test
    @DisplayName("plafond WhatsApp atteint (heure ou 24 h) → 503, les SMS continuent")
    void whatsAppBudgetSpent_smsStillSends() {
        when(repository.countByChannelSince(eq(CodeChannel.WHATSAPP), any())).thenReturn(100L);
        assertProblem(() -> service.sendOtp(CI, null, null), HttpStatus.SERVICE_UNAVAILABLE, "sms-otp-budget-exceeded");

        when(repository.countByChannelSince(eq(CodeChannel.WHATSAPP), any())).thenReturn(5L, 250L);
        assertProblem(() -> service.sendOtp(CI, null, null), HttpStatus.SERVICE_UNAVAILABLE, "sms-otp-budget-exceeded");

        verify(whatsApp, never()).send(any(), any(), any());
        assertThat(service.sendOtp(FR, null, null).channel()).isEqualTo(CodeChannel.SMS);
    }

    @Test
    @DisplayName("rafale de nouveaux numéros du pays → refus et alerte, comme pour les SMS")
    void countryBurst_appliesToWhatsApp() {
        when(repository.countOtherUnverifiedNumbersSince(eq("+225"), eq(CI), any())).thenReturn(5L);
        when(firebaseContact.findUidByPhone(CI)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.sendOtp(CI, null, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("sms-otp-disabled");
                    assertThat(e.getMessage()).contains("WhatsApp").doesNotContain("SMS");
                });
        verify(publisher).publishEvent(new SmsOtpCountryBurstEvent("225", 5, 5, 1, CodeChannel.WHATSAPP));
        verify(whatsApp, never()).send(any(), any(), any());
    }

    @Test
    @DisplayName("deux envois en 5 minutes → 429, comme pour les SMS")
    void perNumberLimit_appliesToWhatsApp() {
        when(repository.countByPhoneSince(eq(CI), any())).thenReturn(2L);

        assertProblem(() -> service.sendOtp(CI, null, null), HttpStatus.TOO_MANY_REQUESTS, "phone-otp-rate-limit");
        verify(whatsApp, never()).send(any(), any(), any());
    }

    @Test
    @DisplayName("compte de revue d'un pays servi → code fixe, aucun envoi")
    void reviewAccount_sendsNothing() {
        properties.setReviewAccounts(List.of(CI + ":123456"));

        assertThat(service.sendOtp(CI, null, null)).isNotNull();

        verify(whatsApp, never()).send(any(), any(), any());
        verify(smsService, never()).sendOrThrow(anyString(), anyString());
    }

    private SmsOtpEntity pending(CodeChannel channel) {
        SmsOtpEntity token = new SmsOtpEntity();
        token.setPhoneNumber(CI);
        token.setCodeHash("$2a$10$hash");
        token.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5));
        token.setChannel(channel);
        when(repository.findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(CI)).thenReturn(Optional.of(token));
        return token;
    }

    @Test
    @DisplayName("contrôle : un code WhatsApp se vérifie ici, même si Verify couvre le pays et la liste a changé")
    void verify_followsTheChannelOfTheCode() {
        SmsOtpEntity token = pending(CodeChannel.WHATSAPP);
        when(whatsApp.handles(CI)).thenReturn(false);
        when(twilioVerify.handles(CI)).thenReturn(true);
        when(passwordEncoder.matches("482913", "$2a$10$hash")).thenReturn(true);

        service.verifyOtp(CI, "482913");

        assertThat(token.getUsedAt()).isNotNull();
        verify(twilioVerify, never()).check(any(), any());
    }

    @Test
    @DisplayName("contrôle : un code SMS d'un pays Verify reste vérifié par Twilio")
    void verify_smsCodeStillGoesToVerify() {
        pending(CodeChannel.SMS);
        when(whatsApp.handles(CI)).thenReturn(true);
        when(twilioVerify.handles(CI)).thenReturn(true);
        when(twilioVerify.check(CI, "482913")).thenReturn(true);

        service.verifyOtp(CI, "482913");

        verify(twilioVerify).check(CI, "482913");
        verify(passwordEncoder, never()).matches(eq("482913"), any());
    }

    @Test
    @DisplayName("servedByWhatsApp suit le réglage, et reste faux sans client")
    void servedByWhatsApp() {
        assertThat(service.servedByWhatsApp(CI)).isTrue();
        assertThat(service.servedByWhatsApp(FR)).isFalse();
        service.setWhatsAppCodeSender(null);
        assertThat(service.servedByWhatsApp(CI)).isFalse();
        verifyNoInteractions(repository);
    }
}

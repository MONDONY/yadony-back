package com.yadony.api.common.supervision;

import com.yadony.api.common.supervision.ServiceHealth.State;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ServiceCallsTest {

    @BeforeEach
    @AfterEach
    void reset() {
        ServiceCalls.reset();
    }

    private record Probe(ObservedService service, Action action) implements ServiceProbe {
        interface Action {
            void run() throws Exception;
        }

        @Override
        public void check() throws Exception {
            action.run();
        }
    }

    @Test
    @DisplayName("carte refusée (402) : Stripe marche ; crédit Didit épuisé (402) : l'identité est touchée")
    void statusMeaningDependsOnService() {
        ServiceCalls.response(ObservedService.STRIPE, 10, 402);
        ServiceCalls.response(ObservedService.IDENTITY, 10, 402);
        ServiceCalls.response(ObservedService.STORAGE, 10, 502);

        assertThat(ServiceCalls.health(ObservedService.STRIPE).state()).isEqualTo(State.UP);
        assertThat(ServiceCalls.health(ObservedService.IDENTITY).state()).isEqualTo(State.UNSTABLE);
        assertThat(ServiceCalls.health(ObservedService.STORAGE).lastFailureCode()).isEqualTo("502");
    }

    @Test
    void networkCodes() {
        assertThat(ServiceCalls.networkCode(new IOException(new SocketTimeoutException()))).isEqualTo("TIMEOUT");
        assertThat(ServiceCalls.networkCode(new ConnectException())).isEqualTo("UNREACHABLE");
    }

    @Test
    @DisplayName("vérification muette : son résultat fait foi")
    void silentProbe() {
        ServiceCalls.runProbe(new Probe(ObservedService.DATABASE, () -> { }));
        assertThat(ServiceCalls.health(ObservedService.DATABASE).state()).isEqualTo(State.UP);

        ServiceCalls.runProbe(new Probe(ObservedService.MESSAGING, () -> {
            throw new SocketTimeoutException();
        }));
        assertThat(ServiceCalls.health(ObservedService.MESSAGING).lastFailureCode()).isEqualTo("TIMEOUT");
    }

    @Test
    @DisplayName("vérification déjà observée par le client : pas comptée deux fois, ni comme activité")
    void observedProbeCountsOnce() {
        ServiceCalls.runProbe(new Probe(ObservedService.STRIPE, () -> {
            ServiceCalls.response(ObservedService.STRIPE, 10, 500);
            throw new IllegalStateException();
        }));
        ServiceHealth health = ServiceCalls.health(ObservedService.STRIPE);
        assertThat(health.state()).isEqualTo(State.UNSTABLE);
        assertThat(health.totalCalls()).isZero();
        assertThat(ServiceCalls.recentErrors()).hasSize(1);

        ServiceCalls.success(ObservedService.STRIPE, 5);
        assertThat(ServiceCalls.health(ObservedService.STRIPE).totalCalls()).isEqualTo(1);
    }

    @Test
    void probeTimeout() {
        ServiceCalls.probeTimedOut(ObservedService.IDENTITY, 12_000);
        assertThat(ServiceCalls.health(ObservedService.IDENTITY).lastFailureCode()).isEqualTo("TIMEOUT");
    }

    @Test
    void httpInterceptorObservesResponsesAndNetworkErrors() throws Exception {
        var interceptor = new ServiceCallInterceptor(ObservedService.EMAIL);
        var request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://api.example.test/emails"));

        interceptor.intercept(request, new byte[0], (r, b) -> new MockClientHttpResponse(new byte[0], HttpStatus.OK));
        assertThat(ServiceCalls.health(ObservedService.EMAIL).state()).isEqualTo(State.UP);

        assertThatThrownBy(() -> interceptor.intercept(request, new byte[0], (r, b) -> {
            throw new ConnectException("refused");
        })).isInstanceOf(ConnectException.class);
        assertThat(ServiceCalls.health(ObservedService.EMAIL).lastFailureCode()).isEqualTo("UNREACHABLE");
    }

    @Test
    @DisplayName("photo absente (404) : normal ; accès refusé ou réseau coupé : échec")
    void storageInterceptor() {
        var interceptor = new StorageCallInterceptor();
        var attributes = new ExecutionAttributes();
        interceptor.beforeExecution(mock(Context.BeforeExecution.class), attributes);
        interceptor.afterExecution(mock(Context.AfterExecution.class), attributes);
        interceptor.onExecutionFailure(failed(S3Exception.builder().statusCode(404).build()), attributes);
        assertThat(ServiceCalls.health(ObservedService.STORAGE).state()).isEqualTo(State.UP);

        interceptor.onExecutionFailure(failed(S3Exception.builder().statusCode(403).build()), attributes);
        assertThat(ServiceCalls.health(ObservedService.STORAGE).lastFailureCode()).isEqualTo("403");
        interceptor.onExecutionFailure(failed(SdkClientException.create("down")), new ExecutionAttributes());
        assertThat(ServiceCalls.health(ObservedService.STORAGE).state()).isEqualTo(State.DOWN);
    }

    private static Context.FailedExecution failed(Throwable error) {
        Context.FailedExecution context = mock(Context.FailedExecution.class);
        when(context.exception()).thenReturn(error);
        return context;
    }
}

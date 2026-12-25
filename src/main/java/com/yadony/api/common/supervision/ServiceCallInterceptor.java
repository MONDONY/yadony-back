package com.yadony.api.common.supervision;

import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;

/** Observe les appels d'un {@code RestClient} vers un prestataire, sans rien y changer. */
public class ServiceCallInterceptor implements ClientHttpRequestInterceptor {

    private final ObservedService service;

    public ServiceCallInterceptor(ObservedService service) {
        this.service = service;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        long start = System.nanoTime();
        try {
            ClientHttpResponse response = execution.execute(request, body);
            ServiceCalls.response(service, ServiceCalls.elapsedMs(start), response.getStatusCode().value());
            return response;
        } catch (IOException e) {
            ServiceCalls.failure(service, ServiceCalls.elapsedMs(start), ServiceCalls.networkCode(e));
            throw e;
        }
    }
}

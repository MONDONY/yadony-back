package com.yadony.api.common;

import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Spring remplit {@code instance} d'une erreur RFC 7807 avec le chemin de la requête. Sur un chemin qui porte un
 * secret ({@code …/by-token/{jeton}}, liens d'invitation d'une société), le jeton serait recopié dans la réponse
 * d'erreur et deux liens invalides donneraient deux corps différents. On remplace ce chemin par sa partie publique
 * ({@code …/by-token}), la même pour tous les jetons et pour l'aperçu comme pour l'acceptation.
 */
@RestControllerAdvice
public class SecretPathProblemAdvice implements ResponseBodyAdvice<Object> {

    private static final Pattern SECRET_PATH = Pattern.compile("^(.*/by-token)/.*$");

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (body instanceof ProblemDetail problem) {
            hideSecret(problem, request.getURI().getPath());
        }
        return body;
    }

    static void hideSecret(ProblemDetail problem, String requestPath) {
        String instance = problem.getInstance() == null ? requestPath : problem.getInstance().getPath();
        if (instance == null) {
            return;
        }
        Matcher m = SECRET_PATH.matcher(instance);
        if (m.matches()) {
            problem.setInstance(URI.create(m.group(1)));
        }
    }
}

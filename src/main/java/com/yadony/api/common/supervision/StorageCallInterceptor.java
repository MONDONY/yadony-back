package com.yadony.api.common.supervision;

import software.amazon.awssdk.core.exception.SdkServiceException;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttribute;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;

/** Observe les appels au stockage des photos (Cloudflare R2, client S3). */
public class StorageCallInterceptor implements ExecutionInterceptor {

    private static final ExecutionAttribute<Long> START = new ExecutionAttribute<>("yadony.supervision.start");

    @Override
    public void beforeExecution(Context.BeforeExecution context, ExecutionAttributes attributes) {
        attributes.putAttribute(START, System.nanoTime());
    }

    @Override
    public void afterExecution(Context.AfterExecution context, ExecutionAttributes attributes) {
        ServiceCalls.success(ObservedService.STORAGE, elapsed(attributes));
    }

    @Override
    public void onExecutionFailure(Context.FailedExecution context, ExecutionAttributes attributes) {
        if (context.exception() instanceof SdkServiceException e) {
            ServiceCalls.response(ObservedService.STORAGE, elapsed(attributes), e.statusCode());
        } else {
            ServiceCalls.failure(ObservedService.STORAGE, elapsed(attributes),
                    ServiceCalls.networkCode(context.exception()));
        }
    }

    private static long elapsed(ExecutionAttributes attributes) {
        Long start = attributes.getAttribute(START);
        return start == null ? 0 : ServiceCalls.elapsedMs(start);
    }
}

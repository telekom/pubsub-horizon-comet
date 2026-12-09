// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.horizon.comet.service;

import brave.Span;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.hazelcast.core.HazelcastInstanceNotActiveException;
import de.telekom.eni.pandora.horizon.metrics.HorizonMetricsHelper;
import de.telekom.eni.pandora.horizon.metrics.MetricNames;
import de.telekom.eni.pandora.horizon.model.event.SubscriptionEventMessage;
import de.telekom.eni.pandora.horizon.model.meta.HorizonComponentId;
import de.telekom.eni.pandora.horizon.tracing.HorizonTracer;
import de.telekom.horizon.comet.client.RestClient;
import de.telekom.horizon.comet.config.CometMetrics;
import de.telekom.horizon.comet.exception.CallbackException;
import de.telekom.horizon.comet.exception.CallbackUrlNotFoundException;
import de.telekom.horizon.comet.exception.CouldNotFetchAccessTokenException;
import de.telekom.horizon.comet.model.DeliveryOutcome;
import de.telekom.horizon.comet.model.DeliveryTaskRecord;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.Message;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static de.telekom.eni.pandora.horizon.metrics.HorizonMetricsConstants.*;

@Slf4j
public class DeliveryTask implements Callable<CompletableFuture<DeliveryOutcome>> {

    private final SubscriptionEventMessage subscriptionEventMessage;
    private final String callbackUrlOrEmptyStr;
    private final long backoffInterval;
    private final int retryCount;
    private final Span deliverySpan;
    private final HorizonComponentId messageSource;
    private final RestClient restClient;
    private final CircuitBreakerCacheService circuitBreakerCacheService;
    private final HorizonTracer tracer;
    private final HorizonMetricsHelper metricsHelper;
    private final CometMetrics cometMetrics;

    public DeliveryTask(
            DeliveryTaskRecord deliveryTaskRecord,
            RestClient restClient,
            CircuitBreakerCacheService circuitBreakerCacheService,
            HorizonTracer tracer,
            HorizonMetricsHelper metricsHelper,
            CometMetrics cometMetrics
    ) {
        this.subscriptionEventMessage = deliveryTaskRecord.subscriptionEventMessage();
        this.callbackUrlOrEmptyStr = deliveryTaskRecord.callbackUrl();
        this.backoffInterval = deliveryTaskRecord.backoffInterval();
        this.retryCount = deliveryTaskRecord.retryCount();
        this.deliverySpan = deliveryTaskRecord.deliverySpan();
        this.messageSource = deliveryTaskRecord.messageSource();
        this.restClient = restClient;
        this.circuitBreakerCacheService = circuitBreakerCacheService;
        this.tracer = tracer;
        this.metricsHelper = metricsHelper;
        this.cometMetrics = cometMetrics;
    }

    @Override
    public CompletableFuture<DeliveryOutcome> call() {
        try (var ignored = tracer.withSpanInScope(deliverySpan)) {
            log.debug("Start working on delivering message with id {}", subscriptionEventMessage.getUuid());
            addTracing();

            final boolean circuitBreakerOpen;
            try {
                circuitBreakerOpen = circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(subscriptionEventMessage.getSubscriptionId());
            } catch (HazelcastInstanceNotActiveException hazelcastEx) {
                return CompletableFuture.completedFuture(handleHazelcastInactive(hazelcastEx));
            }

            if (circuitBreakerOpen) {
                return CompletableFuture.completedFuture(handleOpenCircuitBreaker());
            }

            if (StringUtils.isBlank(callbackUrlOrEmptyStr)) {
                return CompletableFuture.completedFuture(handleBlankCallbackUrl());
            }

            return deliver();
        } catch (Exception unknownException) {
            log.error("Unknown exception occurred while processing event with id {}: {}",
                    subscriptionEventMessage.getUuid(), formatCause(unknownException));
            deliverySpan.error(unknownException);
            writeInternalExceptionMetricTag(unknownException);
            return CompletableFuture.completedFuture(new DeliveryOutcome.PermanentFailure(unknownException));
        }
    }

    private DeliveryOutcome handleHazelcastInactive(HazelcastInstanceNotActiveException hazelcastEx) {
        log.error("Hazelcast was shutdown, wherefore the circuit-breaker could not be checked and we could not deliver event with id {}: {}",
                subscriptionEventMessage.getUuid(), formatCause(hazelcastEx));
        deliverySpan.error(hazelcastEx);
        writeInternalExceptionMetricTag(hazelcastEx);
        return new DeliveryOutcome.PermanentFailure(hazelcastEx);
    }

    private DeliveryOutcome handleOpenCircuitBreaker() {
        log.debug("Circuit breaker is open for subscriptionId {}, skipping delivery for event with id {}",
                subscriptionEventMessage.getSubscriptionId(), subscriptionEventMessage.getUuid());
        deliverySpan.annotate("Circuit Breaker open! Delivery skipped");
        deliverySpan.tag("result", "skipped due to open circuit breaker");
        deliverySpan.tag("reason", "circuit_breaker_open");
        return new DeliveryOutcome.CircuitBreakerOpen();
    }

    private DeliveryOutcome handleBlankCallbackUrl() {
        final var callbackUrlNotFoundException = new CallbackUrlNotFoundException(
                String.format("No callback url found for EventMessage with id %s in cache and additional fields", subscriptionEventMessage.getUuid()));
        log.error("No callback url found for EventMessage with id {}: {}",
                subscriptionEventMessage.getUuid(), formatCause(callbackUrlNotFoundException));
        deliverySpan.error(callbackUrlNotFoundException);
        writeInternalExceptionMetricTag(callbackUrlNotFoundException);
        return new DeliveryOutcome.CallbackUrlMissing(callbackUrlNotFoundException);
    }

    private CompletableFuture<DeliveryOutcome> deliver() {
        deliverySpan.annotate("make callback request");
        final var outcomeFuture = new CompletableFuture<DeliveryOutcome>();

        try {
            restClient.callback(subscriptionEventMessage, callbackUrlOrEmptyStr, new FutureCallback<>() {
                @Override
                public void completed(Message<HttpResponse, Void> response) {
                    final var reasonPhrase = Objects.requireNonNullElse(response.getHead().getReasonPhrase(), "");
                    outcomeFuture.complete(new DeliveryOutcome.HttpResponseReceived(
                            response.getHead().getCode(),
                            reasonPhrase
                    ));
                }

                @Override
                public void failed(Exception ex) {
                    outcomeFuture.complete(new DeliveryOutcome.HttpRequestFailed(ex));
                }

                @Override
                public void cancelled() {
                    outcomeFuture.complete(new DeliveryOutcome.HttpRequestFailed(
                            new CancellationException("Delivery request to '" + callbackUrlOrEmptyStr + "' was cancelled")
                    ));
                }
            });

            return outcomeFuture;
        } catch (JsonProcessingException jsonEx) {
            log.error("Could not process json for event with id {}: {}",
                    subscriptionEventMessage.getUuid(), formatCause(jsonEx));
            deliverySpan.error(jsonEx);
            writeInternalExceptionMetricTag(jsonEx);
            return CompletableFuture.completedFuture(new DeliveryOutcome.PermanentFailure(jsonEx));
        } catch (IOException ioEx) {
            log.error("Error while preparing http request for event with id {}: {}",
                    subscriptionEventMessage.getUuid(), formatCause(ioEx));
            deliverySpan.error(ioEx);
            writeInternalExceptionMetricTag(ioEx);
            // Maybe no firewall clearance, we still want to redeliver
            return CompletableFuture.completedFuture(new DeliveryOutcome.RetryableFailure(ioEx));
        } catch (CouldNotFetchAccessTokenException tokenEx) {
            // This is a critical error, because we cannot deliver the event without an access token
            log.debug("CRITICAL: could not fetch access token for event with id {}: {}",
                    subscriptionEventMessage.getUuid(), formatCause(tokenEx));
            writeInternalExceptionMetricTag(tokenEx);
            return CompletableFuture.completedFuture(new DeliveryOutcome.AccessTokenUnavailable());
        }
    }

    void trackDeliverySuccessMetrics() {
        writeHttpCodeMetricTags(HttpStatus.CREATED.value());
        cometMetrics.recordE2eEventLatencyAndExtendMetadata(
                subscriptionEventMessage, MetricNames.EndToEndLatencyCustomer, messageSource);
    }

    void trackRetryableHttpResponse(int statusCode, String reason) {
        deliverySpan.tag("redelivery", "true");
        trackUnsuccessfulResponseCommon(statusCode, reason, true);
    }

    void trackFailedHttpResponse(int statusCode, String reason) {
        deliverySpan.tag("statusCode", String.valueOf(statusCode));
        deliverySpan.tag("redelivery", "false");
        trackUnsuccessfulResponseCommon(statusCode, reason, false);
    }

    void trackTransportFailureMetricsAndTrace(Exception exception) {
        log.error("Error while sending http request to consumer for event with id {}: {}",
                subscriptionEventMessage.getUuid(), formatCause(exception));
        deliverySpan.error(exception);
        writeInternalExceptionMetricTag(exception);
    }

    private void trackUnsuccessfulResponseCommon(int statusCode, String reason, boolean shouldRedeliver) {
        writeHttpCodeMetricTags(statusCode);
        log.info("Response was not accepted for event with id {}: HTTP {}. Should redeliver: {}",
                subscriptionEventMessage.getUuid(), statusCode, shouldRedeliver);
        deliverySpan.error(new CallbackException(
                "Error while delivering event to callback '" + callbackUrlOrEmptyStr + "': " + reason, statusCode));
    }

    private void addTracing() {
        tracer.addTagsToSpanFromEventMessage(deliverySpan, subscriptionEventMessage);
        tracer.addTagsToSpanFromSubscriptionEventMessage(deliverySpan, subscriptionEventMessage);

        if (backoffInterval > 0) {
            deliverySpan.annotate(String.format("retry attempt %d", retryCount + 1));
            deliverySpan.annotate(String.format("waited %d milliseconds for backoff", backoffInterval));
        }
    }

    private void writeHttpCodeMetricTags(int httpCode) {
        var metricTags = metricsHelper.buildTagsFromSubscriptionEventMessage(subscriptionEventMessage)
                .and(TAG_HTTP_CODE, Integer.toString(httpCode));
        metricsHelper.getRegistry().counter(METRIC_CALLBACK_HTTP_CODE_COUNT, metricTags).increment();
    }

    private void writeInternalExceptionMetricTag(Exception exception) {
        var metricTags = metricsHelper.buildTagsFromSubscriptionEventMessage(subscriptionEventMessage)
                .and("exception_class", exception.getClass().getName());
        metricsHelper.getRegistry().counter(METRIC_INTERNAL_EXCEPTION_COUNT, metricTags).increment();
    }

    private String formatCause(Throwable exception) {
        return String.format("cause %s %s with Type %s",
                exception, exception.getMessage(), exception.getClass().getName());
    }
}
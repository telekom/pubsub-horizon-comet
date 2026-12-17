// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.horizon.comet.service;

import brave.Span;
import com.hazelcast.core.HazelcastInstanceNotActiveException;
import de.telekom.eni.pandora.horizon.cache.service.DeDuplicationService;
import de.telekom.eni.pandora.horizon.model.event.Status;
import de.telekom.eni.pandora.horizon.model.event.SubscriptionEventMessage;
import de.telekom.eni.pandora.horizon.model.meta.HorizonComponentId;
import de.telekom.eni.pandora.horizon.tracing.HorizonTracer;
import de.telekom.horizon.comet.cache.CallbackUrlCache;
import de.telekom.horizon.comet.cache.DeliveryTargetInformation;
import de.telekom.horizon.comet.config.CometConfig;
import de.telekom.horizon.comet.model.DeliveryOutcome;
import de.telekom.horizon.comet.model.DeliveryTaskRecord;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

@Slf4j
@Service
public class DeliveryService {

    private static final Set<String> SSE_DELIVERY_TYPES = Set.of("sse", "server_sent_event");

    private final ThreadPoolTaskExecutor deliveryTaskExecutor;
    private final ScheduledExecutorService redeliveryTaskExecutor;
    private final CometConfig cometConfig;
    private final HorizonTracer tracer;
    private final CallbackUrlCache callbackUrlCache;
    private final Map<String, Integer> retryCounts;
    private final StateService stateService;
    private final CircuitBreakerCacheService circuitBreakerCacheService;
    private final DeliveryTaskFactory deliveryTaskFactory;
    private final DeDuplicationService deDuplicationService;

    @Autowired
    public DeliveryService(
            CometConfig cometConfig,
            HorizonTracer tracer,
            CallbackUrlCache callbackUrlCache,
            StateService stateService,
            CircuitBreakerCacheService circuitBreakerCacheService,
            DeDuplicationService deDuplicationService,
            DeliveryTaskFactory deliveryTaskFactory,
            @Qualifier("deliveryTaskExecutor") ThreadPoolTaskExecutor deliveryTaskExecutor,
            @Qualifier("redeliveryExecutorService") ScheduledExecutorService redeliveryTaskExecutor
    ) {
        this.cometConfig = cometConfig;
        this.tracer = tracer;
        this.callbackUrlCache = callbackUrlCache;
        this.stateService = stateService;
        this.circuitBreakerCacheService = circuitBreakerCacheService;
        this.deliveryTaskFactory = deliveryTaskFactory;
        this.deDuplicationService = deDuplicationService;
        this.retryCounts = new HashMap<>();
        this.deliveryTaskExecutor = deliveryTaskExecutor;
        this.redeliveryTaskExecutor = redeliveryTaskExecutor;
    }

    @PreDestroy
    private void stopTaskExecutorWithTimeout() {
        deliveryTaskExecutor.shutdown();
        redeliveryTaskExecutor.shutdown();
    }

    public CompletableFuture<Void> deliver(SubscriptionEventMessage subscriptionEventMessage, HorizonComponentId messageSource) {
        return deliveryTaskExecutor
                .submitCompletable(
                        tracer.withCurrentTraceContext(() -> {
                            final var deliverySpan = tracer.startSpan("delivery");
                            deliverySpan.kind(Span.Kind.CLIENT);
                            final DeliveryTask deliveryTask;
                            try {
                                deliveryTask = createDeliveryTask(subscriptionEventMessage, 0, 0, deliverySpan, messageSource);
                            } catch (RuntimeException ex) {
                                log.error("Could not start delivery of event with id {}", subscriptionEventMessage.getUuid(), ex);
                                deliverySpan.error(ex);
                                return;
                            }
                            executeDeliveryTask(deliveryTask, subscriptionEventMessage, deliverySpan, messageSource);
                        })
                );
    }

    private DeliveryTask createDeliveryTask(
            SubscriptionEventMessage message,
            long backoffInterval,
            int retryCount,
            Span deliverySpan,
            HorizonComponentId messageSource
    ) {
        final var callbackUrl = getCallbackUrlOrEmptyStr(message);
        final var record = new DeliveryTaskRecord(message, callbackUrl, backoffInterval, retryCount, deliverySpan, messageSource);
        return deliveryTaskFactory.createNew(record);
    }

    private CompletableFuture<Void> executeDeliveryTask(DeliveryTask deliveryTask, SubscriptionEventMessage message, Span deliverySpan, HorizonComponentId messageSource) {
        deliveryTask
                .call()
                .thenAcceptAsync(
                        outcome -> handleDeliveryOutcome(deliveryTask, outcome, message, deliverySpan, messageSource),
                        deliveryTaskExecutor
                )
                .exceptionally(throwable -> {
                    log.error("Unexpected error handling delivery outcome for event with id {}", message.getUuid(), throwable);
                    return null;
                });

        return CompletableFuture.completedFuture(null);
    }

    private void handleDeliveryOutcome(DeliveryTask deliveryTask, DeliveryOutcome outcome, SubscriptionEventMessage message, Span deliverySpan, HorizonComponentId messageSource) {
        try (var ignored = tracer.withSpanInScope(deliverySpan)) {
            //@formatter:off
            switch (outcome) {
                case DeliveryOutcome.HttpResponseReceived(var statusCode, var reason) ->
                        handleHttpResponse(deliveryTask, deliverySpan, message, messageSource, statusCode, reason);

                case DeliveryOutcome.HttpRequestFailed(var ex) -> {
                    deliveryTask.trackTransportFailureMetricsAndTrace(ex);
                    redeliver(deliverySpan, message, messageSource, ex);
                }

                case DeliveryOutcome.RetryableFailure(var ex) ->
                        redeliver(deliverySpan, message, messageSource, ex);

                case DeliveryOutcome.CircuitBreakerOpen() ->
                        finishDeliveryWithStateWaiting(deliverySpan, message, null);

                case DeliveryOutcome.CallbackUrlMissing(var ex) ->
                        finishDeliveryWithStateFailedOnMissingCallbackUrl(deliverySpan, message, ex);

                case DeliveryOutcome.PermanentFailure(var ex) ->
                        finishDeliveryWithStateFailed(deliverySpan, message, ex);

                case DeliveryOutcome.AccessTokenUnavailable() ->
                        abortWithoutStateUpdate(deliverySpan, message.getUuid());
            }
            //@formatter:on
        }
    }

    private void handleHttpResponse(
            DeliveryTask deliveryTask,
            Span deliverySpan,
            SubscriptionEventMessage message,
            HorizonComponentId messageSource,
            int statusCode,
            String reason
    ) {
        if (cometConfig.getSuccessfulStatusCodes().contains(statusCode)) {
            deliveryTask.trackDeliverySuccessMetrics();
            finishDeliveryWithStateDelivered(deliverySpan, message);
            return;
        }

        // the try-catch block is to preserve the old behavior (which was assumingly not intentional)
        // ideally the CallbackUrlCache must handle all the exception cases
        final Optional<DeliveryTargetInformation> deliveryTargetInformation;
        try {
            deliveryTargetInformation = callbackUrlCache.getDeliveryTargetInformation(message.getSubscriptionId());
        } catch (Exception ex) {
            deliveryTask.trackFailedHttpResponse(statusCode, reason);
            finishDeliveryWithStateFailed(deliverySpan, message, ex);
            return;
        }

        final var shouldRedeliver = deliveryTargetInformation
                .map(DeliveryTargetInformation::getRetryableStatusCodes)
                .orElse(cometConfig.getRedeliveryStatusCodes())
                .contains(statusCode);

        if (shouldRedeliver) {
            deliveryTask.trackRetryableHttpResponse(statusCode, reason);
            redeliver(deliverySpan, message, messageSource, null);
        } else {
            deliveryTask.trackFailedHttpResponse(statusCode, reason);
            finishDeliveryWithStateFailed(deliverySpan, message, null);
        }
    }

    private void finishDeliveryWithStateUpdate(Span deliverySpan, String subscriptionEventMessageUuid, Runnable updateFn) {
        retryCounts.remove(subscriptionEventMessageUuid);
        try {
            updateFn.run();
        } finally {
            deliverySpan.finish();
            log.debug("Finished working on delivering message with id {}", subscriptionEventMessageUuid);
        }
    }

    private void finishDeliveryWithStateDelivered(Span deliverySpan, SubscriptionEventMessage message) {
        finishDeliveryWithStateUpdate(
                deliverySpan,
                message.getUuid(),
                () -> stateService
                        .updateState(Status.DELIVERED, message, null)
                        .thenAccept(result -> trackEventForDeduplication(message))
        );
    }

    private void finishDeliveryWithStateFailed(Span deliverySpan, SubscriptionEventMessage message, @Nullable Exception exception) {
        finishDeliveryWithStateUpdate(
                deliverySpan,
                message.getUuid(),
                () -> stateService
                        .updateState(Status.FAILED, message, exception)
                        .thenAccept(result -> trackEventForDeduplication(message))
        );
    }

    private void finishDeliveryWithStateFailedOnMissingCallbackUrl(Span deliverySpan, SubscriptionEventMessage message, Exception exception) {
        finishDeliveryWithStateUpdate(deliverySpan, message.getUuid(), () -> {
            var afterSendFuture = stateService.updateState(Status.FAILED, message, exception);
            var sseDeliveryType = callbackUrlCache
                    .getDeliveryTargetInformation(message.getSubscriptionId())
                    .map(DeliveryTargetInformation::getDeliveryType)
                    .filter(SSE_DELIVERY_TYPES::contains);

            if (sseDeliveryType.isPresent()) {
                log.warn("Event with id {} and deliveryType {} and error {} was skipped by deduplication",
                        message.getUuid(),
                        sseDeliveryType.get(),
                        exception.getClass().getSimpleName());
                return;
            }

            afterSendFuture.thenAccept(result -> trackEventForDeduplication(message));
        });
    }

    private void finishDeliveryWithStateWaiting(Span deliverySpan, SubscriptionEventMessage message, @Nullable Exception exception) {
        finishDeliveryWithStateUpdate(
                deliverySpan,
                message.getUuid(),
                () -> stateService.updateState(Status.WAITING, message, exception)
        );
    }

    private void abortWithoutStateUpdate(Span deliverySpan, String subscriptionEventMessageUuid) {
        retryCounts.remove(subscriptionEventMessageUuid);
        deliverySpan.finish();
        log.debug("Aborted delivery without state update for message with id {}", subscriptionEventMessageUuid);
    }

    private void redeliver(Span deliverySpan, SubscriptionEventMessage message, HorizonComponentId messageSource, @Nullable Exception exception) {
        final var eventUuid = message.getUuid();
        final var retryCount = retryCounts.getOrDefault(eventUuid, 0);
        if (retryCount >= cometConfig.getMaxRetries()) {
            log.info("Retries for event with id {} exhausted (Retry {}/{})", eventUuid, retryCount, cometConfig.getMaxRetries());
            deliverySpan.annotate("retries exhausted!");
            finishDeliveryOnRedeliveryFailure(deliverySpan, message, exception);
            return;
        }

        final var backoffInterval = increaseAndGetBackOffInterval(eventUuid); // increases retryCount by 1
        final var redeliverTask = createDeliveryTask(message, backoffInterval, retryCount, deliverySpan, messageSource);

        log.info("Scheduling redelivery task for event with id {} and a delay of {}ms (Retry {}/{})",
                eventUuid, backoffInterval, retryCount, cometConfig.getMaxRetries());

        try {
            redeliveryTaskExecutor.schedule(
                    tracer.withCurrentTraceContext(() ->
                            executeDeliveryTask(redeliverTask, message, deliverySpan, messageSource)),
                    backoffInterval,
                    TimeUnit.MILLISECONDS
            );
        } catch (Exception e) {
            log.warn("Unable to schedule redelivery for the message with uuid {}", eventUuid, e);
            finishDeliveryOnRedeliveryFailure(deliverySpan, message, exception);
        }
    }

    private void finishDeliveryOnRedeliveryFailure(Span deliverySpan, SubscriptionEventMessage message, @Nullable Exception exception) {
        if (isOptedOutFromCircuitBreaker(message.getSubscriptionId())) {
            finishDeliveryWithStateFailed(deliverySpan, message, exception);
        } else {
            openCircuitBreaker(message);
            finishDeliveryWithStateWaiting(deliverySpan, message, exception);
        }
    }

    private boolean isOptedOutFromCircuitBreaker(String subscriptionId) {
        return callbackUrlCache.getDeliveryTargetInformation(subscriptionId)
                .map(DeliveryTargetInformation::isOptOutCircuitBreaker)
                .orElse(false);
    }

    private void trackEventForDeduplication(SubscriptionEventMessage message) {
        try {
            var oldValue = deDuplicationService.track(message);
            log.debug("Message with id {} was DELIVERED/FAILED and {} tracked ({}) already for deduplication!",
                    message.getUuid(), Objects.nonNull(oldValue) ? "was" : "was NOT", oldValue);
        } catch (HazelcastInstanceNotActiveException hazelcastEx) {
            log.error("Hazelcast shutdown, wherefore we could not track deduplication for event with id {}",
                    message.getUuid(), hazelcastEx);
        } catch (Exception ex) {
            log.error("Unknown error, could not track deduplication for event with id {}!",
                    message.getUuid(), ex);
        }
    }

    private long increaseAndGetBackOffInterval(String uuid) {
        int retries = retryCounts.getOrDefault(uuid, 0);
        retryCounts.put(uuid, retries + 1);

        return Math.min(
                Math.round(Math.pow(cometConfig.getBackoffMultiplier(), retries) * cometConfig.getInitialBackoffIntervalInMs()),
                cometConfig.getMaxBackoffIntervalInMs()
        );
    }

    private String getCallbackUrlOrEmptyStr(SubscriptionEventMessage subscriptionEventMessage) {
        return callbackUrlCache.getDeliveryTargetInformation(subscriptionEventMessage.getSubscriptionId())
                .map(DeliveryTargetInformation::getUrl)
                .orElse("");
    }

    private void openCircuitBreaker(SubscriptionEventMessage subscriptionEventMessage) {
        circuitBreakerCacheService.openCircuitBreaker(
                subscriptionEventMessage.getSubscriptionId(),
                subscriptionEventMessage.getEvent().getType(),
                subscriptionEventMessage.getUuid(),
                subscriptionEventMessage.getEnvironment());
    }
}
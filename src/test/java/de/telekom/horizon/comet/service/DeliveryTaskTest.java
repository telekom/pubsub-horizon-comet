// Copyright 2026 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.horizon.comet.service;

import brave.Span;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hazelcast.core.HazelcastInstanceNotActiveException;
import de.telekom.eni.pandora.horizon.metrics.HorizonMetricsHelper;
import de.telekom.eni.pandora.horizon.model.event.SubscriptionEventMessage;
import de.telekom.eni.pandora.horizon.model.meta.HorizonComponentId;
import de.telekom.eni.pandora.horizon.tracing.DebugSpanWrapper;
import de.telekom.eni.pandora.horizon.tracing.HorizonTracer;
import de.telekom.horizon.comet.auth.OAuth2TokenCache;
import de.telekom.horizon.comet.client.RestClient;
import de.telekom.horizon.comet.config.CometConfig;
import de.telekom.horizon.comet.config.CometMetrics;
import de.telekom.horizon.comet.exception.CallbackUrlNotFoundException;
import de.telekom.horizon.comet.exception.CouldNotFetchAccessTokenException;
import de.telekom.horizon.comet.model.DeliveryOutcome;
import de.telekom.horizon.comet.model.DeliveryTaskRecord;
import de.telekom.horizon.comet.test.utils.ObjectGenerator;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.Message;
import org.apache.hc.core5.http.message.BasicHttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationContext;

import java.io.IOException;
import java.util.concurrent.ExecutionException;

import static de.telekom.eni.pandora.horizon.metrics.HorizonMetricsConstants.METRIC_CALLBACK_HTTP_CODE_COUNT;
import static de.telekom.eni.pandora.horizon.metrics.HorizonMetricsConstants.METRIC_INTERNAL_EXCEPTION_COUNT;
import static de.telekom.horizon.comet.test.utils.ObjectGenerator.TEST_SUBSCRIPTION_ID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DeliveryTaskTest {

    private static final String CALLBACK_URL = "https://localhost/artificial/testing/url/callback";

    @Mock
    private CometConfig cometConfig;
    @Mock
    private RestClient restClient;
    @Mock
    private CircuitBreakerCacheService circuitBreakerCacheService;
    @Mock
    private HorizonTracer tracer;
    @Mock
    private HorizonMetricsHelper metricsHelper;
    @Mock
    private CometMetrics cometMetrics;
    @Mock
    private Span deliverySpan;

    private DeliveryTaskFactory deliveryTaskFactory;
    private SubscriptionEventMessage eventMessage;

    @BeforeEach
    void setUp() {
        deliveryTaskFactory = new DeliveryTaskFactory(
                restClient,
                circuitBreakerCacheService,
                tracer,
                metricsHelper,
                cometMetrics
        );
        eventMessage = ObjectGenerator.generateCallbackSubscriptionEventMessage();
    }

    @Test
    @DisplayName("Skip callback and emit WAITING result on initial delivery when CircuitBreaker is OPEN")
    void shouldSkipCallbackAndEmitWaitingOnInitialDeliveryWhenCircuitBreakerOpen() throws ExecutionException, InterruptedException {
        // given
        when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(true);

        var record = new DeliveryTaskRecord(
                eventMessage,
                CALLBACK_URL,
                0L,
                0,
                deliverySpan,
                HorizonComponentId.UNSET
        );
        DeliveryTask task = deliveryTaskFactory.createNew(record);

        // when
        var result = task.call();
        assertTrue(result.isDone());
        assertFalse(result.isCancelled());
        assertFalse(result.isCompletedExceptionally());
        assertInstanceOf(DeliveryOutcome.CircuitBreakerOpen.class, result.get());

        verify(tracer).withSpanInScope(deliverySpan);
        verify(tracer).addTagsToSpanFromEventMessage(deliverySpan, eventMessage);
        verify(tracer).addTagsToSpanFromSubscriptionEventMessage(deliverySpan, eventMessage);

        verify(circuitBreakerCacheService).isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID);
        verify(deliverySpan).annotate("Circuit Breaker open! Delivery skipped");
        verify(deliverySpan).tag("result", "skipped due to open circuit breaker");
        verify(deliverySpan).tag("reason", "circuit_breaker_open");
        verify(deliverySpan, never()).finish();

        verifyNoInteractions(restClient, cometMetrics, metricsHelper);
    }

    @Test
    @DisplayName("Reuse span, annotate backoff, skip callback, and emit WAITING on redelivery when CircuitBreaker is OPEN")
    void shouldReuseSpanRecordBackoffAndEmitWaitingOnRedeliveryWhenCircuitBreakerOpen() throws ExecutionException, InterruptedException {
        // given
        long backoffInterval = 1500L;
        int retryCount = 2;
        when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(true);

        var record = new DeliveryTaskRecord(
                eventMessage,
                CALLBACK_URL,
                backoffInterval,
                retryCount,
                deliverySpan,
                HorizonComponentId.UNSET
        );
        DeliveryTask task = deliveryTaskFactory.createNew(record);

        // when
        var result = task.call();
        assertTrue(result.isDone());
        assertFalse(result.isCancelled());
        assertFalse(result.isCompletedExceptionally());
        assertInstanceOf(DeliveryOutcome.CircuitBreakerOpen.class, result.get());

        // then
        verify(tracer).withSpanInScope(deliverySpan);
        verify(tracer).addTagsToSpanFromEventMessage(deliverySpan, eventMessage);
        verify(tracer).addTagsToSpanFromSubscriptionEventMessage(deliverySpan, eventMessage);

        verify(deliverySpan).annotate("retry attempt 3");
        verify(deliverySpan).annotate("waited 1500 milliseconds for backoff");
        verify(deliverySpan).annotate("Circuit Breaker open! Delivery skipped");
        verify(deliverySpan).tag("result", "skipped due to open circuit breaker");
        verify(deliverySpan).tag("reason", "circuit_breaker_open");
        verify(deliverySpan, never()).finish();

        verifyNoInteractions(restClient, cometMetrics, metricsHelper);
    }

    @Nested
    @DisplayName("CircuitBreaker is NOT OPEN")
    class CircuitBreakerNotOpenTest {

        private SimpleMeterRegistry meterRegistry;

        @BeforeEach
        void setUpRestClient() throws IOException, CouldNotFetchAccessTokenException {
            meterRegistry = new SimpleMeterRegistry();
            setupRestClientWithResponseCallback();
        }

        @Test
        @DisplayName("Execute callback, record metrics, and emit DELIVERED on initial delivery when CircuitBreaker is closed")
        void shouldExecuteCallbackAndEmitDeliveredOnInitialDeliveryWhenCircuitBreakerClosed() throws Exception {
            // given
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);

            var record = new DeliveryTaskRecord(
                    eventMessage,
                    CALLBACK_URL,
                    0L,
                    0,
                    deliverySpan,
                    HorizonComponentId.UNSET
            );
            DeliveryTask task = deliveryTaskFactory.createNew(record);

            // when
            var result = task.call();
            assertTrue(result.isDone());
            assertFalse(result.isCancelled());
            assertFalse(result.isCompletedExceptionally());
            assertInstanceOf(DeliveryOutcome.HttpResponseReceived.class, result.get());

            // then
            verify(deliverySpan, never()).annotate(startsWith("retry attempt"));
            verify(deliverySpan, never()).annotate(startsWith("waited "));
            verify(deliverySpan, never()).annotate("Circuit Breaker open! Delivery skipped");
            verify(deliverySpan).annotate("make callback request");

            verify(restClient).callback(eq(eventMessage), eq(CALLBACK_URL), any());
        }

        @Test
        @DisplayName("Reuse span, annotate backoff, execute callback, and emit DELIVERED on redelivery when CircuitBreaker is closed")
        void shouldReuseSpanAndExecuteCallbackOnRedeliveryWhenCircuitBreakerClosed() throws Exception {
            // given
            long backoffInterval = 1500L;
            int retryCount = 2;
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);

            var record = new DeliveryTaskRecord(
                    eventMessage,
                    CALLBACK_URL,
                    backoffInterval,
                    retryCount,
                    deliverySpan,
                    HorizonComponentId.UNSET
            );
            DeliveryTask task = deliveryTaskFactory.createNew(record);

            // when
            var result = task.call();
            assertTrue(result.isDone());
            assertFalse(result.isCancelled());
            assertFalse(result.isCompletedExceptionally());
            assertInstanceOf(DeliveryOutcome.HttpResponseReceived.class, result.get());

            // then
            verify(deliverySpan).annotate("retry attempt 3");
            verify(deliverySpan).annotate("waited 1500 milliseconds for backoff");
            verify(deliverySpan).annotate("make callback request");
            verify(restClient).callback(eq(eventMessage), eq(CALLBACK_URL), any());
        }

        @Test
        @DisplayName("Skip callback, record exception metric, and emit FAILED when CircuitBreaker check throws HazelcastInstanceNotActiveException")
        void shouldEmitFailedWithoutCallbackWhenCircuitBreakerCheckThrowsHazelcastInactive() throws ExecutionException, InterruptedException {
            // given
            var hazelcastException = new HazelcastInstanceNotActiveException("Hazelcast inactive");
            reset(restClient, cometConfig);
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenThrow(hazelcastException);
            when(metricsHelper.buildTagsFromSubscriptionEventMessage(eventMessage)).thenReturn(Tags.empty());
            when(metricsHelper.getRegistry()).thenReturn(meterRegistry);

            var record = new DeliveryTaskRecord(
                    eventMessage,
                    CALLBACK_URL,
                    0L,
                    0,
                    deliverySpan,
                    HorizonComponentId.UNSET
            );
            DeliveryTask task = deliveryTaskFactory.createNew(record);

            // when
            var result = task.call();
            assertTrue(result.isDone());
            assertFalse(result.isCancelled());
            assertFalse(result.isCompletedExceptionally());
            assertInstanceOf(DeliveryOutcome.PermanentFailure.class, result.get());

            // then
            verifyNoInteractions(restClient, cometMetrics);
            verify(deliverySpan).error(hazelcastException);

            assertEquals(1.0, meterRegistry.get(METRIC_INTERNAL_EXCEPTION_COUNT)
                    .tag("exception_class", HazelcastInstanceNotActiveException.class.getName())
                    .counter()
                    .count());
        }
    }

    @Nested
    @DisplayName("Blank Callback URL")
    class BlankCallbackUrlTest {

        @Mock
        private DebugSpanWrapper callbackSpan;

        private SimpleMeterRegistry meterRegistry;

        @BeforeEach
        void setUpMetrics() {
            meterRegistry = new SimpleMeterRegistry();
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   ", "\t\n"})
        @DisplayName("Finish callback span, record exception metric, and emit non-retryable FAILED when callback URL is blank")
        void shouldEmitFailedWithCallbackUrlNotFoundExceptionWhenCallbackUrlIsBlank(String blankCallbackUrl) throws ExecutionException, InterruptedException {
            // given
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);
            when(metricsHelper.buildTagsFromSubscriptionEventMessage(eventMessage)).thenReturn(Tags.empty());
            when(metricsHelper.getRegistry()).thenReturn(meterRegistry);

            var record = new DeliveryTaskRecord(
                    eventMessage,
                    blankCallbackUrl,
                    0L,
                    0,
                    deliverySpan,
                    HorizonComponentId.UNSET
            );
            DeliveryTask task = deliveryTaskFactory.createNew(record);

            // when
            var result = task.call();
            assertTrue(result.isDone());
            assertFalse(result.isCancelled());
            assertFalse(result.isCompletedExceptionally());
            assertInstanceOf(DeliveryOutcome.CallbackUrlMissing.class, result.get());

            // then
            verify(deliverySpan, never()).annotate("make callback request");
            verify(tracer, never()).startDebugSpan("callback");
            verify(tracer, never()).withDebugSpanInScope(callbackSpan);
            verify(tracer, never()).addTagsToSpanFromEventMessage(callbackSpan, eventMessage);
            verify(tracer, never()).addTagsToSpanFromSubscriptionEventMessage(callbackSpan, eventMessage);

            verifyNoInteractions(restClient, cometMetrics, callbackSpan);

            verify(deliverySpan).error(any(CallbackUrlNotFoundException.class));
            verify(deliverySpan, never()).finish();

            assertEquals(1.0, meterRegistry.get(METRIC_INTERNAL_EXCEPTION_COUNT)
                    .tag("exception_class", CallbackUrlNotFoundException.class.getName())
                    .counter()
                    .count());
            assertNull(meterRegistry.find(METRIC_CALLBACK_HTTP_CODE_COUNT).counter());
        }
    }

    @Nested
    @DisplayName("Branch 4.4: Invalid Callback URI Syntax")
    class InvalidCallbackUriTest {

        @Mock
        private DebugSpanWrapper callbackSpan;
        @Mock
        private OAuth2TokenCache oAuth2TokenCache;
        @Mock
        private CloseableHttpAsyncClient httpClient;
        @Mock
        private ObjectMapper objectMapper;
        @Mock
        private ApplicationContext applicationContext;

        private SimpleMeterRegistry meterRegistry;
        private DeliveryTaskFactory realRestClientTaskFactory;

        @BeforeEach
        void setUpRealRestClient() throws InterruptedException {
            meterRegistry = new SimpleMeterRegistry();
            RestClient realRestClient = new RestClient(
                    cometConfig,
                    tracer,
                    oAuth2TokenCache,
                    httpClient,
                    objectMapper,
                    applicationContext
            );
            clearInvocations(oAuth2TokenCache);

            realRestClientTaskFactory = new DeliveryTaskFactory(
                    realRestClient,
                    circuitBreakerCacheService,
                    tracer,
                    metricsHelper,
                    cometMetrics
            );
        }

        @ParameterizedTest
        @ValueSource(strings = {"http://invalid url", "://missing-scheme"})
        @DisplayName("Finish callback span, record IllegalArgumentException metric, and emit non-retryable FAILED on invalid URI syntax")
        void shouldEmitFailedWithIllegalArgumentExceptionWhenCallbackUrlHasInvalidUriSyntax(String invalidCallbackUrl) throws JsonProcessingException, ExecutionException, InterruptedException {
            // given
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);
            when(metricsHelper.buildTagsFromSubscriptionEventMessage(eventMessage)).thenReturn(Tags.empty());
            when(metricsHelper.getRegistry()).thenReturn(meterRegistry);

            var record = new DeliveryTaskRecord(
                    eventMessage,
                    invalidCallbackUrl,
                    0L,
                    0,
                    deliverySpan,
                    HorizonComponentId.UNSET
            );
            DeliveryTask task = realRestClientTaskFactory.createNew(record);

            // when
            var result = task.call();
            assertTrue(result.isDone());
            assertFalse(result.isCancelled());
            assertFalse(result.isCompletedExceptionally());
            assertInstanceOf(DeliveryOutcome.PermanentFailure.class, result.get());

            // then
            verify(deliverySpan).annotate("make callback request");

            verifyNoInteractions(oAuth2TokenCache, httpClient, cometMetrics, callbackSpan);

            verify(objectMapper).writeValueAsBytes(any());

            verify(deliverySpan).error(any(IllegalArgumentException.class));
            verify(deliverySpan, never()).finish();

            assertEquals(1.0, meterRegistry.get(METRIC_INTERNAL_EXCEPTION_COUNT)
                    .tag("exception_class", IllegalArgumentException.class.getName())
                    .counter()
                    .count());
            assertNull(meterRegistry.find(METRIC_CALLBACK_HTTP_CODE_COUNT).counter());
        }
    }

    private void setupRestClientWithResponseCallback() throws IOException, CouldNotFetchAccessTokenException {
        final var successfulStatusCode = 201;
        reset(restClient);
        doAnswer(invocation -> {
            invocation.<FutureCallback<Message<HttpResponse,Void>>>getArgument(2).completed(new Message<>(new BasicHttpResponse(successfulStatusCode)));
            return null;
        }).when(restClient).callback(any(), anyString(), any());
    }
}
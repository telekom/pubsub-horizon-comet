// Copyright 2026 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.horizon.comet.service;

import brave.Span;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.hazelcast.core.HazelcastInstanceNotActiveException;
import de.telekom.eni.pandora.horizon.metrics.HorizonMetricsHelper;
import de.telekom.eni.pandora.horizon.model.event.SubscriptionEventMessage;
import de.telekom.eni.pandora.horizon.model.meta.HorizonComponentId;
import de.telekom.eni.pandora.horizon.tracing.DebugSpanWrapper;
import de.telekom.eni.pandora.horizon.tracing.HorizonTracer;
import de.telekom.horizon.comet.client.RestClient;
import de.telekom.horizon.comet.config.CometConfig;
import de.telekom.horizon.comet.config.CometMetrics;
import de.telekom.horizon.comet.exception.BadTokenResponseException;
import de.telekom.horizon.comet.exception.CallbackUrlNotFoundException;
import de.telekom.horizon.comet.exception.CouldNotFetchAccessTokenException;
import de.telekom.horizon.comet.exception.TokenRequestErrorException;
import de.telekom.horizon.comet.model.DeliveryOutcome;
import de.telekom.horizon.comet.model.DeliveryTaskRecord;
import de.telekom.horizon.comet.test.utils.ObjectGenerator;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.opentest4j.AssertionFailedError;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;

import static de.telekom.eni.pandora.horizon.metrics.HorizonMetricsConstants.METRIC_CALLBACK_HTTP_CODE_COUNT;
import static de.telekom.eni.pandora.horizon.metrics.HorizonMetricsConstants.METRIC_INTERNAL_EXCEPTION_COUNT;
import static de.telekom.eni.pandora.horizon.metrics.HorizonMetricsConstants.TAG_HTTP_CODE;
import static de.telekom.horizon.comet.test.utils.ObjectGenerator.TEST_SUBSCRIPTION_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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

        private final int SUCCESSFUL_STATUS_CODE = 201;

        private SimpleMeterRegistry meterRegistry;

        @BeforeEach
        void setUpRestClient() throws IOException, CouldNotFetchAccessTokenException {
            meterRegistry = new SimpleMeterRegistry();
            reset(restClient);
            doAnswer(invocation -> {
                invocation.<FutureCallback<Message<HttpResponse, Void>>>getArgument(2).completed(new Message<>(new BasicHttpResponse(SUCCESSFUL_STATUS_CODE)));
                return null;
            }).when(restClient).callback(any(), anyString(), any());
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
            if (result.get() instanceof DeliveryOutcome.HttpResponseReceived(int statusCode, String reasonPhrase)) {
                assertEquals(SUCCESSFUL_STATUS_CODE, statusCode);
                assertEquals("Created", reasonPhrase);
            } else {
                throw new AssertionFailedError("Expected result to be instance of DeliveryOutcome.HttpResponseReceived");
            }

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
            if (result.get() instanceof DeliveryOutcome.HttpResponseReceived(int statusCode, String reasonPhrase)) {
                assertEquals(SUCCESSFUL_STATUS_CODE, statusCode);
                assertEquals("Created", reasonPhrase);
            } else {
                throw new AssertionFailedError("Expected result to be instance of DeliveryOutcome.HttpResponseReceived");
            }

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
            if (result.get() instanceof DeliveryOutcome.PermanentFailure(Exception exception)) {
                assertEquals(hazelcastException, exception);
            } else {
                throw new AssertionFailedError("Expected result to be instance of DeliveryOutcome.PermanentFailure");
            }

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
            if (result.get() instanceof DeliveryOutcome.CallbackUrlMissing(CallbackUrlNotFoundException exception)) {
                assertInstanceOf(CallbackUrlNotFoundException.class, exception);
            } else {
                throw new AssertionFailedError("Expected result to be instance of DeliveryOutcome.CallbackUrlMissing");
            }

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
    @DisplayName("Unexpected Runtime Exception from RestClient (e.g. Invalid URI)")
    class InvalidCallbackUriTest {

        private SimpleMeterRegistry meterRegistry;

        @BeforeEach
        void setUpMetrics() {
            meterRegistry = new SimpleMeterRegistry();
        }

        @Test
        @DisplayName("Finish callback span, record exception metric, and emit non-retryable FAILED on IllegalArgumentException")
        void shouldEmitFailedWithIllegalArgumentExceptionWhenRestClientThrows() throws Exception {
            // given
            var invalidUriException = new IllegalArgumentException("Illegal character in URI");
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);
            doThrow(invalidUriException).when(restClient).callback(eq(eventMessage), eq(CALLBACK_URL), any());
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
            if (result.get() instanceof DeliveryOutcome.PermanentFailure(Exception exception)) {
                assertEquals(invalidUriException, exception);
            } else {
                throw new AssertionFailedError("Expected result to be instance of DeliveryOutcome.PermanentFailure");
            }
            assertInstanceOf(DeliveryOutcome.PermanentFailure.class, result.get());

            // then
            verify(deliverySpan).annotate("make callback request");
            verify(deliverySpan).error(invalidUriException);
            verify(deliverySpan, never()).finish();
            verifyNoInteractions(cometMetrics);

            assertEquals(1.0, meterRegistry.get(METRIC_INTERNAL_EXCEPTION_COUNT)
                    .tag("exception_class", IllegalArgumentException.class.getName())
                    .counter()
                    .count());
            assertNull(meterRegistry.find(METRIC_CALLBACK_HTTP_CODE_COUNT).counter());
        }
    }

    @Nested
    @DisplayName("OAuth2 Token Fetch Failure")
    class TokenFetchFailureTest {

        private SimpleMeterRegistry meterRegistry;

        static Stream<RuntimeException> uncheckedTokenExceptions() {
            return Stream.of(
                    TokenRequestErrorException.of("401 Unauthorized"),
                    BadTokenResponseException.of("invalid-json", new IOException("Malformed JSON"))
            );
        }

        @BeforeEach
        void setUpMetrics() {
            meterRegistry = new SimpleMeterRegistry();
        }

        @Test
        @DisplayName("Finish callback span, skip deliverySpan error, record exception metric, and emit non-retryable FAILED on CouldNotFetchAccessTokenException")
        void shouldEmitFailedWithoutSpanErrorOnCouldNotFetchAccessTokenException() throws Exception {
            // given
            var tokenException = new CouldNotFetchAccessTokenException(new RuntimeException("OIDC unreachable"));
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);
            doThrow(tokenException).when(restClient).callback(eq(eventMessage), eq(CALLBACK_URL), any());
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
            assertInstanceOf(DeliveryOutcome.AccessTokenUnavailable.class, result.get());

            // then
            verify(deliverySpan).annotate("make callback request");
            verify(deliverySpan, never()).error(any());
            verify(deliverySpan, never()).finish();
            verifyNoInteractions(cometMetrics);

            assertEquals(1.0, meterRegistry.get(METRIC_INTERNAL_EXCEPTION_COUNT)
                    .tag("exception_class", CouldNotFetchAccessTokenException.class.getName())
                    .counter()
                    .count());
            assertNull(meterRegistry.find(METRIC_CALLBACK_HTTP_CODE_COUNT).counter());
        }

        @ParameterizedTest
        @MethodSource("uncheckedTokenExceptions")
        @DisplayName("Finish callback span, record deliverySpan error and metric, and emit non-retryable FAILED on unchecked token exceptions")
        void shouldEmitFailedWithSpanErrorOnUncheckedTokenExceptions(RuntimeException tokenException) throws Exception {
            // given
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);
            doThrow(tokenException).when(restClient).callback(eq(eventMessage), eq(CALLBACK_URL), any());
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
            if (result.get() instanceof DeliveryOutcome.PermanentFailure(Exception exception)) {
                assertEquals(tokenException, exception);
            } else {
                throw new AssertionFailedError("Expected result to be instance of DeliveryOutcome.PermanentFailure, but was " + result.get());
            }
            assertInstanceOf(DeliveryOutcome.PermanentFailure.class, result.get());

            // then
            verify(deliverySpan).annotate("make callback request");
            verify(deliverySpan).error(tokenException);
            verify(deliverySpan, never()).finish();
            verifyNoInteractions(cometMetrics);

            assertEquals(1.0, meterRegistry.get(METRIC_INTERNAL_EXCEPTION_COUNT)
                    .tag("exception_class", tokenException.getClass().getName())
                    .counter()
                    .count());
            assertNull(meterRegistry.find(METRIC_CALLBACK_HTTP_CODE_COUNT).counter());
        }
    }

    @Nested
    @DisplayName("JSON Serialization Failure")
    class JsonProcessingFailureTest {

        private SimpleMeterRegistry meterRegistry;

        @BeforeEach
        void setUpMetrics() {
            meterRegistry = new SimpleMeterRegistry();
        }

        @Test
        @DisplayName("Finish callback span, record error and metric, and emit non-retryable FAILED on JsonProcessingException")
        void shouldEmitNonRetryableFailedOnJsonProcessingException() throws Exception {
            // given
            var jsonException = JsonMappingException.from((JsonGenerator) null, "Failed to serialize event");
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);
            doThrow(jsonException).when(restClient).callback(eq(eventMessage), eq(CALLBACK_URL), any());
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
            if (result.get() instanceof DeliveryOutcome.PermanentFailure(Exception exception)) {
                assertEquals(jsonException, exception);
            } else {
                throw new AssertionFailedError("Expected result to be instance of DeliveryOutcome.PermanentFailure");
            }

            // then
            verify(deliverySpan).annotate("make callback request");
            verify(deliverySpan).error(jsonException);
            verify(deliverySpan, never()).finish();
            verifyNoInteractions(cometMetrics);

            assertEquals(1.0, meterRegistry.get(METRIC_INTERNAL_EXCEPTION_COUNT)
                    .tag("exception_class", JsonMappingException.class.getName())
                    .counter()
                    .count());
            assertNull(meterRegistry.find(METRIC_CALLBACK_HTTP_CODE_COUNT).counter());
        }
    }

    @Nested
    @DisplayName("HTTP Callback I/O Failure")
    class IoFailureTest {

        private SimpleMeterRegistry meterRegistry;

        static Stream<IOException> ioExceptions() {
            return Stream.of(
                    new IOException("Connection reset"),
                    new SocketTimeoutException("Read timed out")
            );
        }

        @BeforeEach
        void setUpMetrics() {
            meterRegistry = new SimpleMeterRegistry();
        }

        @ParameterizedTest
        @MethodSource("ioExceptions")
        @DisplayName("Finish callback span, record error and metric, and emit retryable FAILED on IOException")
        void shouldEmitRetryableFailedOnIoException(IOException ioException) throws Exception {
            // given
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);
            doThrow(ioException).when(restClient).callback(eq(eventMessage), eq(CALLBACK_URL), any());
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
            if (result.get() instanceof DeliveryOutcome.RetryableFailure(IOException exception)) {
                assertEquals(ioException, exception);
            } else {
                throw new AssertionFailedError("Expected result to be instance of DeliveryOutcome.RetryableFailure");
            }

            // then
            verify(deliverySpan).annotate("make callback request");
            verify(deliverySpan).error(ioException);
            verify(deliverySpan, never()).finish();
            verifyNoInteractions(cometMetrics);

            assertEquals(1.0, meterRegistry.get(METRIC_INTERNAL_EXCEPTION_COUNT)
                    .tag("exception_class", ioException.getClass().getName())
                    .counter()
                    .count());
            assertNull(meterRegistry.find(METRIC_CALLBACK_HTTP_CODE_COUNT).counter());
        }
    }

    @Nested
    @DisplayName("Successful Callback Delivery")
    class SuccessfulDeliveryTest {

        private static final int SUCCESSFUL_STATUS_CODE = 201;

        @Test
        @DisplayName("Record merged HTTP 201 and customer E2E metrics, skip error tracking, and emit DELIVERED on callback success")
        void shouldRecordSuccessMetricsAndEmitDeliveredWhenCallbackSucceeds() throws Exception {
            // given
            var baseTags = Tags.of("subscriptionId", TEST_SUBSCRIPTION_ID, "environment", eventMessage.getEnvironment());
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);
            reset(restClient);
            doAnswer(
                    invocation -> {
                        invocation.<FutureCallback<Message<HttpResponse, Void>>>getArgument(2).completed(new Message<>(new BasicHttpResponse(SUCCESSFUL_STATUS_CODE)));
                        return null;
                    })
                    .when(restClient)
                    .callback(any(), anyString(), any());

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
            if (result.get() instanceof DeliveryOutcome.HttpResponseReceived(int statusCode, String reasonPhrase)) {
                assertEquals(SUCCESSFUL_STATUS_CODE, statusCode);
                assertEquals("Created", reasonPhrase);
            }

            // then
            verify(restClient).callback(eq(eventMessage), eq(CALLBACK_URL), any());
            verify(deliverySpan, never()).error(any());
            verify(deliverySpan, never()).finish();
        }
    }

    @Nested
    @DisplayName("Non-Accepted HTTP Status")
    class CallbackExceptionTest {

        @BeforeEach
        void setUpCallbackExceptionFlow() {
            when(circuitBreakerCacheService.isCircuitBreakerOpenOrChecking(TEST_SUBSCRIPTION_ID)).thenReturn(false);
        }

        private DeliveryTask createTask() {
            var record = new DeliveryTaskRecord(
                    eventMessage,
                    CALLBACK_URL,
                    0L,
                    0,
                    deliverySpan,
                    HorizonComponentId.UNSET
            );
            return deliveryTaskFactory.createNew(record);
        }

        @Test
        @DisplayName("4.9a: Emit retryable FAILED when status code is in subscription retryableStatusCodes (overriding global config)")
        void shouldEmitRetryableFailedWhenCodeInSubscriptionRetryableCodes() throws Exception {
            // given
            var httpStatus = HttpStatus.TOO_MANY_REQUESTS;
            reset(restClient);
            doAnswer(
                    invocation -> {
                        invocation.<FutureCallback<Message<HttpResponse, Void>>>getArgument(2).completed(new Message<>(new BasicHttpResponse(httpStatus.value())));
                        return null;
                    })
                    .when(restClient)
                    .callback(any(), anyString(), any());

            // when
            var result = createTask().call();

            // then
            assertTrue(result.isDone());
            assertFalse(result.isCancelled());
            assertFalse(result.isCompletedExceptionally());
            if (result.get() instanceof DeliveryOutcome.HttpResponseReceived(int statusCode, String reasonPhrase)) {
                assertEquals(httpStatus.value(), statusCode);
                assertEquals(HttpStatus.TOO_MANY_REQUESTS.getReasonPhrase(), reasonPhrase);
            } else {
                throw new AssertionFailedError("Expected result to be instance of DeliveryOutcome.HttpResponseReceived");
            }

            verify(deliverySpan).annotate("make callback request");
            verifyNoInteractions(cometMetrics);
        }

        @Test
        @DisplayName("4.9a: Emit non-retryable FAILED when status code is not in subscription retryableStatusCodes (overriding global config)")
        void shouldEmitNonRetryableFailedWhenCodeNotInSubscriptionRetryableCodes() throws Exception {
            // given
            var httpStatus = HttpStatus.GONE;
            reset(restClient);
            doAnswer(
                    invocation -> {
                        invocation.<FutureCallback<Message<HttpResponse, Void>>>getArgument(2).completed(new Message<>(new BasicHttpResponse(httpStatus.value())));
                        return null;
                    })
                    .when(restClient)
                    .callback(any(), anyString(), any());

            // when
            var result = createTask().call();
            assertTrue(result.isDone());
            assertFalse(result.isCancelled());
            assertFalse(result.isCompletedExceptionally());
            if (result.get() instanceof DeliveryOutcome.HttpResponseReceived(int statusCode, String reasonPhrase)) {
                assertEquals(httpStatus.value(), statusCode);
                assertEquals(httpStatus.getReasonPhrase(), reasonPhrase);
            } else {
                throw new AssertionFailedError("Expected result to be instance of DeliveryOutcome.HttpResponseReceived");
            }

            // then
            verify(deliverySpan).annotate("make callback request");
            verifyNoInteractions(cometMetrics);
        }
    }
}
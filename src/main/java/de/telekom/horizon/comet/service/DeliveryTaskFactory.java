// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.horizon.comet.service;

import de.telekom.eni.pandora.horizon.metrics.HorizonMetricsHelper;
import de.telekom.eni.pandora.horizon.tracing.HorizonTracer;
import de.telekom.horizon.comet.client.RestClient;
import de.telekom.horizon.comet.config.CometMetrics;
import de.telekom.horizon.comet.model.DeliveryTaskRecord;
import org.springframework.stereotype.Component;

@Component
public class DeliveryTaskFactory {

    private final RestClient restClient;

    private final CircuitBreakerCacheService circuitBreakerCacheService;
    private final HorizonTracer tracer;
    private final HorizonMetricsHelper metricsHelper;
    private final CometMetrics cometMetrics;

    public DeliveryTaskFactory(
            RestClient restClient,
            CircuitBreakerCacheService circuitBreakerCacheService,
            HorizonTracer tracer,
            HorizonMetricsHelper metricsHelper,
            CometMetrics cometMetrics
    ) {
        this.restClient = restClient;
        this.circuitBreakerCacheService = circuitBreakerCacheService;
        this.tracer = tracer;
        this.metricsHelper = metricsHelper;
        this.cometMetrics = cometMetrics;
    }

    public DeliveryTask createNew(final DeliveryTaskRecord deliveryTaskRecord) {
        return new DeliveryTask(
                deliveryTaskRecord,
                restClient,
                circuitBreakerCacheService,
                tracer,
                metricsHelper,
                cometMetrics
        );
    }
}
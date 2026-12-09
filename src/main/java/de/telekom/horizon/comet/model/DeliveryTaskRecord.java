// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.horizon.comet.model;

import brave.Span;
import de.telekom.eni.pandora.horizon.model.event.SubscriptionEventMessage;
import de.telekom.eni.pandora.horizon.model.meta.HorizonComponentId;

public record DeliveryTaskRecord(
        SubscriptionEventMessage subscriptionEventMessage,
        String callbackUrl,
        long backoffInterval,
        int retryCount,
        Span deliverySpan,
        HorizonComponentId messageSource
) {
}
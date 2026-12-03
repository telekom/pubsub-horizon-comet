// Copyright 2026 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.horizon.comet.model;

import brave.Span;
import org.jspecify.annotations.Nullable;

public sealed interface DeliveryOutcome {

    @Nullable Span deliverySpan();

    record Delivered(@Nullable Span deliverySpan) implements DeliveryOutcome {}

    record Waiting(@Nullable Span deliverySpan) implements DeliveryOutcome {}

    record Failed(@Nullable Exception exception, @Nullable Span deliverySpan) implements DeliveryOutcome {}

    record FailedWithoutDeduplication(Exception exception, @Nullable Span deliverySpan) implements DeliveryOutcome {}

    record Retry(@Nullable Exception exception, @Nullable Span deliverySpan) implements DeliveryOutcome {}

    record Aborted(Exception exception, @Nullable Span deliverySpan) implements DeliveryOutcome {}
}
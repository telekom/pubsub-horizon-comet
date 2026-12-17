// Copyright 2026 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.horizon.comet.model;

import de.telekom.horizon.comet.exception.CallbackUrlNotFoundException;

import java.io.IOException;

public sealed interface DeliveryOutcome {

    record CircuitBreakerOpen() implements DeliveryOutcome {}

    record CallbackUrlMissing(CallbackUrlNotFoundException exception) implements DeliveryOutcome {}

    record PermanentFailure(Exception exception) implements DeliveryOutcome {}

    record RetryableFailure(IOException exception) implements DeliveryOutcome {}

    record AccessTokenUnavailable() implements DeliveryOutcome {}

    record HttpResponseReceived(int statusCode, String reasonPhrase) implements DeliveryOutcome {}

    record HttpRequestFailed(Exception exception) implements DeliveryOutcome {}
}
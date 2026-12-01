/*
 * Copyright (c) 2026, WSO2 LLC. (https://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.lib.asb.observability;

import io.ballerina.runtime.observability.ObserverContext;

import static io.ballerina.lib.asb.observability.AsbObservabilityConstants.NONE;

/**
 * Observer context of an {@code event_*} metric, with the identity and server tags set.
 *
 * @since 3.11.0
 */
class AsbEventObserverContext extends ObserverContext {

    AsbEventObserverContext(String type, String serverAddress, String serverPort) {
        addTag(AsbObservabilityConstants.TAG_MODULE, AsbObservabilityConstants.MODULE_ASB);
        addTag(AsbObservabilityConstants.TAG_PROTOCOL, AsbObservabilityConstants.PROTOCOL_AMQP);
        addTag(AsbObservabilityConstants.TAG_TYPE, type);
        addTag(AsbObservabilityConstants.TAG_SERVER_ADDRESS, serverAddress != null ? serverAddress : NONE);
        addTag(AsbObservabilityConstants.TAG_SERVER_PORT, serverPort != null ? serverPort : NONE);
    }

    AsbEventObserverContext(String type, String serverAddress, String serverPort, String destination,
                            String destinationKind) {
        this(type, serverAddress, serverPort);
        addTag(AsbObservabilityConstants.TAG_DESTINATION_TEMPLATE,
                destination != null && !destination.isEmpty() ? destination : NONE);
        addTag(AsbObservabilityConstants.TAG_DESTINATION_KIND, destinationKind != null ? destinationKind : NONE);
    }
}

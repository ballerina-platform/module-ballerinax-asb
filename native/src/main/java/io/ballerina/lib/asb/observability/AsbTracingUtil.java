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

import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusReceivedMessage;
import io.ballerina.lib.asb.util.ModuleUtils;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.Module;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;
import io.opentelemetry.api.trace.StatusCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.ballerina.lib.asb.observability.AsbObservabilityConstants.NONE;

/**
 * Distributed tracing of the Azure Service Bus connector. Failures are logged at debug level and never affect
 * messaging.
 *
 * @since 3.11.0
 */
public final class AsbTracingUtil {

    private static final Logger log = LoggerFactory.getLogger(AsbTracingUtil.class);

    private static final String TRACEPARENT = "traceparent";
    private static final List<String> TRACE_HEADERS = List.of(TRACEPARENT, "tracestate", "baggage");
    // The trace context of the span that handed a message out, kept on the received message record or the Caller
    private static final String NATIVE_SPAN_CONTEXT = "AsbSpanContext";

    private AsbTracingUtil() {
    }

    /**
     * Tags the call that is running now and returns its observer context. Call it before the call yields, as the
     * context belongs to the calling strand.
     */
    public static ObserverContext startCall(Environment env, AsbEventObserver observer) {
        ObserverContext context = observer.tagRuntimeCall(env);
        BSpan span = spanOf(context);
        if (span != null) {
            try {
                span.addTags(standardSpanTags(observer));
            } catch (Throwable t) {
                log.debug("Failed to tag an Azure Service Bus call", t);
            }
        }
        return context;
    }

    /**
     * Adds the trace context of the call to the application properties of an outgoing message. Properties the
     * application set win.
     */
    public static void injectTraceContext(ObserverContext context, ServiceBusMessage message) {
        BSpan span = spanOf(context);
        if (span == null || message == null) {
            return;
        }
        try {
            Map<String, Object> properties = message.getApplicationProperties();
            span.extractContextAsHttpHeaders().forEach(properties::putIfAbsent);
        } catch (Throwable t) {
            log.debug("Failed to inject the trace context into an Azure Service Bus message", t);
        }
    }

    /**
     * Tags the span of a send, schedule or sendBatch with the messages it sends.
     */
    public static void tracePublish(ObserverContext context, Collection<ServiceBusMessage> messages) {
        BSpan span = spanOf(context);
        if (span == null || messages == null) {
            return;
        }
        try {
            if (messages.size() == 1) {
                span.addTags(messageTags(messages.iterator().next()));
            } else {
                span.addTag(AsbObservabilityConstants.TAG_EVENT_BATCH_SIZE, String.valueOf(messages.size()));
            }
        } catch (Throwable t) {
            log.debug("Failed to trace an Azure Service Bus publish", t);
        }
    }

    /**
     * Tags the span of a receive call with the messages it returned and links it to the span that published each of
     * them. A link is used because the receive span already has its own parent.
     */
    public static void traceReceive(ObserverContext context, List<ServiceBusReceivedMessage> messages,
                                    boolean batch) {
        BSpan span = spanOf(context);
        if (span == null || messages == null) {
            return;
        }
        try {
            if (batch) {
                span.addTag(AsbObservabilityConstants.TAG_EVENT_BATCH_SIZE, String.valueOf(messages.size()));
            } else if (messages.size() == 1) {
                span.addTags(deliveryTags(messages.get(0)));
            }
            messages.stream().limit(AsbObservabilityConstants.MAX_SPAN_LINKS).forEach(message -> {
                Map<String, String> traceContext = traceHeadersOf(message.getApplicationProperties());
                if (!traceContext.isEmpty()) {
                    new AsbSpanLink(traceContext, linkAttributes(message)).addTo(span);
                }
            });
        } catch (Throwable t) {
            log.debug("Failed to trace an Azure Service Bus receive", t);
        }
    }

    /**
     * Keeps the trace context of the receive span on a received message record, so that its settlement can link to
     * it.
     */
    public static void rememberSpan(ObserverContext context, BMap<?, ?> record) {
        BSpan span = spanOf(context);
        if (span == null || record == null) {
            return;
        }
        try {
            record.addNativeData(NATIVE_SPAN_CONTEXT, span.extractContextAsHttpHeaders());
        } catch (Throwable t) {
            log.debug("Failed to keep the span of an Azure Service Bus receive", t);
        }
    }

    /**
     * Tags the span of a settlement and links it to the span that published the message and to the span that handed
     * it out, unless one of them is already its parent.
     */
    public static void traceSettlement(ObserverContext context, String outcome, ServiceBusReceivedMessage message,
                                       Object handedOutBy) {
        BSpan span = spanOf(context);
        if (span == null) {
            return;
        }
        try {
            Map<String, String> tags = new HashMap<>();
            tags.put(AsbObservabilityConstants.TAG_EVENT_STAGE, AsbObservabilityConstants.STAGE_SETTLED);
            tags.put(AsbObservabilityConstants.TAG_EVENT_OUTCOME, outcome);
            if (message != null) {
                tags.put(AsbObservabilityConstants.TAG_EVENT_POSITION, String.valueOf(message.getSequenceNumber()));
                putIfPresent(tags, AsbObservabilityConstants.TAG_EVENT_ID, message.getMessageId());
            }
            span.addTags(tags);
            Map<String, String> parentContext = traceContextOfParent(context);
            if (message != null) {
                Map<String, String> publishContext = traceHeadersOf(message.getApplicationProperties());
                if (!publishContext.isEmpty() && !AsbSpanLink.sameSpan(publishContext, parentContext)) {
                    new AsbSpanLink(publishContext, linkAttributes(message)).addTo(span);
                }
            }
            Map<String, String> handOutContext = spanContextOf(handedOutBy);
            if (!handOutContext.isEmpty() && !AsbSpanLink.sameSpan(handOutContext, parentContext)) {
                new AsbSpanLink(handOutContext, message == null ? Map.of() : linkAttributes(message)).addTo(span);
            }
        } catch (Throwable t) {
            log.debug("Failed to trace an Azure Service Bus settlement", t);
        }
    }

    /**
     * Creates the observer context of a listener handler run, for the strand properties under
     * {@link ObservabilityConstants#KEY_OBSERVER_CONTEXT}. The runtime starts the handler span from it, as a child
     * of the span that published the message.
     */
    public static ObserverContext createHandlerContext(AsbEventObserver observer, ServiceBusReceivedMessage message,
                                                       String handlerName) {
        if (!ObserveUtils.isObservabilityEnabled()) {
            return null;
        }
        try {
            ObserverContext context = ObserveUtils.isTracingEnabled()
                    ? new AsbDeliveryObserverContext(observer, message)
                    : new ObserverContext();
            observer.tagRuntimeContext(context);
            context.addTag(AsbObservabilityConstants.TAG_HANDLER_NAME, handlerName);
            return context;
        } catch (Throwable t) {
            log.debug("Failed to create the observer context of an Azure Service Bus handler", t);
            return null;
        }
    }

    /**
     * Keeps the trace context of the handler span on the Caller passed to it, so that a settlement made outside the
     * handler can link to it.
     */
    public static void rememberHandler(ObserverContext handlerContext, BObject caller) {
        if (handlerContext instanceof AsbDeliveryObserverContext && caller != null) {
            caller.addNativeData(NATIVE_SPAN_CONTEXT, handlerContext);
        }
    }

    /**
     * Starts the span of a settlement the listener makes on its own when auto-complete is enabled. The handler has
     * returned, so the span starts after its parent ends.
     */
    public static BSpan startAutoSettleSpan(ObserverContext handlerContext, AsbEventObserver observer,
                                            boolean complete, ServiceBusReceivedMessage message) {
        try {
            BSpan parent = ObserveUtils.isTracingEnabled() ? spanOf(handlerContext) : null;
            if (parent == null) {
                return null;
            }
            String serviceName = handlerContext.getServiceName();
            BSpan span = BSpan.start(parent, serviceName == null ? AsbObservabilityConstants.SERVICE_NAME
                            : serviceName, operationName(AsbObservabilityConstants.OBJECT_LISTENER,
                            complete ? AsbObservabilityConstants.ACTION_COMPLETE
                                    : AsbObservabilityConstants.ACTION_ABANDON), true);
            Map<String, String> tags = standardSpanTags(observer);
            tags.put(AsbObservabilityConstants.TAG_MODULE, AsbObservabilityConstants.MODULE_ASB);
            tags.put(AsbObservabilityConstants.TAG_PROTOCOL, AsbObservabilityConstants.PROTOCOL_AMQP);
            tags.put(AsbObservabilityConstants.TAG_TYPE, observer.getType());
            tags.put(AsbObservabilityConstants.TAG_DESTINATION_TEMPLATE, observer.getDestination());
            tags.put(AsbObservabilityConstants.TAG_EVENT_STAGE, AsbObservabilityConstants.STAGE_SETTLED);
            tags.put(AsbObservabilityConstants.TAG_EVENT_OUTCOME, complete ? AsbObservabilityConstants.OUTCOME_ACCEPTED
                    : AsbObservabilityConstants.OUTCOME_RELEASED);
            if (message != null) {
                tags.put(AsbObservabilityConstants.TAG_EVENT_POSITION, String.valueOf(message.getSequenceNumber()));
                putIfPresent(tags, AsbObservabilityConstants.TAG_EVENT_ID, message.getMessageId());
            }
            span.addTags(tags);
            if (message != null) {
                Map<String, String> publishContext = traceHeadersOf(message.getApplicationProperties());
                if (!publishContext.isEmpty()
                        && !AsbSpanLink.sameSpan(publishContext, parent.extractContextAsHttpHeaders())) {
                    new AsbSpanLink(publishContext, linkAttributes(message)).addTo(span);
                }
            }
            return span;
        } catch (Throwable t) {
            log.debug("Failed to start the span of an Azure Service Bus settlement", t);
            return null;
        }
    }

    /**
     * Finishes a span the connector started.
     */
    public static void finishSpan(BSpan span, boolean failed) {
        if (span == null) {
            return;
        }
        try {
            if (failed) {
                span.addTag(ObservabilityConstants.TAG_KEY_ERROR, ObservabilityConstants.TAG_TRUE_VALUE);
                span.setStatus(StatusCode.ERROR);
            }
            span.finishSpan();
        } catch (Throwable t) {
            log.debug("Failed to finish an Azure Service Bus span", t);
        }
    }

    static Map<String, String> standardSpanTags(AsbEventObserver observer) {
        Map<String, String> tags = new HashMap<>();
        tags.put(AsbObservabilityConstants.TAG_SERVER_ADDRESS, observer.getServerAddress());
        tags.put(AsbObservabilityConstants.TAG_SERVER_PORT, observer.getServerPort());
        tags.put(AsbObservabilityConstants.TAG_DESTINATION_KIND, observer.getDestinationKind());
        tags.put(AsbObservabilityConstants.TAG_DESTINATION_NAME, observer.getDestination());
        if (!NONE.equals(observer.getConsumerGroup())) {
            tags.put(AsbObservabilityConstants.TAG_CONSUMER_GROUP, observer.getConsumerGroup());
        }
        tags.put(AsbObservabilityConstants.TAG_EVENT_TYPE, AsbObservabilityConstants.EVENT_TYPE_MESSAGE);
        return tags;
    }

    static Map<String, String> messageTags(ServiceBusMessage message) {
        Map<String, String> tags = new HashMap<>();
        tags.put(AsbObservabilityConstants.TAG_EVENT_SIZE, String.valueOf(AsbEventObserver.sizeOf(message)));
        putIfPresent(tags, AsbObservabilityConstants.TAG_EVENT_ID, message.getMessageId());
        putIfPresent(tags, AsbObservabilityConstants.TAG_EVENT_CORRELATION_ID, message.getCorrelationId());
        putIfPresent(tags, AsbObservabilityConstants.TAG_EVENT_KEY, eventKey(message.getPartitionKey(),
                message.getSessionId()));
        return tags;
    }

    static Map<String, String> deliveryTags(ServiceBusReceivedMessage message) {
        Map<String, String> tags = new HashMap<>();
        tags.put(AsbObservabilityConstants.TAG_EVENT_SIZE, String.valueOf(AsbEventObserver.sizeOf(message)));
        tags.put(AsbObservabilityConstants.TAG_EVENT_POSITION, String.valueOf(message.getSequenceNumber()));
        // Azure counts the first delivery, so a message delivered once has been redelivered zero times
        tags.put(AsbObservabilityConstants.TAG_EVENT_REDELIVERY_COUNT,
                String.valueOf(Math.max(0, message.getDeliveryCount() - 1)));
        putIfPresent(tags, AsbObservabilityConstants.TAG_EVENT_ID, message.getMessageId());
        putIfPresent(tags, AsbObservabilityConstants.TAG_EVENT_CORRELATION_ID, message.getCorrelationId());
        putIfPresent(tags, AsbObservabilityConstants.TAG_EVENT_KEY, eventKey(message.getPartitionKey(),
                message.getSessionId()));
        if (message.getEnqueuedTime() != null) {
            tags.put(AsbObservabilityConstants.TAG_EVENT_CREATED,
                    String.valueOf(message.getEnqueuedTime().toInstant().toEpochMilli()));
        }
        putIfPresent(tags, AsbObservabilityConstants.TAG_EVENT_OUTCOME_REASON, message.getDeadLetterReason());
        return tags;
    }

    /**
     * Returns the W3C trace context carried in a message's application properties, or an empty map when it has no
     * {@code traceparent}.
     */
    static Map<String, String> traceHeadersOf(Map<String, Object> properties) {
        Map<String, String> traceHeaders = new HashMap<>();
        if (properties == null || properties.get(TRACEPARENT) == null) {
            return traceHeaders;
        }
        for (String key : TRACE_HEADERS) {
            Object value = properties.get(key);
            if (value != null) {
                traceHeaders.put(key, value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8)
                        : String.valueOf(value));
            }
        }
        return traceHeaders;
    }

    static String operationName(String objectName, String action) {
        Module module = ModuleUtils.getModule();
        String prefix = module == null ? AsbObservabilityConstants.MODULE_ASB
                : module.getOrg() + "/" + module.getName();
        return prefix + "/" + objectName + ":" + action;
    }

    // The partition key, or the session id, which Azure Service Bus uses as the partition key of a session
    private static String eventKey(String partitionKey, String sessionId) {
        return partitionKey != null && !partitionKey.isEmpty() ? partitionKey : sessionId;
    }

    private static Map<String, String> linkAttributes(ServiceBusReceivedMessage message) {
        Map<String, String> attributes = new HashMap<>();
        attributes.put(AsbObservabilityConstants.TAG_EVENT_POSITION, String.valueOf(message.getSequenceNumber()));
        putIfPresent(attributes, AsbObservabilityConstants.TAG_EVENT_ID, message.getMessageId());
        return attributes;
    }

    private static void putIfPresent(Map<String, String> tags, String key, String value) {
        if (value != null && !value.isEmpty()) {
            tags.put(key, value);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> spanContextOf(Object holder) {
        Object value = null;
        if (holder instanceof BMap<?, ?> record) {
            value = record.getNativeData(NATIVE_SPAN_CONTEXT);
        } else if (holder instanceof BObject object) {
            value = object.getNativeData(NATIVE_SPAN_CONTEXT);
        }
        if (value instanceof ObserverContext handlerContext) {
            BSpan span = handlerContext.getSpan();
            return span == null ? Map.of() : span.extractContextAsHttpHeaders();
        }
        return value instanceof Map<?, ?> context ? (Map<String, String>) context : Map.of();
    }

    private static Map<String, String> traceContextOfParent(ObserverContext context) {
        BSpan parentSpan = spanOf(context.getParent());
        return parentSpan == null ? Map.of() : parentSpan.extractContextAsHttpHeaders();
    }

    // Null when tracing is off or the call is not observed. A new context is never created: one without a span
    // becomes the parent of the next observed call on the strand, which then fails to start.
    private static BSpan spanOf(ObserverContext context) {
        return context == null || !ObserveUtils.isTracingEnabled() ? null : context.getSpan();
    }
}

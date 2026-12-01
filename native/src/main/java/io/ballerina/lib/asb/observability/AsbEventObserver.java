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

import com.azure.core.amqp.models.AmqpMessageBodyType;
import com.azure.messaging.servicebus.ServiceBusException;
import com.azure.messaging.servicebus.ServiceBusFailureReason;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusReceivedMessage;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static io.ballerina.lib.asb.observability.AsbObservabilityConstants.NONE;

/**
 * Records the {@code event_*} metrics of one Azure Service Bus sender, receiver or listener.
 *
 * @since 3.11.0
 */
public final class AsbEventObserver {

    private static final String NATIVE_DATA_KEY = "AsbEventObserver";
    private static final String DEFAULT_LOCK_TOKEN = "00000000-0000-0000-0000-000000000000";
    private static final AsbEventObserver DISABLED = new AsbEventObserver(false, AsbObservabilityConstants.TYPE_CLIENT,
            null, null, null, null, 0);
    // Expires lapsed locks; each observer keeps at most one sweep pending here
    private static final ScheduledThreadPoolExecutor LOCK_EXPIRY = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "asb-lock-expiry");
        thread.setDaemon(true);
        return thread;
    });

    static {
        LOCK_EXPIRY.setRemoveOnCancelPolicy(true);
    }

    private enum LinkState { NEW, UP, DOWN, CLOSED }

    private final boolean enabled;
    private final String type;
    private final String serverAddress;
    private final String serverPort;
    private final String destination;
    private final String destinationKind;
    private final String consumerGroup;
    private final Duration maxLockRenewal;

    private LinkState linkState = LinkState.NEW;

    // Lock token to lock deadline of each message received under a peek lock and not settled yet
    private final Map<String, Instant> unsettled = new ConcurrentHashMap<>();
    private final Object trackingLock = new Object();
    // Guarded by trackingLock, so a message received while the client closes is either drained or not tracked
    private boolean closed = false;
    // The pending expiry sweep and when it runs, guarded by trackingLock
    private ScheduledFuture<?> sweep;
    private Instant sweepAt;
    private final Clock clock;

    AsbEventObserver(boolean enabled, String type, String connectionString, String destination,
                     String destinationKind, String consumerGroup, long maxLockRenewalSeconds) {
        this(enabled, type, connectionString, destination, destinationKind, consumerGroup, maxLockRenewalSeconds,
                Clock.systemUTC());
    }

    AsbEventObserver(boolean enabled, String type, String connectionString, String destination,
                     String destinationKind, String consumerGroup, long maxLockRenewalSeconds, Clock clock) {
        this.clock = clock;
        this.enabled = enabled;
        this.type = type;
        String[] server = parseEndpoint(connectionString);
        this.serverAddress = server[0];
        this.serverPort = server[1];
        this.destination = destination == null || destination.isEmpty() ? NONE : destination;
        this.destinationKind = destinationKind == null ? NONE : destinationKind;
        this.consumerGroup = consumerGroup == null || consumerGroup.isEmpty() ? NONE : consumerGroup;
        this.maxLockRenewal = Duration.ofSeconds(Math.max(0, maxLockRenewalSeconds));
    }

    public static void attachToSender(BObject sender, String connectionString, String entityType,
                                      String entityName) {
        String kind = AsbObservabilityConstants.DESTINATION_KIND_TOPIC.equalsIgnoreCase(entityType)
                ? AsbObservabilityConstants.DESTINATION_KIND_TOPIC : AsbObservabilityConstants.DESTINATION_KIND_QUEUE;
        attach(sender, new AsbEventObserver(isObserved(), AsbObservabilityConstants.TYPE_CLIENT, connectionString,
                entityName, kind, null, 0));
    }

    /**
     * Creates the observer of a receiver or a listener and attaches it to the Ballerina object.
     *
     * @param queueName             queue name, or empty or {@code null} for a topic subscription
     * @param maxLockRenewalSeconds how long the SDK keeps renewing a message lock
     */
    public static void attachToReceiver(BObject object, String type, String connectionString, String queueName,
                                        String topicName, String subscriptionName, long maxLockRenewalSeconds) {
        boolean queue = queueName != null && !queueName.isEmpty();
        attach(object, new AsbEventObserver(isObserved(), type, connectionString, queue ? queueName : topicName,
                queue ? AsbObservabilityConstants.DESTINATION_KIND_QUEUE
                        : AsbObservabilityConstants.DESTINATION_KIND_TOPIC,
                queue ? null : subscriptionName, maxLockRenewalSeconds));
    }

    /**
     * Returns the observer attached to a Ballerina object, or one that records nothing.
     */
    public static AsbEventObserver of(BObject object) {
        Object observer = object == null ? null : object.getNativeData(NATIVE_DATA_KEY);
        return observer instanceof AsbEventObserver asbEventObserver ? asbEventObserver : DISABLED;
    }

    /**
     * Attaches this observer to another Ballerina object, such as the Caller of a listener handler.
     */
    public void shareWith(BObject object) {
        if (object != null) {
            object.addNativeData(NATIVE_DATA_KEY, this);
        }
    }

    private static boolean isObserved() {
        return ObserveUtils.isMetricsEnabled();
    }

    private static void attach(BObject object, AsbEventObserver observer) {
        observer.registerLink();
        object.addNativeData(NATIVE_DATA_KEY, observer);
    }

    String getType() {
        return type;
    }

    String getServerAddress() {
        return serverAddress;
    }

    String getServerPort() {
        return serverPort;
    }

    String getDestination() {
        return destination;
    }

    String getDestinationKind() {
        return destinationKind;
    }

    String getConsumerGroup() {
        return consumerGroup;
    }

    private boolean isListener() {
        return AsbObservabilityConstants.TYPE_LISTENER.equals(type);
    }

    private String handlerName() {
        return isListener() ? AsbObservabilityConstants.HANDLER_ON_MESSAGE : NONE;
    }

    public void published(int count, boolean success, long bytes) {
        if (!enabled) {
            return;
        }
        AsbMetricsUtil.reportEventStage(eventContext(AsbObservabilityConstants.STAGE_PUBLISHED),
                AsbObservabilityConstants.STAGE_PUBLISHED,
                success ? AsbObservabilityConstants.OUTCOME_SUCCESS : AsbObservabilityConstants.OUTCOME_FAILURE,
                NONE, NONE, count);
        if (success) {
            AsbMetricsUtil.reportBytesTransferred(destinationContext(), AsbObservabilityConstants.DIRECTION_OUTBOUND,
                    bytes);
        }
    }

    /**
     * Records one message arriving. A peek-locked message stays in flight until it is settled or its lock lapses; in
     * receive-and-delete mode the namespace settles it on delivery.
     */
    public void received(ServiceBusReceivedMessage message) {
        if (!enabled || message == null) {
            return;
        }
        AsbMetricsUtil.reportEventStage(eventContext(AsbObservabilityConstants.STAGE_RECEIVED),
                AsbObservabilityConstants.STAGE_RECEIVED, AsbObservabilityConstants.OUTCOME_SUCCESS, NONE, NONE, 1);
        AsbMetricsUtil.reportBytesTransferred(destinationContext(), AsbObservabilityConstants.DIRECTION_INBOUND,
                sizeOf(message));
        if (!isLocked(message)) {
            AsbMetricsUtil.reportEventStage(eventContext(AsbObservabilityConstants.STAGE_SETTLED),
                    AsbObservabilityConstants.STAGE_SETTLED, AsbObservabilityConstants.OUTCOME_ACCEPTED, NONE, NONE,
                    1);
            return;
        }
        track(message.getLockToken(), lockDeadline(message));
    }

    void track(String lockToken, Instant deadline) {
        synchronized (trackingLock) {
            if (closed || unsettled.size() >= AsbObservabilityConstants.MAX_TRACKED_MESSAGES
                    || unsettled.put(lockToken, deadline) != null) {
                return;
            }
            reportInflight(1);
            scheduleSweep(deadline);
        }
    }

    /**
     * Records a lock renewal the application made, so the lock is not counted as lost at its earlier deadline.
     */
    public void lockRenewed(ServiceBusReceivedMessage message, OffsetDateTime lockedUntil) {
        if (!enabled || message == null || lockedUntil == null) {
            return;
        }
        extend(message.getLockToken(), lockedUntil.toInstant());
    }

    // A later deadline needs no new sweep: the pending one finds the lock still held and moves on
    void extend(String lockToken, Instant renewed) {
        unsettled.computeIfPresent(lockToken, (token, current) -> renewed.isAfter(current) ? renewed : current);
    }

    /**
     * Records the outcome of a complete, abandon, deadLetter or defer. A lost lock counts as released, as the
     * namespace delivers the message again; any other failure leaves the message in flight for a retry.
     */
    public void settled(ServiceBusReceivedMessage message, String outcome, Throwable error) {
        if (!enabled || message == null || !isLocked(message)) {
            return;
        }
        if (error != null && !isLockLost(error)) {
            return;
        }
        boolean tracked = unsettled.remove(message.getLockToken()) != null;
        if (error == null) {
            AsbMetricsUtil.reportEventStage(eventContext(AsbObservabilityConstants.STAGE_SETTLED),
                    AsbObservabilityConstants.STAGE_SETTLED, outcome, NONE, handlerName(), 1);
        } else if (tracked) {
            // An untracked message whose lock was lost was already counted when its lock lapsed
            AsbMetricsUtil.reportEventStage(eventContext(AsbObservabilityConstants.STAGE_SETTLED),
                    AsbObservabilityConstants.STAGE_SETTLED, AsbObservabilityConstants.OUTCOME_RELEASED,
                    AsbObservabilityConstants.REASON_LOCK_LOST, handlerName(), 1);
        }
        if (tracked) {
            reportInflight(-1);
        }
    }

    /**
     * Records a settlement the listener makes itself in auto-complete mode, which the runtime does not time.
     */
    public void autoSettled(ServiceBusReceivedMessage message, String outcome, long startNanos, Throwable error) {
        if (!enabled) {
            return;
        }
        AsbMetricsUtil.reportInternalOperationDuration(destinationContext(),
                AsbObservabilityConstants.OPERATION_SETTLE, errorType(error), seconds(startNanos));
        settled(message, outcome, error);
    }

    /**
     * Records the client or listener being closed. Messages still locked go back to the namespace.
     */
    public void closed() {
        if (!enabled) {
            return;
        }
        int released = 0;
        synchronized (trackingLock) {
            closed = true;
            if (sweep != null) {
                sweep.cancel(false);
                sweep = null;
            }
            for (String lockToken : unsettled.keySet()) {
                if (unsettled.remove(lockToken) != null) {
                    released++;
                }
            }
        }
        AsbMetricsUtil.reportEventStage(eventContext(AsbObservabilityConstants.STAGE_SETTLED),
                AsbObservabilityConstants.STAGE_SETTLED, AsbObservabilityConstants.OUTCOME_RELEASED, NONE,
                handlerName(), released);
        reportInflight(-released);
        linkClosed();
    }

    void expireLapsedLocks() {
        Instant now = clock.instant();
        int expired = 0;
        for (Map.Entry<String, Instant> entry : unsettled.entrySet()) {
            if (entry.getValue().isBefore(now) && unsettled.remove(entry.getKey(), entry.getValue())) {
                expired++;
            }
        }
        AsbMetricsUtil.reportEventStage(eventContext(AsbObservabilityConstants.STAGE_SETTLED),
                AsbObservabilityConstants.STAGE_SETTLED, AsbObservabilityConstants.OUTCOME_RELEASED,
                AsbObservabilityConstants.REASON_LOCK_LOST, handlerName(), expired);
        reportInflight(-expired);
    }

    // Called with trackingLock held. Only an earlier deadline replaces the pending sweep.
    private void scheduleSweep(Instant deadline) {
        if (closed || (sweep != null && !deadline.isBefore(sweepAt))) {
            return;
        }
        try {
            if (sweep != null) {
                sweep.cancel(false);
            }
            long delayMillis = Math.max(0, Duration.between(clock.instant(), deadline).toMillis()) + 1;
            sweep = LOCK_EXPIRY.schedule(this::runSweep, delayMillis, TimeUnit.MILLISECONDS);
            sweepAt = deadline;
        } catch (Throwable t) {
            sweep = null;
        }
    }

    private void runSweep() {
        synchronized (trackingLock) {
            sweep = null;
        }
        expireLapsedLocks();
        synchronized (trackingLock) {
            unsettled.values().stream().min(Instant::compareTo).ifPresent(this::scheduleSweep);
        }
    }

    int inflight() {
        return unsettled.size();
    }

    // A delta, not a value: several clients on one destination share the series
    private void reportInflight(int delta) {
        if (delta == 0) {
            return;
        }
        AsbEventObserverContext observerContext = destinationContext();
        observerContext.addTag(AsbObservabilityConstants.TAG_CONSUMER_GROUP, consumerGroup);
        observerContext.addTag(AsbObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
        AsbMetricsUtil.reportInProgress(observerContext, AsbObservabilityConstants.INPROGRESS_INFLIGHT, delta);
    }

    // The SDK renews a lock until maxAutoLockRenewDuration has passed, so the lock lapses at whichever is later
    private Instant lockDeadline(ServiceBusReceivedMessage message) {
        Instant renewedUntil = clock.instant().plus(maxLockRenewal);
        OffsetDateTime lockedUntil = message.getLockedUntil();
        if (lockedUntil == null) {
            return renewedUntil;
        }
        Instant lockExpiry = lockedUntil.toInstant();
        return lockExpiry.isAfter(renewedUntil) ? lockExpiry : renewedUntil;
    }

    public synchronized void linkState(boolean up) {
        if (!enabled || linkState == LinkState.CLOSED) {
            return;
        }
        if (up && linkState != LinkState.UP) {
            AsbMetricsUtil.reportLinksActive(context(), 1);
            linkState = LinkState.UP;
        } else if (!up && linkState == LinkState.UP) {
            AsbMetricsUtil.reportLinksActive(context(), -1);
            linkState = LinkState.DOWN;
        }
    }

    public void failed(Throwable error) {
        if (isCommunicationError(error)) {
            linkState(false);
        }
    }

    private synchronized void linkClosed() {
        if (!enabled || linkState == LinkState.CLOSED) {
            return;
        }
        if (linkState == LinkState.UP) {
            AsbMetricsUtil.reportLinksActive(context(), -1);
        }
        linkState = LinkState.CLOSED;
    }

    private void registerLink() {
        if (enabled) {
            AsbMetricsUtil.reportLinksActive(context(), 0);
        }
    }

    private AsbEventObserverContext context() {
        return new AsbEventObserverContext(type, serverAddress, serverPort);
    }

    private AsbEventObserverContext destinationContext() {
        return new AsbEventObserverContext(type, serverAddress, serverPort, destination, destinationKind);
    }

    private AsbEventObserverContext eventContext(String stage) {
        AsbEventObserverContext observerContext = destinationContext();
        observerContext.addTag(AsbObservabilityConstants.TAG_CONSUMER_GROUP,
                AsbObservabilityConstants.STAGE_PUBLISHED.equals(stage) ? NONE : consumerGroup);
        // The SDK does not expose the partitions of a partitioned entity
        observerContext.addTag(AsbObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
        return observerContext;
    }

    /**
     * Adds the standard tags to the runtime's observer context of a handler run or client call, so the runtime's
     * own metrics can be filtered like the {@code event_*} metrics.
     */
    public void tagRuntimeContext(ObserverContext context) {
        if (context == null) {
            return;
        }
        context.addTag(AsbObservabilityConstants.TAG_MODULE, AsbObservabilityConstants.MODULE_ASB);
        context.addTag(AsbObservabilityConstants.TAG_PROTOCOL, AsbObservabilityConstants.PROTOCOL_AMQP);
        context.addTag(AsbObservabilityConstants.TAG_TYPE, type);
        context.addTag(AsbObservabilityConstants.TAG_DESTINATION_TEMPLATE, destination);
        String instanceUrl = AsbMetricsUtil.getInstanceUrl();
        if (instanceUrl != null) {
            context.addTag(AsbObservabilityConstants.TAG_INSTANCE_URL, instanceUrl);
        }
    }

    /**
     * Tags the observer context of the client call running now and returns it, or {@code null} when the call is
     * not observed.
     */
    public ObserverContext tagRuntimeCall(Environment env) {
        if (!ObserveUtils.isObservabilityEnabled()) {
            return null;
        }
        try {
            ObserverContext context = ObserveUtils.getObserverContextOfCurrentFrame(env);
            tagRuntimeContext(context);
            return context;
        } catch (Throwable t) {
            return null;
        }
    }

    private static double seconds(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000_000.0;
    }

    static boolean isLocked(ServiceBusReceivedMessage message) {
        String lockToken = message.getLockToken();
        return lockToken != null && !DEFAULT_LOCK_TOKEN.equals(lockToken);
    }

    // 0 when the body is not binary data
    static int sizeOf(ServiceBusReceivedMessage message) {
        try {
            if (message.getRawAmqpMessage().getBody().getBodyType() == AmqpMessageBodyType.DATA) {
                return message.getBody().toBytes().length;
            }
        } catch (Throwable t) {
            return 0;
        }
        return 0;
    }

    public static int sizeOf(ServiceBusMessage message) {
        try {
            return message.getBody().toBytes().length;
        } catch (Throwable t) {
            return 0;
        }
    }

    static String errorType(Throwable error) {
        if (error == null) {
            return NONE;
        }
        if (error instanceof BError bError) {
            String name = TypeUtils.getType(bError).getName();
            return name == null || name.isEmpty() ? AsbObservabilityConstants.OTHER_ERROR : name;
        }
        String name = error.getClass().getSimpleName();
        return name.isEmpty() ? AsbObservabilityConstants.OTHER_ERROR : name;
    }

    static boolean isLockLost(Throwable error) {
        ServiceBusFailureReason reason = failureReason(error);
        return ServiceBusFailureReason.MESSAGE_LOCK_LOST.equals(reason)
                || ServiceBusFailureReason.SESSION_LOCK_LOST.equals(reason);
    }

    static boolean isCommunicationError(Throwable error) {
        return ServiceBusFailureReason.SERVICE_COMMUNICATION_ERROR.equals(failureReason(error));
    }

    private static ServiceBusFailureReason failureReason(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 10; depth++) {
            if (cause instanceof ServiceBusException serviceBusException) {
                return serviceBusException.getReason();
            }
            cause = cause.getCause();
        }
        return null;
    }

    /**
     * Returns the lower-cased {@code Endpoint} host and the port of a connection string: 443 for AMQP over
     * WebSockets, 5672 for the local emulator, 5671 otherwise. No other key is read, so no secret reaches a tag.
     */
    static String[] parseEndpoint(String connectionString) {
        if (connectionString == null || connectionString.isBlank()) {
            return new String[]{NONE, NONE};
        }
        String host = null;
        String port = AsbObservabilityConstants.PORT_AMQPS;
        for (String part : connectionString.split(";")) {
            int separator = part.indexOf('=');
            if (separator < 0) {
                continue;
            }
            String key = part.substring(0, separator).trim().toLowerCase(Locale.ROOT);
            String value = part.substring(separator + 1).trim();
            if ("endpoint".equals(key)) {
                host = value;
            } else if ("transporttype".equals(key) && "amqpwebsockets".equalsIgnoreCase(value)) {
                port = AsbObservabilityConstants.PORT_WEBSOCKETS;
            } else if ("usedevelopmentemulator".equals(key) && "true".equalsIgnoreCase(value)) {
                port = AsbObservabilityConstants.PORT_AMQP;
            }
        }
        if (host == null || host.isEmpty()) {
            return new String[]{NONE, NONE};
        }
        int scheme = host.indexOf("://");
        if (scheme >= 0) {
            host = host.substring(scheme + 3);
        }
        int slash = host.indexOf('/');
        if (slash >= 0) {
            host = host.substring(0, slash);
        }
        int colon = host.lastIndexOf(':');
        if (colon > 0 && !host.endsWith("]")) {
            port = host.substring(colon + 1);
            host = host.substring(0, colon);
        }
        return host.isEmpty() ? new String[]{NONE, NONE} : new String[]{host.toLowerCase(Locale.ROOT), port};
    }
}

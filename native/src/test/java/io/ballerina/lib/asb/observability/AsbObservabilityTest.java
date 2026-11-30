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

import com.azure.core.amqp.exception.AmqpErrorCondition;
import com.azure.core.amqp.exception.AmqpException;
import com.azure.messaging.servicebus.ServiceBusErrorSource;
import com.azure.messaging.servicebus.ServiceBusException;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

/**
 * Tests the parts of the Azure Service Bus observability that do not need a namespace.
 */
public class AsbObservabilityTest {

    private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";

    @Test
    public void testEndpointOfNamespace() {
        String[] server = AsbEventObserver.parseEndpoint("Endpoint=sb://MyNamespace.servicebus.windows.net/;"
                + "SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=c2VjcmV0");
        Assert.assertEquals(server[0], "mynamespace.servicebus.windows.net");
        Assert.assertEquals(server[1], "5671");
    }

    @Test
    public void testKeyIsNotInEndpoint() {
        String[] server = AsbEventObserver.parseEndpoint(
                "SharedAccessKey=c2VjcmV0;Endpoint=sb://ns.servicebus.windows.net/;SharedAccessKeyName=root");
        Assert.assertEquals(server[0], "ns.servicebus.windows.net");
        Assert.assertFalse(String.join(",", server).contains("c2VjcmV0"));
    }

    @Test
    public void testEndpointOverWebSockets() {
        String[] server = AsbEventObserver.parseEndpoint(
                "Endpoint=sb://ns.servicebus.windows.net/;TransportType=AmqpWebSockets");
        Assert.assertEquals(server[1], "443");
    }

    @Test
    public void testEndpointOfEmulator() {
        String[] server = AsbEventObserver.parseEndpoint(
                "Endpoint=sb://localhost;SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=key;"
                        + "UseDevelopmentEmulator=true;");
        Assert.assertEquals(server[0], "localhost");
        Assert.assertEquals(server[1], "5672");
    }

    @Test
    public void testEndpointWithPort() {
        String[] server = AsbEventObserver.parseEndpoint("Endpoint=sb://localhost:5673;UseDevelopmentEmulator=true");
        Assert.assertEquals(server[0], "localhost");
        Assert.assertEquals(server[1], "5673");
    }

    @Test
    public void testMissingEndpoint() {
        Assert.assertEquals(AsbEventObserver.parseEndpoint(null), new String[]{"none", "none"});
        Assert.assertEquals(AsbEventObserver.parseEndpoint("SharedAccessKey=key"), new String[]{"none", "none"});
    }

    @Test
    public void testTraceHeadersNeedTraceparent() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("tracestate", "vendor=value");
        Assert.assertTrue(AsbTracingUtil.traceHeadersOf(properties).isEmpty());
        Assert.assertTrue(AsbTracingUtil.traceHeadersOf(null).isEmpty());
    }

    @Test
    public void testTraceHeadersAreRead() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("traceparent", TRACEPARENT);
        properties.put("tracestate", "vendor=value".getBytes(StandardCharsets.UTF_8));
        properties.put("orderId", 42);
        Map<String, String> traceHeaders = AsbTracingUtil.traceHeadersOf(properties);
        Assert.assertEquals(traceHeaders.size(), 2);
        Assert.assertEquals(traceHeaders.get("traceparent"), TRACEPARENT);
        Assert.assertEquals(traceHeaders.get("tracestate"), "vendor=value");
    }

    @Test
    public void testSameSpan() {
        Map<String, String> context = Map.of("traceparent", TRACEPARENT);
        Map<String, String> sameSpan = Map.of("traceparent",
                "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-00");
        Map<String, String> otherSpan = Map.of("traceparent",
                "00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01");
        Assert.assertTrue(AsbSpanLink.sameSpan(context, sameSpan));
        Assert.assertFalse(AsbSpanLink.sameSpan(context, otherSpan));
        Assert.assertFalse(AsbSpanLink.sameSpan(context, Map.of()));
    }

    @Test
    public void testErrorType() {
        Assert.assertEquals(AsbEventObserver.errorType(null), "none");
        Assert.assertEquals(AsbEventObserver.errorType(new IllegalStateException()), "IllegalStateException");
    }

    @Test
    public void testLockLost() {
        ServiceBusException lockLost = new ServiceBusException(new AmqpException(false,
                AmqpErrorCondition.MESSAGE_LOCK_LOST, "The lock was lost", null), ServiceBusErrorSource.COMPLETE);
        Assert.assertTrue(AsbEventObserver.isLockLost(lockLost));
        Assert.assertTrue(AsbEventObserver.isLockLost(new RuntimeException(lockLost)));
        Assert.assertFalse(AsbEventObserver.isCommunicationError(lockLost));
        Assert.assertFalse(AsbEventObserver.isLockLost(new IllegalStateException()));
    }

    @Test
    public void testDisabledObserverRecordsNothing() {
        AsbEventObserver observer = AsbEventObserver.of(null);
        observer.published(1, true, 10);
        observer.received(null);
        observer.closed();
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testLapsedLockExpiresWithoutAnotherDelivery() throws InterruptedException {
        TestClock clock = new TestClock();
        AsbEventObserver observer = receiver(clock);
        observer.track("lock-1", clock.instant().plusMillis(50));
        // The clock has not moved, so a sweep that runs now finds the lock still held
        Assert.assertEquals(observer.inflight(), 1);
        clock.advance(Duration.ofSeconds(1));
        long waitUntil = System.currentTimeMillis() + 10000;
        while (observer.inflight() > 0 && System.currentTimeMillis() < waitUntil) {
            Thread.sleep(20);
        }
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testRenewedLockIsNotExpiredAtItsEarlierDeadline() {
        TestClock clock = new TestClock();
        AsbEventObserver observer = receiver(clock);
        Instant start = clock.instant();
        observer.track("lock-1", start.plusSeconds(600));
        observer.extend("lock-1", start.plusSeconds(1200));
        clock.advance(Duration.ofSeconds(900));
        observer.expireLapsedLocks();
        Assert.assertEquals(observer.inflight(), 1);
        observer.extend("lock-1", start.plusSeconds(700));
        clock.advance(Duration.ofSeconds(200));
        observer.expireLapsedLocks();
        Assert.assertEquals(observer.inflight(), 1);
        clock.advance(Duration.ofSeconds(200));
        observer.expireLapsedLocks();
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testNothingIsTrackedAfterClose() {
        TestClock clock = new TestClock();
        AsbEventObserver observer = receiver(clock);
        observer.track("lock-1", clock.instant().plusSeconds(600));
        observer.closed();
        observer.track("lock-2", clock.instant().plusSeconds(600));
        Assert.assertEquals(observer.inflight(), 0);
    }

    private static AsbEventObserver receiver(Clock clock) {
        return new AsbEventObserver(true, AsbObservabilityConstants.TYPE_CLIENT,
                "Endpoint=sb://ns.servicebus.windows.net/", "orders", AsbObservabilityConstants.DESTINATION_KIND_QUEUE,
                null, 0, clock);
    }

    private static final class TestClock extends Clock {
        private volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}

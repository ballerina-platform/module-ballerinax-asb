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

/**
 * Tests the parts of the Azure Service Bus observability that do not need a namespace.
 */
public class AsbObservabilityTest {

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
}

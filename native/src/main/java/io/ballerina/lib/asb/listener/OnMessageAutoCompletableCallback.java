/*
 * Copyright (c) 2024, WSO2 LLC. (http://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.lib.asb.listener;

import com.azure.messaging.servicebus.ServiceBusReceivedMessage;
import com.azure.messaging.servicebus.ServiceBusReceivedMessageContext;
import io.ballerina.lib.asb.observability.AsbEventObserver;
import io.ballerina.lib.asb.observability.AsbObservabilityConstants;
import io.ballerina.lib.asb.observability.AsbTracingUtil;
import io.ballerina.lib.asb.util.CallbackHandler;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;

import java.util.concurrent.Semaphore;

/**
 * Callback code to be executed when the message-listener complete a `onMessage` invocation of the ballerina service.
 * This particular callback implementation will mark the messages complete/abandon automatically once the remote
 * functions return the results.
 */
public class OnMessageAutoCompletableCallback implements CallbackHandler {
    private final Semaphore semaphore;
    private final ServiceBusReceivedMessageContext messageContext;
    private final AsbEventObserver observer;
    private final ObserverContext handlerContext;

    public OnMessageAutoCompletableCallback(Semaphore semaphore, ServiceBusReceivedMessageContext messageContext,
                                            AsbEventObserver observer, ObserverContext handlerContext) {
        this.semaphore = semaphore;
        this.messageContext = messageContext;
        this.observer = observer;
        this.handlerContext = handlerContext;
    }

    @Override
    public void notifySuccess(Object o) {
        semaphore.release();
        if (o instanceof BError) {
            settle(false);
            ((BError) o).printStackTrace();
            return;
        }
        settle(true);
    }

    @Override
    public void notifyFailure(BError bError) {
        semaphore.release();
        settle(false);
        bError.printStackTrace();
        System.exit(1);
    }

    // The runtime does not see this call, so it is traced and timed here
    private void settle(boolean complete) {
        ServiceBusReceivedMessage message = messageContext.getMessage();
        BSpan span = AsbTracingUtil.startAutoSettleSpan(handlerContext, observer, complete, message);
        long startNanos = System.nanoTime();
        RuntimeException error = null;
        try {
            if (complete) {
                messageContext.complete();
            } else {
                messageContext.abandon();
            }
        } catch (RuntimeException e) {
            error = e;
            throw e;
        } finally {
            observer.autoSettled(message, complete ? AsbObservabilityConstants.OUTCOME_ACCEPTED
                    : AsbObservabilityConstants.OUTCOME_RELEASED, startNanos, error);
            if (error != null) {
                observer.failed(error);
            }
            AsbTracingUtil.finishSpan(span, error != null);
        }
    }
}

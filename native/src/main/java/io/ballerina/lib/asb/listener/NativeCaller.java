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

import com.azure.messaging.servicebus.ServiceBusReceivedMessageContext;
import com.azure.messaging.servicebus.models.AbandonOptions;
import com.azure.messaging.servicebus.models.DeadLetterOptions;
import com.azure.messaging.servicebus.models.DeferOptions;
import io.ballerina.lib.asb.observability.AsbEventObserver;
import io.ballerina.lib.asb.observability.AsbObservabilityConstants;
import io.ballerina.lib.asb.observability.AsbTracingUtil;
import io.ballerina.lib.asb.util.ASBErrorCreator;
import io.ballerina.lib.asb.util.ASBUtils;
import io.ballerina.lib.asb.util.ModuleUtils;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserverContext;

import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * {@code NativeCaller} provides the utility methods for the Ballerina ASB caller implementation.
 */
public final class NativeCaller {
    private static final String CALLER = "Caller";
    private static final String NATIVE_MSG_CONTEXT = "messageContext";

    private static final BString DEAD_LETTER_REASON = StringUtils.fromString("deadLetterReason");
    private static final BString DEAD_LETTER_ERROR_DESCRIPTION = StringUtils.fromString(
            "deadLetterErrorDescription");
    private static final BString DEAD_LETTER_PROPERTIES_TO_MODIFY = StringUtils.fromString("propertiesToModify");

    private NativeCaller() {
    }

    public static BObject createCaller(ServiceBusReceivedMessageContext messageContext, AsbEventObserver observer,
                                       ObserverContext handlerContext) {
        BObject bCaller = ValueCreator.createObjectValue(ModuleUtils.getModule(), CALLER);
        bCaller.addNativeData(NATIVE_MSG_CONTEXT, messageContext);
        observer.shareWith(bCaller);
        AsbTracingUtil.rememberHandler(handlerContext, bCaller);
        return bCaller;
    }

    public static Object complete(Environment env, BObject bCaller) {
        return settle(env, bCaller, AsbObservabilityConstants.OUTCOME_ACCEPTED,
                "Error occurred while marking the message as complete: %s",
                ServiceBusReceivedMessageContext::complete);
    }

    public static Object abandon(Environment env, BObject bCaller, BMap<BString, Object> propertiesToModify) {
        return settle(env, bCaller, AsbObservabilityConstants.OUTCOME_RELEASED,
                "Error occurred while marking the message as abandon: %s", messageContext -> {
                    Map<String, Object> applicationProperties = ASBUtils.toMap(propertiesToModify);
                    AbandonOptions abandonOpt = new AbandonOptions().setPropertiesToModify(applicationProperties);
                    messageContext.abandon(abandonOpt);
                });
    }

    public static Object deadLetter(Environment env, BObject bCaller, BMap<BString, Object> options) {
        return settle(env, bCaller, AsbObservabilityConstants.OUTCOME_REJECTED,
                "Error occurred while moving the message to dead-letter queue: %s",
                messageContext -> messageContext.deadLetter(getDeadLetterOptions(options)));
    }

    private static Object settle(Environment env, BObject bCaller, String outcome, String errorTemplate,
                                 Consumer<ServiceBusReceivedMessageContext> settlement) {
        Object messageContext = bCaller.getNativeData(NATIVE_MSG_CONTEXT);
        if (Objects.isNull(messageContext)) {
            return null;
        }
        ServiceBusReceivedMessageContext context = (ServiceBusReceivedMessageContext) messageContext;
        AsbEventObserver observer = AsbEventObserver.of(bCaller);
        ObserverContext observerContext = AsbTracingUtil.startCall(env, observer);
        AsbTracingUtil.traceSettlement(observerContext, outcome, context.getMessage(), bCaller);
        try {
            settlement.accept(context);
            observer.settled(context.getMessage(), outcome, null);
        } catch (Exception e) {
            observer.settled(context.getMessage(), outcome, e);
            observer.failed(e);
            return ASBErrorCreator.createError(String.format(errorTemplate, e.getMessage()), e);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static DeadLetterOptions getDeadLetterOptions(BMap<BString, Object> options) {
        DeadLetterOptions deadLetterOpt = new DeadLetterOptions();
        if (options.containsKey(DEAD_LETTER_REASON)) {
            String reason = options.getStringValue(DEAD_LETTER_REASON).getValue();
            deadLetterOpt.setDeadLetterReason(reason);
        }
        if (options.containsKey(DEAD_LETTER_ERROR_DESCRIPTION)) {
            String errorDescription = options.getStringValue(DEAD_LETTER_ERROR_DESCRIPTION).getValue();
            deadLetterOpt.setDeadLetterErrorDescription(errorDescription);
        }
        if (options.containsKey(DEAD_LETTER_PROPERTIES_TO_MODIFY)) {
            Map<String, Object> propertiesToModify = ASBUtils.toMap(
                    (BMap<BString, Object>) options.getMapValue(DEAD_LETTER_PROPERTIES_TO_MODIFY));
            deadLetterOpt.setPropertiesToModify(propertiesToModify);
        }
        return deadLetterOpt;
    }

    public static Object defer(Environment env, BObject bCaller, BMap<BString, Object> propertiesToModify) {
        return settle(env, bCaller, AsbObservabilityConstants.OUTCOME_MODIFIED,
                "Error occurred while marking the message as deferred: %s", messageContext -> {
                    Map<String, Object> applicationProperties = ASBUtils.toMap(propertiesToModify);
                    DeferOptions deferOpt = new DeferOptions().setPropertiesToModify(applicationProperties);
                    messageContext.defer(deferOpt);
                });
    }
}

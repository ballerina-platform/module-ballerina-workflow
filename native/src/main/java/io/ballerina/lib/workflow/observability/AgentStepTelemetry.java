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

package io.ballerina.lib.workflow.observability;

import io.ballerina.lib.workflow.TaskKeys;
import io.ballerina.runtime.api.utils.StringUtils;
import io.opentelemetry.api.trace.Span;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInfo;
import io.temporal.workflow.WorkflowLocal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

// Records a durable agent's steps from the workflow thread — metric, sample and span — skipping replays.
public final class AgentStepTelemetry {

    private static final Logger LOGGER = LoggerFactory.getLogger(AgentStepTelemetry.class);
    // OpenTelemetry GenAI attributes of a tool execution, as ballerina/ai writes them on its own tool spans.
    static final String GEN_AI_OPERATION_NAME = "gen_ai.operation.name";
    static final String GEN_AI_EXECUTE_TOOL = "execute_tool";
    // ballerina/ai's operation name for a pause on a person's approval; not in the OpenTelemetry specification.
    static final String GEN_AI_REQUEST_HUMAN_APPROVAL = "request_human_approval";
    // A wait ends on something outside the agent, so it is no tool execution; the specification names no such
    // operation, so these names are the module's own.
    static final String GEN_AI_WAIT_FOR_HUMAN_TASK = "wait_for_human_task";
    static final String GEN_AI_WAIT_FOR_EVENT = "wait_for_event";
    static final String GEN_AI_WAIT_FOR_TIMER = "wait_for_timer";
    static final String GEN_AI_TOOL_NAME = "gen_ai.tool.name";
    static final String GEN_AI_TOOL_TYPE = "gen_ai.tool.type";
    static final String GEN_AI_TOOL_TYPE_FUNCTION = "function";
    static final String GEN_AI_TOOL_CALL_ID = "gen_ai.tool.call.id";
    static final String GEN_AI_TOOL_CALL_ARGUMENTS = "gen_ai.tool.call.arguments";
    static final String GEN_AI_TOOL_CALL_RESULT = "gen_ai.tool.call.result";
    // ballerina/ai's names for the same content; kept beside the specification's so both readers find it.
    static final String GEN_AI_TOOL_ARGUMENTS = "gen_ai.tool.arguments";
    static final String GEN_AI_TOOL_OUTPUT = "gen_ai.tool.output";
    static final String REVIEW_TRIGGER = "workflow.review.trigger";
    static final String REVIEW_TRIGGER_ON_FAILURE = "on_failure";
    static final String REVIEW_TIMED_OUT = "REVIEW_TIMEOUT";
    static final String REVIEW_FAILED = "REVIEW_FAILED";
    static final String REVIEW_NOT_DECIDED = "REVIEW_NOT_DECIDED";
    // The id the model gave the tool call being dispatched; telemetry only, it reaches no workflow command.
    private static final WorkflowLocal<String> TOOL_CALL_ID = WorkflowLocal.withCachedInitial(() -> "");

    private AgentStepTelemetry() {
    }

    // Opens the step's span under the run's trace; null under replay, so a step this worker did not see
    // from its start gets a span of its own at completion instead.
    public static Span begin(String operation) {
        try {
            if (Workflow.isReplaying()) {
                return null;
            }
            return WorkerSpans.begin(operation, WorkerSpans.runTags(Workflow.getInfo()));
        } catch (Exception e) {
            LOGGER.debug("Failed to open agent step span '{}'", operation, e);
            return null;
        }
    }

    // Names the tool call the agent loop is dispatching, or clears it with null.
    public static void setToolCallId(String callId) {
        try {
            TOOL_CALL_ID.set(callId == null ? "" : callId);
        } catch (Exception e) {
            LOGGER.debug("Failed to keep the tool call id", e);
        }
    }

    // Makes `span` the parent of what the step schedules next; returns the context to hand back to `leave`.
    public static Map<String, String> enter(Span span) {
        Map<String, String> outer = TraceContextPropagator.current();
        try {
            Map<String, String> own = WorkerSpans.under(span, outer);
            if (own != null) {
                TraceContextPropagator.setCurrent(own);
            }
        } catch (Exception e) {
            LOGGER.debug("Failed to nest under an agent step span", e);
        }
        return outer;
    }

    // Puts back the context `enter` replaced; a step with no span replaced none.
    public static void leave(Span span, Map<String, String> outer) {
        if (span != null) {
            TraceContextPropagator.setCurrent(outer);
        }
    }

    // The error type of a review that ended with no person's decision, or null when a person decided.
    static String undecidedReviewOf(Map<String, Object> decision) {
        if (decision == null) {
            return REVIEW_NOT_DECIDED;
        }
        if (Boolean.TRUE.equals(decision.get(TaskKeys.TIMED_OUT))) {
            return REVIEW_TIMED_OUT;
        }
        return Boolean.TRUE.equals(decision.get(TaskKeys.FAILED)) ? REVIEW_FAILED : null;
    }

    // A review a failed tool call raised has ended: a span only, since the step's metric counts gated calls.
    // A timeout or a failed review is an error span with no action, since no reviewer decided.
    public static void recordFailureReview(Span span, String toolName, String taskName,
                                           Map<String, Object> decision) {
        try {
            if (span == null || Workflow.isReplaying()) {
                return;
            }
            String undecided = undecidedReviewOf(decision);
            String action = undecided != null ? null
                    : String.valueOf(decision.getOrDefault(TaskKeys.ACTION, TaskKeys.ACTION_REJECT));
            Throwable failure = undecided == null ? null : new AgentStepFailure(undecided);
            Map<String, String> tags = WorkerSpans.runTags(Workflow.getInfo());
            tags.put("workflow.agent.step", AgentStep.EVENT_TOOL_REVIEWED);
            tags.put("workflow.agent.tool", toolName);
            tags.put("workflow.task.name", taskName);
            if (action != null) {
                tags.put("workflow.task.action", action);
            }
            tags.put(REVIEW_TRIGGER, REVIEW_TRIGGER_ON_FAILURE);
            tags.put(GEN_AI_OPERATION_NAME, GEN_AI_REQUEST_HUMAN_APPROVAL);
            tags.put(GEN_AI_TOOL_NAME, toolName);
            tags.put(GEN_AI_TOOL_TYPE, GEN_AI_TOOL_TYPE_FUNCTION);
            putToolCallId(tags);
            WorkerSpans.tag(span, tags);
            WorkerSpans.end(span, failure);
        } catch (Exception e) {
            LOGGER.debug("Failed to record the review of tool '{}'", toolName, e);
        }
    }

    private static void putToolCallId(Map<String, String> tags) {
        String callId = TOOL_CALL_ID.get();
        if (callId != null && !callId.isEmpty()) {
            tags.put(GEN_AI_TOOL_CALL_ID, callId);
        }
    }

    // Records one completed step; a no-op under replay. Must run on the workflow thread.
    public static void record(AgentStep step, Span span) {
        record(step, span, null);
    }

    // As above, with tags only this call site knows, such as a tool call's content.
    public static void record(AgentStep step, Span span, Map<String, String> extraTags) {
        try {
            if (Workflow.isReplaying()) {
                return;
            }
            WorkflowInfo info = Workflow.getInfo();
            WorkflowMetrics.recordAgentStep(step);
            WorkflowSampleLog.agentStep(step, info.getWorkflowId(), info.getRunId());
            Map<String, String> tags = WorkerSpans.runTags(info);
            tags.putAll(stepTags(step));
            if (tags.containsKey(GEN_AI_TOOL_NAME)) {
                putToolCallId(tags);
            }
            if (extraTags != null) {
                tags.putAll(extraTags);
            }
            Throwable failure = step.failed() ? new AgentStepFailure(step.errorType()) : null;
            if (span != null) {
                WorkerSpans.tag(span, tags);
                WorkerSpans.end(span, failure);
            } else {
                WorkerSpans.point(step.sampleName(), tags, failure);
            }
        } catch (Exception e) {
            LOGGER.debug("Failed to record agent step '{}'", step.event(), e);
        }
    }

    // Closes a step's span when the step ends in an exception the caller surfaces instead of a recorded step.
    public static void abandon(Span span, Throwable failure) {
        WorkerSpans.end(span, failure);
    }

    // A tool call's arguments and output as GenAI attributes; null when activity content is not captured.
    public static Map<String, String> toolContentTags(Object arguments, Object output, boolean failed) {
        if (!ObservabilityNative.isActivityContentCaptured()) {
            return null;
        }
        Map<String, String> tags = new LinkedHashMap<>();
        String argumentsText = ActivityContentLog.render(arguments);
        tags.put(GEN_AI_TOOL_CALL_ARGUMENTS, argumentsText);
        tags.put(GEN_AI_TOOL_ARGUMENTS, argumentsText);
        if (!failed) {
            String result = ActivityContentLog.cut(outputText(output));
            tags.put(GEN_AI_TOOL_CALL_RESULT, result);
            tags.put(GEN_AI_TOOL_OUTPUT, result);
        }
        return tags;
    }

    // The output is a Ballerina value, which the runtime renders as JSON; anything it refuses reads as text.
    private static String outputText(Object output) {
        try {
            return StringUtils.getJsonString(output);
        } catch (RuntimeException e) {
            return String.valueOf(output);
        }
    }

    static Map<String, String> stepTags(AgentStep step) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("workflow.agent.step", step.event());
        if (!WorkflowMetrics.NONE.equals(step.activityType())) {
            tags.put("workflow.activity.type", step.activityType());
        }
        if (!WorkflowMetrics.NONE.equals(step.toolName())) {
            tags.put("workflow.agent.tool", step.toolName());
        }
        // What GenAI trace viewers look for: without an operation name a durable agent's steps are not listed.
        String operation = genAiOperationOf(step);
        if (operation != null) {
            tags.put(GEN_AI_OPERATION_NAME, operation);
        }
        boolean namesTool = GEN_AI_EXECUTE_TOOL.equals(operation) || GEN_AI_REQUEST_HUMAN_APPROVAL.equals(operation);
        if (namesTool && !WorkflowMetrics.NONE.equals(step.toolName())) {
            tags.put(GEN_AI_TOOL_NAME, step.toolName());
            tags.put(GEN_AI_TOOL_TYPE, GEN_AI_TOOL_TYPE_FUNCTION);
        }
        if (!WorkflowMetrics.NONE.equals(step.dataName())) {
            tags.put("workflow.data.name", step.dataName());
        }
        if (!WorkflowMetrics.NONE.equals(step.taskName())) {
            tags.put("workflow.task.name", step.taskName());
        }
        if (!WorkflowMetrics.NONE.equals(step.action())) {
            tags.put("workflow.task.action", step.action());
        }
        tags.put("workflow.step.duration.seconds", String.valueOf(step.durationMillis() / 1000.0));
        return tags;
    }

    // The GenAI operation a step is: a tool execution, a pause on a person's approval, or a wait on something
    // outside the agent. Null for a model call, which the model provider records as its own chat span.
    static String genAiOperationOf(AgentStep step) {
        switch (step.event()) {
            case AgentStep.EVENT_TOOL_CALLED:
                return GEN_AI_EXECUTE_TOOL;
            case AgentStep.EVENT_TOOL_REVIEWED:
                return GEN_AI_REQUEST_HUMAN_APPROVAL;
            case AgentStep.EVENT_TASK_AWAITED:
                return GEN_AI_WAIT_FOR_HUMAN_TASK;
            case AgentStep.EVENT_EVENT_RECEIVED:
                return GEN_AI_WAIT_FOR_EVENT;
            case AgentStep.EVENT_SLEPT:
                return GEN_AI_WAIT_FOR_TIMER;
            default:
                return null;
        }
    }

    // A step's failure as the span sees it: the type the step reported, no stack.
    static final class AgentStepFailure extends Exception {
        private final String type;

        AgentStepFailure(String type) {
            super(type, null, false, false);
            this.type = type;
        }

        @Override
        public String toString() {
            return type;
        }
    }
}

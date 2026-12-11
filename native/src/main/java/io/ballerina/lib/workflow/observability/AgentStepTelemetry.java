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

import io.ballerina.runtime.api.utils.StringUtils;
import io.opentelemetry.api.trace.Span;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInfo;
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
    static final String GEN_AI_TOOL_NAME = "gen_ai.tool.name";
    static final String GEN_AI_TOOL_TYPE = "gen_ai.tool.type";
    static final String GEN_AI_TOOL_TYPE_FUNCTION = "function";
    static final String GEN_AI_TOOL_ARGUMENTS = "gen_ai.tool.arguments";
    static final String GEN_AI_TOOL_OUTPUT = "gen_ai.tool.output";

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
        tags.put(GEN_AI_TOOL_ARGUMENTS, ActivityContentLog.render(arguments));
        if (!failed) {
            tags.put(GEN_AI_TOOL_OUTPUT, ActivityContentLog.cut(outputText(output)));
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
        if (AgentStep.EVENT_TOOL_CALLED.equals(step.event())) {
            // What GenAI trace viewers look for: without these a durable agent's tool calls are not listed.
            tags.put(GEN_AI_OPERATION_NAME, GEN_AI_EXECUTE_TOOL);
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

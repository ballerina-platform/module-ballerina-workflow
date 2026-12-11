/*
 * Copyright (c) 2026, Choreo Labs LLC. (https://choreolabs.com).
 *
 * Choreo Labs licenses this file to you under the Apache License,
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

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.Map;

/**
 * A tool call's span carries the GenAI attributes trace viewers list tool executions by.
 */
public class AgentStepTelemetryTest {

    @Test
    public void testAToolCallCarriesTheGenAiToolAttributes() {
        Map<String, String> tags = AgentStepTelemetry.stepTags(
                AgentStep.toolCall("workflow-stockAgent", "executeAgentTool", "checkStock", 12, null));
        Assert.assertEquals(tags.get(AgentStepTelemetry.GEN_AI_OPERATION_NAME), "execute_tool");
        Assert.assertEquals(tags.get(AgentStepTelemetry.GEN_AI_TOOL_NAME), "checkStock");
        Assert.assertEquals(tags.get(AgentStepTelemetry.GEN_AI_TOOL_TYPE), "function");
        Assert.assertEquals(tags.get("workflow.agent.tool"), "checkStock");
    }

    // A wait ends on something outside the agent: it has its own operation and names no tool.
    @Test
    public void testAWaitIsNotAToolExecution() {
        assertWait(AgentStep.taskAwaited("workflow-stockAgent", "askManager", "stockAgent.askManager", 12, null),
                "wait_for_human_task");
        assertWait(AgentStep.eventReceived("workflow-stockAgent", "restocked", 12, null), "wait_for_event");
        assertWait(AgentStep.eventReceived("workflow-stockAgent", "restocked", 12, AgentStep.ERROR_EVENT_TIMEOUT),
                "wait_for_event");
        assertWait(AgentStep.slept("workflow-stockAgent", false, 12, null), "wait_for_timer");
    }

    @Test
    public void testAWaitKeepsTheNameOfWhatItWaitedFor() {
        Assert.assertEquals(AgentStepTelemetry.stepTags(AgentStep.taskAwaited("workflow-stockAgent", "askManager",
                "stockAgent.askManager", 12, null)).get("workflow.task.name"), "stockAgent.askManager");
        Assert.assertEquals(AgentStepTelemetry.stepTags(AgentStep.eventReceived("workflow-stockAgent", "restocked",
                12, null)).get("workflow.data.name"), "restocked");
    }

    // A review gates a tool call on a person: ballerina/ai's operation name for that pause, naming the tool.
    @Test
    public void testAToolReviewIsARequestForHumanApproval() {
        Map<String, String> tags = AgentStepTelemetry.stepTags(AgentStep.toolReviewed("workflow-stockAgent",
                "chargeCard", "stockAgent.chargeCard", "proceed", 12, null));
        Assert.assertEquals(tags.get(AgentStepTelemetry.GEN_AI_OPERATION_NAME), "request_human_approval");
        Assert.assertEquals(tags.get(AgentStepTelemetry.GEN_AI_TOOL_NAME), "chargeCard");
    }

    // No reviewer decided a review that timed out or failed, though both come back as a reject.
    @Test
    public void testAReviewNoPersonDecidedIsAnError() {
        Assert.assertEquals(AgentStepTelemetry.undecidedReviewOf(null), "REVIEW_NOT_DECIDED");
        Assert.assertEquals(AgentStepTelemetry.undecidedReviewOf(
                Map.of("action", "reject", "timedOut", true)), "REVIEW_TIMEOUT");
        Assert.assertEquals(AgentStepTelemetry.undecidedReviewOf(
                Map.of("action", "reject", "failed", true)), "REVIEW_FAILED");
        Assert.assertNull(AgentStepTelemetry.undecidedReviewOf(Map.of("action", "reject")));
        Assert.assertNull(AgentStepTelemetry.undecidedReviewOf(Map.of("action", "proceed")));
    }

    // What a step schedules carries the step's span as its parent, and keeps the root and link it was given.
    @Test
    public void testAStepsContextKeepsTheRootAndLinkItWasGiven() {
        Span step = Span.wrap(SpanContext.create("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331",
                TraceFlags.getSampled(), TraceState.getDefault()));
        Map<String, String> carried = Map.of(WorkerSpans.TRACE_ID, "0af7651916cd43dd8448eb211c80319c",
                WorkerSpans.SPAN_ID, "00f067aa0ba902b7", WorkerSpans.ROOT_INSTANCE_ID, "agent-1",
                WorkerSpans.LINK_TRACE_ID, "4bf92f3577b34da6a3ce929d0e0e4736",
                WorkerSpans.LINK_SPAN_ID, "53995c3f42cd8ad8");
        Map<String, String> own = WorkerSpans.under(step, carried);
        Assert.assertEquals(own.get(WorkerSpans.SPAN_ID), "b7ad6b7169203331");
        Assert.assertEquals(own.get(WorkerSpans.ROOT_INSTANCE_ID), "agent-1");
        Assert.assertEquals(own.get(WorkerSpans.LINK_SPAN_ID), "53995c3f42cd8ad8");
        Assert.assertNull(WorkerSpans.under(null, carried), "a step with no span leaves the context alone");
    }

    private static void assertWait(AgentStep step, String operation) {
        Map<String, String> tags = AgentStepTelemetry.stepTags(step);
        Assert.assertEquals(tags.get(AgentStepTelemetry.GEN_AI_OPERATION_NAME), operation, step.event());
        Assert.assertFalse(tags.containsKey(AgentStepTelemetry.GEN_AI_TOOL_NAME), step.event());
        Assert.assertFalse(tags.containsKey(AgentStepTelemetry.GEN_AI_TOOL_TYPE), step.event());
    }

    @Test
    public void testAModelCallIsNotAToolExecution() {
        Map<String, String> tags = AgentStepTelemetry.stepTags(
                AgentStep.modelCall("workflow-stockAgent", "llmChat", 12, null));
        Assert.assertFalse(tags.containsKey(AgentStepTelemetry.GEN_AI_OPERATION_NAME));
        Assert.assertFalse(tags.containsKey(AgentStepTelemetry.GEN_AI_TOOL_NAME));
    }
}

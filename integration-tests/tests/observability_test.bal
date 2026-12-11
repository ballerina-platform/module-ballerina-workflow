// Copyright (c) 2026, WSO2 LLC. (https://www.wso2.com).
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.

// ================================================================================
// OBSERVABILITY - TESTS
// ================================================================================
// Runs with metrics (Prometheus) and tracing (mock tracer) enabled, asserting the real emission paths.

import ballerina/lang.runtime;
import ballerina/observe;
import ballerina/observe.mockextension as mock;
import ballerina/test;
import ballerina/workflow;
import ballerina/workflow.management;
import ballerina/workflow.observe as wfobserve;

import ballerinax/prometheus as _;

// Service names under which the runtime may register spans; the mock tracer
// stores finished spans per service. The module publishes its own under "workflow".
final readonly & string[] spanServiceCandidates = ["workflow", "Ballerina", "Unknown Service"];

@test:Config {
    groups: ["integration", "observability"]
}
function testWorkflowMetricsEmission() returns error? {
    if !observe:isMetricsEnabled() {
        // The auth-variant runs regenerate Config.toml without [ballerina.observe];
        // there is nothing to assert when metrics are off — the wrapper is a no-op.
        return;
    }
    string workflowId = check workflow:run(observabilityFlow, {name: "metrics"});
    runtime:sleep(1);
    check workflow:sendData(observabilityFlow, workflowId, "obsApproval", true);
    anydata result = check workflow:getWorkflowResult(workflowId, 60);
    test:assertEquals(result, "obs:metrics", "Workflow should complete normally");

    // Every lifecycle event is one increment of workflow_events_total, distinguished by tags;
    // the identity tags (module, type, remote_url, task_queue, host) ride on every sample.
    check assertMetricAtLeast("workflow_events_total",
            {module: "workflow", 'type: "worker", event: "started",
                workflow_type: "workflow-observabilityFlow"}, 1.0);
    check assertMetricAtLeast("workflow_events_total",
            {event: "closed", workflow_type: "workflow-observabilityFlow",
                outcome: "success", error_type: "none"}, 1.0);
    // Activities are scheduled under their plain function name (no workflow qualifier).
    check assertMetricAtLeast("workflow_events_total",
            {event: "activity_executed", activity_type: "observabilityEcho",
                workflow_type: "workflow-observabilityFlow", outcome: "success"}, 1.0);
    check assertMetricAtLeast("workflow_events_total",
            {module: "workflow", 'type: "client", event: "data_sent", data_name: "obsApproval",
                workflow_type: "none", outcome: "success"}, 1.0);

    // Duration summaries exist for the completed run (value is duration, not a count).
    test:assertTrue(findMetricValue("workflow_duration_seconds",
            {workflow_type: "workflow-observabilityFlow", outcome: "success"}) !is (),
            "workflow_duration_seconds should be recorded for the completed run");
    test:assertTrue(findMetricValue("workflow_activity_duration_seconds",
            {activity_type: "observabilityEcho", outcome: "success"}) !is (),
            "workflow_activity_duration_seconds should be recorded for the activity execution");
}

@test:Config {
    groups: ["integration", "observability"]
}
function testWorkflowFailureMetricsEmission() returns error? {
    if !observe:isMetricsEnabled() {
        return;
    }
    string workflowId = check workflow:run(observabilityFailingFlow);
    anydata|error result = workflow:getWorkflowResult(workflowId, 60);
    test:assertTrue(result is error, "Failing workflow should surface an error result");

    check assertMetricAtLeast("workflow_events_total",
            {event: "closed", workflow_type: "workflow-observabilityFailingFlow",
                outcome: "failure", error_type: "ApplicationFailure"}, 1.0);
}

@test:Config {
    groups: ["integration", "observability"]
}
function testWorkflowSpanEmission() returns error? {
    if !observe:isTracingEnabled() {
        return;
    }
    string workflowId = check workflow:run(observabilityFlow, {name: "spans"});
    runtime:sleep(1);
    check workflow:sendData(observabilityFlow, workflowId, "obsApproval", true);
    anydata result = check workflow:getWorkflowResult(workflowId, 60);
    test:assertEquals(result, "obs:spans", "Workflow should complete normally");

    mock:Span startSpan = check findSpan("start_workflow workflow-observabilityFlow", workflowId);
    test:assertEquals(startSpan.tags["span.type"], "workflow", "start span should be typed as a workflow span");
    test:assertEquals(startSpan.tags["workflow.operation.name"], "start_workflow");
    test:assertEquals(startSpan.tags["workflow.type"], "workflow-observabilityFlow");
    test:assertEquals(startSpan.tags["module"], "workflow", "spans carry the standard identity tags");
    test:assertEquals(startSpan.tags["type"], "client", "client-side spans identify their side");
    test:assertTrue(startSpan.tags.hasKey("task.queue"), "spans carry the task queue identity tag");

    mock:Span sendSpan = check findSpan("send_data obsApproval", workflowId);
    test:assertEquals(sendSpan.tags["workflow.data.name"], "obsApproval");

    mock:Span resultSpan = check findSpan(string `get_workflow_result ${workflowId}`, workflowId);
    test:assertEquals(resultSpan.tags["workflow.operation.name"], "get_workflow_result");

    // Three separate calls with no context to hand on, one trace: they all name the same instance.
    test:assertEquals(sendSpan.traceId, startSpan.traceId, "sending data joins the run's trace");
    test:assertEquals(resultSpan.traceId, startSpan.traceId, "waiting for the result joins the run's trace");

    // The run's execution joins the trace that started it: the run, its activity attempt and the
    // data event it received are worker spans under the start span's trace.
    mock:Span[] story = check workerSpansOf(workflowId, 3);
    test:assertTrue(hasOperation(story, "workflow workflow-observabilityFlow"), "the run itself is a span");
    test:assertTrue(hasOperation(story, "activity observabilityEcho"), "each activity attempt is a span");
    test:assertTrue(hasOperation(story, "workflow.data_received obsApproval"), "each data event received is a span");
    foreach mock:Span span in story {
        test:assertEquals(span.traceId, startSpan.traceId,
                string `worker span '${span.operationName}' should join the trace that started the run`);
        test:assertEquals(span.tags["workflow.run.id"] is string, true, "worker spans name the run");
    }

    // The propagated context, not just the shared trace id: the attempt nests under the run, and the
    // run and its start hang from the same derived anchor.
    mock:Span runSpan = check spanNamed(story, "workflow workflow-observabilityFlow");
    test:assertEquals(runSpan.parentId, startSpan.parentId, "the run and its start hang from the same anchor");
    mock:Span attempt = check spanNamed(story, "activity observabilityEcho");
    test:assertEquals(attempt.parentId, runSpan.spanId, "an activity attempt nests under the run span");
}

@test:Config {
    groups: ["integration", "observability"]
}
function testHumanTaskDecisionTelemetry() returns error? {
    string workflowId = check workflow:run(observabilityApprovalFlow, {name: "decision"});
    management:HumanTaskGroup[] groups = check waitForPendingHumanTask(workflowId);
    string taskId = groups[0].taskIds[0];

    // Someone outside the task's roles is refused — and the refusal is itself a recorded decision.
    error? refused = workflow:completeHumanTask(taskId, {approved: true},
            callerRoles = ["OBS_BYSTANDER"], userId = "mallory");
    test:assertTrue(refused is error, "A caller outside the task's roles must be refused");
    // A result of the wrong shape is refused too, by someone who was allowed to decide.
    error? malformed = workflow:completeHumanTask(taskId, {approved: "yes"},
            callerRoles = ["OBS_APPROVER"], userId = "erin");
    test:assertTrue(malformed is error, "A completion whose payload is the wrong shape must be refused");

    // An administrator moves the deadline; someone who does not administer the task is refused.
    check management:extendTaskDeadline(taskId, 60000, callerRoles = ["OBS_OPS"], userId = "dana");
    error? refusedAct = management:extendTaskDeadline(taskId, 60000,
            callerRoles = ["OBS_BYSTANDER"], userId = "mallory");
    test:assertTrue(refusedAct is error, "A caller who does not administer the task must be refused");

    check workflow:completeHumanTask(taskId, {approved: true}, callerRoles = ["OBS_APPROVER"], userId = "alice");
    anydata result = check workflow:getWorkflowResult(workflowId, 60);
    test:assertEquals(result, "obs:approved", "The approved task should complete the workflow");

    if observe:isMetricsEnabled() {
        // The task's child workflow doubles as its lifecycle: created, decided-and-closed,
        // and how long the decision took — all under its kind and declared name.
        check assertMetricAtLeast("workflow_events_total",
                {event: "started", task_kind: "HUMAN_TASK",
                    task_name: "observabilityApprovalFlow.obsApprove"}, 1.0);
        check assertMetricAtLeast("workflow_events_total",
                {event: "closed", task_kind: "HUMAN_TASK",
                    task_name: "observabilityApprovalFlow.obsApprove", outcome: "success"}, 1.0);
        test:assertTrue(findMetricValue("workflow_duration_seconds",
                {task_kind: "HUMAN_TASK", task_name: "observabilityApprovalFlow.obsApprove"}) !is (),
                "time-to-decision is the task child workflow's duration summary");
        check assertMetricAtLeast("workflow_events_total",
                {event: "task_decided", task_kind: "HUMAN_TASK", action: "complete", outcome: "success"}, 1.0);
        // A refused decision is a failure event carrying the refusing error's type; it never
        // resolved the task, so the task_name dimension holds the `none` sentinel.
        check assertMetricAtLeast("workflow_events_total",
                {event: "task_decided", task_kind: "HUMAN_TASK", action: "complete",
                    task_name: "none", outcome: "failure", error_type: "error"}, 1.0);
    }
    if observe:isTracingEnabled() {
        mock:Span accepted = check findDecisionSpan("complete_human_task", "workflow.human_task.id", taskId, "alice");
        test:assertEquals(accepted.tags["user.roles"], "OBS_APPROVER", "the span should say in which role alice decided");
        test:assertEquals(accepted.tags["workflow.task.action"], "complete");
        test:assertEquals(accepted.tags["user.identity.source"], "asserted",
                "an embedded-API decision's identity is what the caller asserted");
        string taskName = accepted.tags["workflow.task.name"] ?: "";
        test:assertTrue(taskName.endsWith("obsApprove"),
                "an accepted decision's span should name the task, got '" + taskName + "'");
        if wfobserve:isHumanTaskContentCaptured() {
            test:assertEquals(accepted.tags["workflow.task.content"], "{\"approved\":true}",
                    "with content capture on, the span should carry the submitted result");
            test:assertEquals(accepted.tags["workflow.task.input"], "{\"name\":\"decision\"}",
                    "with content capture on, the span should carry what the approver was shown");
        } else {
            test:assertFalse(accepted.tags.hasKey("workflow.task.content"),
                    "with content capture off, the submitted result must stay off the span");
            test:assertFalse(accepted.tags.hasKey("workflow.task.input"),
                    "with content capture off, the task input must stay off the span");
        }

        mock:Span denied = check findDecisionSpan("complete_human_task", "workflow.human_task.id", taskId, "mallory");
        test:assertEquals(denied.tags["user.roles"], "OBS_BYSTANDER", "a refused decision still records who tried");
        test:assertFalse(denied.tags.hasKey("workflow.task.name"),
                "a refused decision never resolved the task, so it cannot name it");
        // The runtime read the task's memo before refusing, so it knows which run owns the task: the
        // refusal belongs on that run's trace, where someone auditing the run will look for it.
        test:assertEquals(denied.tags["workflow.instance.id"], workflowId,
                "a refused decision the runtime could place still joins the run's trace");
        mock:Span runStart = check findSpan("start_workflow workflow-observabilityApprovalFlow", workflowId);
        test:assertEquals(denied.traceId, runStart.traceId, "and that trace is the run's own");
        mock:Span malformedSpan = check findDecisionSpan("complete_human_task", "workflow.human_task.id",
                taskId, "erin");
        test:assertEquals(malformedSpan.tags["workflow.instance.id"], workflowId,
                "a wrong-shape payload is refused on the run's trace, not in a trace of its own");
        test:assertEquals(malformedSpan.traceId, runStart.traceId);

        // An administrator's act is a decision on the task too: accepted or refused, the runtime read the
        // task's memo first, so the act names the owning run and joins its trace.
        mock:Span extended = check findDecisionSpan("administer_task", "workflow.task.id", taskId, "dana");
        test:assertEquals(extended.tags["workflow.task.action"], "extendDeadline");
        test:assertTrue((extended.tags["workflow.task.name"] ?: "").endsWith("obsApprove"),
                "an accepted act's span should name the task");
        test:assertEquals(extended.tags["workflow.instance.id"], workflowId,
                "the act names the run that owns the task");
        test:assertEquals(extended.traceId, runStart.traceId, "and joins that run's trace");
        mock:Span refusedAdmin = check findDecisionSpan("administer_task", "workflow.task.id", taskId, "mallory");
        test:assertFalse(refusedAdmin.tags.hasKey("workflow.task.name"),
                "a refused act never touched the task, so it cannot name it");
        test:assertEquals(refusedAdmin.tags["workflow.instance.id"], workflowId,
                "a refused act the runtime could place still joins the run's trace");
        test:assertEquals(refusedAdmin.traceId, runStart.traceId, "and that trace is the run's own");
    }
}

@test:Config {
    groups: ["integration", "observability"]
}
function testReviewActivityDecisionTelemetry() returns error? {
    string workflowId = check workflow:run(observabilityReviewFlow, {name: "fail"});
    management:ReviewActivitySummary review = check waitForPendingReviewActivity(workflowId);

    // Decide through executeCommand with a gateway-style verified identity, so the
    // provenance rides the whole command path into the decision's telemetry.
    json|management:Error decided = management:executeCommand({
        operation: management:DECIDE_REVIEW_ACTIVITY,
        params: {taskId: review.taskId, action: "proceed-with-input", input: {mode: "ok"}},
        identity: {userId: "bob", roles: ["OBS_REVIEWER"], identitySource: "verified"}
    });
    test:assertTrue(decided !is management:Error, "The reviewer's decision should be accepted");
    anydata result = check workflow:getWorkflowResult(workflowId, 60);
    test:assertEquals(result, "obs:recovered:ok", "The reviewer's input should let the step recover");

    if observe:isMetricsEnabled() {
        check assertMetricAtLeast("workflow_events_total",
                {event: "task_decided", task_kind: "REVIEW_ACTIVITY", action: "proceed-with-input",
                    outcome: "success"}, 1.0);
        check assertMetricAtLeast("workflow_events_total",
                {event: "closed", task_kind: "REVIEW_ACTIVITY",
                    task_name: "observabilityReviewFlow.obsRecoverableStep", outcome: "success"}, 1.0);
    }
    if observe:isTracingEnabled() {
        mock:Span span = check findDecisionSpan("complete_review_activity", "workflow.review_activity.id",
                review.taskId, "bob");
        test:assertEquals(span.tags["user.roles"], "OBS_REVIEWER");
        test:assertEquals(span.tags["workflow.task.action"], "proceed-with-input");
        test:assertEquals(span.tags["user.identity.source"], "verified",
                "a decision carrying a gateway-verified identity says so on its span");
        if wfobserve:isHumanTaskContentCaptured() {
            string content = span.tags["workflow.task.content"] ?: "";
            test:assertTrue(content.includes("\"mode\":\"ok\""),
                    "with content capture on, the span should carry the reviewer's input, got '" + content + "'");
            string reviewed = span.tags["workflow.task.input"] ?: "";
            test:assertTrue(reviewed.includes("\"mode\":\"fail\""),
                    "with content capture on, the span should carry the reviewed activity's arguments, got '"
                    + reviewed + "'");
        } else {
            test:assertFalse(span.tags.hasKey("workflow.task.content"));
            test:assertFalse(span.tags.hasKey("workflow.task.input"));
        }
    }
}

@test:Config {
    groups: ["integration", "observability"]
}
function testWorkflowControlMetricsEmission() returns error? {
    if !observe:isMetricsEnabled() {
        return;
    }
    string workflowId = check workflow:run(observabilityFlow, {name: "control"});
    runtime:sleep(1);
    check management:suspendWorkflow(workflowId);
    check management:resumeWorkflow(workflowId);
    check workflow:sendData(observabilityFlow, workflowId, "obsApproval", true);
    anydata result = check workflow:getWorkflowResult(workflowId, 60);
    test:assertEquals(result, "obs:control", "The workflow should complete after the suspend/resume cycle");

    string doomed = check workflow:run(observabilityFlow, {name: "terminate"});
    runtime:sleep(1);
    check management:terminateWorkflow(doomed, "", reason = "observability test");

    error? missing = management:suspendWorkflow("obs-no-such-workflow");
    test:assertTrue(missing is error, "Suspending an unknown instance must be refused");

    // Control operations are client-side events: the instance's type is unknown there, so
    // workflow_type holds the sentinel; a refused operation is a failure with its error type.
    check assertMetricAtLeast("workflow_events_total",
            {'type: "client", event: "suspended", workflow_type: "none", outcome: "success"}, 1.0);
    check assertMetricAtLeast("workflow_events_total",
            {'type: "client", event: "resumed", outcome: "success"}, 1.0);
    check assertMetricAtLeast("workflow_events_total",
            {'type: "client", event: "terminated", outcome: "success"}, 1.0);
    check assertMetricAtLeast("workflow_events_total",
            {'type: "client", event: "suspended", outcome: "failure"}, 1.0);
}

@test:Config {
    groups: ["integration", "observability"]
}
function testDurableAgentStepMetrics() returns error? {
    if !observe:isMetricsEnabled() {
        return;
    }
    // Steps are recorded as the agent makes progress, so the task is decided before asserting.
    string agentId = check observabilityAgent.run("observe every step");
    management:HumanTaskGroup[] groups = check waitForPendingHumanTask(agentId, 30);
    check workflow:completeHumanTask(groups[0].taskIds[0], {approved: true},
            callerRoles = ["OBS_APPROVER"], userId = "alice");
    string result = check observabilityAgent.waitForResult(agentId);
    test:assertEquals(result, "obs agent done", "The scripted agent should finish after the sign-off");

    // Thinking: one model call per loop iteration (five here).
    check assertMetricAtLeast("workflow_events_total",
            {'type: "worker", event: "agent_model_called", workflow_type: "workflow-observabilityAgent",
                activity_type: "llmChat", outcome: "success"}, 5.0);
    // The activity tool, under the name the model called it by.
    check assertMetricAtLeast("workflow_events_total",
            {event: "agent_tool_called", workflow_type: "workflow-observabilityAgent",
                tool_name: "obsAgentLookup", activity_type: "obsAgentLookup", outcome: "success"}, 1.0);
    // The sleep ran its full second.
    check assertMetricAtLeast("workflow_events_total",
            {event: "agent_slept", workflow_type: "workflow-observabilityAgent", action: "completed",
                outcome: "success"}, 1.0);
    // Nobody sent obsGreenLight, so the wait timed out — a failure naming the timeout.
    check assertMetricAtLeast("workflow_events_total",
            {event: "agent_event_received", workflow_type: "workflow-observabilityAgent",
                data_name: "obsGreenLight", outcome: "failure", error_type: "TIMEOUT"}, 1.0);
    // The human task the agent created, from creation to alice's sign-off.
    check assertMetricAtLeast("workflow_events_total",
            {event: "agent_task_awaited", workflow_type: "workflow-observabilityAgent", task_kind: "HUMAN_TASK",
                task_name: "observabilityAgent.obsSignoff", tool_name: "obsSignoff", outcome: "success"}, 1.0);
    // The task child's own lifecycle is recorded too, under the same task name.
    check assertMetricAtLeast("workflow_events_total",
            {event: "started", task_kind: "HUMAN_TASK", task_name: "observabilityAgent.obsSignoff"}, 1.0);

    // Every step has a duration summary; the task's is its creation-to-completion time.
    test:assertTrue(findMetricValue("workflow_agent_step_duration_seconds",
            {event: "agent_task_awaited", task_name: "observabilityAgent.obsSignoff", outcome: "success"}) !is (),
            "the agent's wait on its human task should be summarized");
    float? slept = findMetricValue("workflow_agent_step_duration_seconds",
            {event: "agent_slept", workflow_type: "workflow-observabilityAgent"});
    test:assertTrue(slept is float && slept >= 1.0,
            "the sleep step's duration should cover the second it slept, got " + slept.toString());
    test:assertTrue(findMetricValue("workflow_agent_step_duration_seconds",
            {event: "agent_model_called", activity_type: "llmChat"}) !is (),
            "model calls should be summarized");

    if observe:isTracingEnabled() {
        // Every step is also a span on the agent's run: the sleep, the wait that timed out (an error
        // span naming the timeout), the tool, the task it handed to a person, and the model calls.
        mock:Span[] story = check workerSpansOf(agentId, 6);
        test:assertTrue(hasOperation(story, "agent.sleep"));
        test:assertTrue(hasOperation(story, "execute_tool obsAgentLookup"));
        test:assertTrue(hasOperation(story, "agent.task_wait obsSignoff"));
        test:assertTrue(hasOperation(story, "agent.model_call llmChat"));
        // The tool span carries the GenAI attributes a trace viewer lists tool executions by.
        mock:Span tool = check spanNamed(story, "execute_tool obsAgentLookup");
        test:assertEquals(tool.tags["gen_ai.operation.name"], "execute_tool");
        test:assertEquals(tool.tags["gen_ai.tool.name"], "obsAgentLookup");
        test:assertEquals(tool.tags["gen_ai.tool.type"], "function");
        test:assertEquals(tool.tags["gen_ai.tool.call.id"], "obs-3", "the model's tool call id is recorded");
        test:assertTrue((tool.tags["gen_ai.tool.call.arguments"] ?: "").includes("laptop"),
                "the tool's arguments are recorded");
        test:assertTrue((tool.tags["gen_ai.tool.call.result"] ?: "").includes("laptop is available"),
                "the tool's result is recorded");
        test:assertEquals(tool.tags["gen_ai.tool.arguments"], tool.tags["gen_ai.tool.call.arguments"]);
        test:assertEquals(tool.tags["gen_ai.tool.output"], tool.tags["gen_ai.tool.call.result"]);
        // The work a step did sits under the step: the tool's attempt under the tool call, a model
        // attempt under a model call.
        mock:Span toolAttempt = check findSpan("activity obsAgentLookup", agentId);
        test:assertEquals(toolAttempt.parentId, tool.spanId, "the tool's attempt nests under the tool call");
        mock:Span modelAttempt = check findSpan("activity llmChat", agentId);
        test:assertTrue(story.some(span => span.operationName == "agent.model_call llmChat"
                && span.spanId == modelAttempt.parentId), "a model attempt nests under its model call");
        mock:Span timedOut = check spanNamed(story, "agent.event_wait obsGreenLight");
        test:assertEquals(timedOut.tags["error"], "true", "a wait that timed out is an error span");
        test:assertEquals(timedOut.tags["error.type"], "TIMEOUT");
        test:assertEquals(timedOut.tags["workflow.data.name"], "obsGreenLight");
        mock:Span task = check spanNamed(story, "agent.task_wait obsSignoff");
        // A wait ends on something outside the agent: its own operation, and no tool name.
        test:assertEquals(task.tags["gen_ai.operation.name"], "wait_for_human_task");
        test:assertFalse(task.tags.hasKey("gen_ai.tool.name"), "a human task wait is not a tool execution");
        test:assertEquals(timedOut.tags["gen_ai.operation.name"], "wait_for_event");
        test:assertFalse(timedOut.tags.hasKey("gen_ai.tool.name"), "an event wait is not a tool execution");
        mock:Span sleepSpan = check spanNamed(story, "agent.sleep");
        test:assertEquals(sleepSpan.tags["gen_ai.operation.name"], "wait_for_timer");
        test:assertFalse(sleepSpan.tags.hasKey("gen_ai.tool.name"), "a sleep is not a tool execution");
        mock:Span modelCall = check spanNamed(story, "agent.model_call llmChat");
        test:assertFalse(modelCall.tags.hasKey("gen_ai.operation.name"), "a model call is not a tool execution");
        test:assertEquals(task.tags["workflow.task.name"], "observabilityAgent.obsSignoff");
        mock:Span startSpan = check findSpan("start_agent observabilityAgent", agentId);
        foreach mock:Span span in story {
            test:assertEquals(span.traceId, startSpan.traceId,
                    string `agent step '${span.operationName}' should join the trace that started the agent`);
        }
    }
}

@test:Config {
    groups: ["integration", "observability"]
}
function testChildWorkflowActivityJoinsTheRootTrace() returns error? {
    if !observe:isTracingEnabled() {
        return;
    }
    string name = uniqueId("obs-tree");
    string workflowId = check workflow:run(observabilityParentFlow, {name});
    anydata result = check workflow:getWorkflowResult(workflowId, 60);
    test:assertEquals(<string>result, "obs:" + name, "the parent returns what the child's activity echoed");

    // The activity ran inside the child, which knows only the workflow that scheduled it. The run's
    // context carries the tree's root, so the attempt names it and joins the trace the parent opened.
    mock:Span parentRun = check findSpan("workflow workflow-observabilityParentFlow", workflowId);
    mock:Span attempt = check spanInTree("activity observabilityEcho", workflowId);
    test:assertNotEquals(attempt.tags["workflow.instance.id"], workflowId,
            "the attempt belongs to the child, not to the run that started the tree");
    test:assertEquals(attempt.traceId, parentRun.traceId, "the child's activity joins the root's trace");
}

// ================================================================================
// HELPERS
// ================================================================================

// The current value of the metric matching the name and tag subset, or () when absent.
function findMetricValue(string name, map<string> expectedTags) returns float? {
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name != name {
            continue;
        }
        boolean matches = true;
        foreach [string, string] [key, value] in expectedTags.entries() {
            if metric.tags[key] != value {
                matches = false;
                break;
            }
        }
        if matches {
            int|float value = metric.value;
            return value is int ? <float>value : value;
        }
    }
    return ();
}

// Asserts a metric reaches the minimum, retrying briefly: worker-side recording lags result delivery.
function assertMetricAtLeast(string name, map<string> expectedTags, float minimum) returns error? {
    float? value = ();
    foreach int attempt in 0 ..< 10 {
        value = findMetricValue(name, expectedTags);
        if value is float && value >= minimum {
            return;
        }
        runtime:sleep(0.5);
    }
    return error(string `metric '${name}' with tags ${expectedTags.toString()} expected to reach ` +
            string `${minimum} but was ${value is float ? value.toString() : "absent"}`);
}

// Finds a decision span by workflow.operation.name tag, task-id tag and decider, retrying briefly.
// Keyed on the decider too: a refused and an accepted decision on one task are two spans.
function findDecisionSpan(string operationName, string idTag, string taskId, string userId)
        returns mock:Span|error {
    foreach int attempt in 0 ..< 10 {
        foreach string serviceName in spanServiceCandidates {
            foreach mock:Span span in mock:getFinishedSpans(serviceName) {
                if span.tags["workflow.operation.name"] == operationName && span.tags[idTag] == taskId
                        && span.tags["user.id"] == userId {
                    return span;
                }
            }
        }
        runtime:sleep(0.5);
    }
    return error(string `decision span '${operationName}' for task '${taskId}' by '${userId}' was not recorded`);
}

// The worker-side spans tagged with the instance, once at least `atLeast` of them have finished.
function workerSpansOf(string instanceId, int atLeast) returns mock:Span[]|error {
    mock:Span[] found = [];
    foreach int attempt in 0 ..< 20 {
        found = from mock:Span span in mock:getFinishedSpans("workflow")
            where span.tags["workflow.instance.id"] == instanceId && span.tags["type"] == "worker"
            select span;
        if found.length() >= atLeast {
            return found;
        }
        runtime:sleep(0.5);
    }
    return error(string `only ${found.length()} worker spans finished for ${instanceId}`);
}

// A worker span of a run's tree: one naming `rootInstanceId` as its root, retrying briefly.
function spanInTree(string operationName, string rootInstanceId) returns mock:Span|error {
    foreach int attempt in 0 ..< 20 {
        foreach mock:Span span in mock:getFinishedSpans("workflow") {
            if span.operationName == operationName && span.tags["workflow.root.instance.id"] == rootInstanceId {
                return span;
            }
        }
        runtime:sleep(0.5);
    }
    return error(string `no '${operationName}' span named '${rootInstanceId}' as its root`);
}

function hasOperation(mock:Span[] spans, string operationName) returns boolean {
    return spans.some(span => span.operationName == operationName);
}

@test:Config {}
function testReviewRaisedByAFailedAgentToolIsAHumanApprovalSpan() returns error? {
    if !observe:isTracingEnabled() {
        return;
    }
    string agentId = check observabilityReviewAgent.run("Is the laptop available?");
    management:ReviewActivitySummary review = check waitForPendingReviewActivity(agentId);
    check management:completeReviewActivity(review.taskId, {action: "proceed"}, callerRoles = ["OBS_REVIEWER"],
            userId = "obs-reviewer");
    string result = check observabilityReviewAgent.waitForResult(agentId, timeout = {seconds: 60});
    test:assertEquals(result, "obs review agent done");

    mock:Span[] story = check workerSpansOf(agentId, 4);
    mock:Span reviewSpan = check spanNamed(story, "agent.tool_review obsFailingLookup");
    test:assertEquals(reviewSpan.tags["gen_ai.operation.name"], "request_human_approval");
    test:assertEquals(reviewSpan.tags["gen_ai.tool.name"], "obsFailingLookup");
    test:assertEquals(reviewSpan.tags["gen_ai.tool.call.id"], "obs-review-1");
    test:assertEquals(reviewSpan.tags["workflow.review.trigger"], "on_failure");
    test:assertEquals(reviewSpan.tags["workflow.task.action"], "proceed");
    // The tool call covers the failed attempt, the review and the attempt that recovered.
    mock:Span tool = check spanNamed(story, "execute_tool obsFailingLookup");
    test:assertEquals(reviewSpan.parentId, tool.spanId, "the review nests under the tool call that raised it");
    test:assertEquals(tool.tags["gen_ai.operation.name"], "execute_tool");
    test:assertEquals(tool.tags["gen_ai.tool.call.id"], "obs-review-1");
    test:assertFalse(tool.tags.hasKey("error"), "the call recovered after the review");
}

function spanNamed(mock:Span[] spans, string operationName) returns mock:Span|error {
    foreach mock:Span span in spans {
        if span.operationName == operationName {
            return span;
        }
    }
    return error(string `no span named '${operationName}'`);
}

// Finds a finished span by operation name carrying the workflow instance ID, retrying briefly.
function findSpan(string operationName, string workflowId) returns mock:Span|error {
    foreach int attempt in 0 ..< 10 {
        foreach string serviceName in spanServiceCandidates {
            foreach mock:Span span in mock:getFinishedSpans(serviceName) {
                if span.operationName == operationName && span.tags["workflow.instance.id"] == workflowId {
                    return span;
                }
            }
        }
        runtime:sleep(0.5);
    }
    return error(string `span '${operationName}' for workflow '${workflowId}' was not recorded`);
}

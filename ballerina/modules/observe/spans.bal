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

import ballerina/log;

# Represents a tracing span for starting a workflow instance.
public isolated distinct class StartWorkflowSpan {
    *WorkflowSpan;
    private final BaseSpanImp baseSpan;

    isolated function init(string workflowType) {
        self.baseSpan = new (string `${START_WORKFLOW} ${workflowType}`);
        self.baseSpan.addTag(OPERATION_NAME, START_WORKFLOW);
        self.baseSpan.addTag(WORKFLOW_TYPE, workflowType);
    }

    # Records the instance ID assigned to the started workflow.
    #
    # + instanceId - The workflow instance identifier
    public isolated function addInstanceId(string instanceId) {
        self.baseSpan.addTag(INSTANCE_ID, instanceId);
    }

    # Closes the span and records its final status.
    #
    # + err - Optional error that indicates if the operation failed
    public isolated function close(error? err = ()) {
        self.baseSpan.close(err);
    }
}

# Represents a tracing span for sending data to a running workflow instance.
public isolated distinct class SendDataSpan {
    *WorkflowSpan;
    private final BaseSpanImp baseSpan;

    isolated function init(string instanceId, string dataName) {
        self.baseSpan = new (string `${SEND_DATA} ${dataName}`);
        self.baseSpan.addTag(OPERATION_NAME, SEND_DATA);
        self.baseSpan.addTag(INSTANCE_ID, instanceId);
        self.baseSpan.addTag(DATA_NAME, dataName);
    }

    # Closes the span and records its final status.
    #
    # + err - Optional error that indicates if the operation failed
    public isolated function close(error? err = ()) {
        self.baseSpan.close(err);
    }
}

# Represents a tracing span for waiting on a workflow instance's result.
public isolated distinct class GetWorkflowResultSpan {
    *WorkflowSpan;
    private final BaseSpanImp baseSpan;

    isolated function init(string instanceId) {
        self.baseSpan = new (string `${GET_WORKFLOW_RESULT} ${instanceId}`);
        self.baseSpan.addTag(OPERATION_NAME, GET_WORKFLOW_RESULT);
        self.baseSpan.addTag(INSTANCE_ID, instanceId);
    }

    # Closes the span and records its final status.
    #
    # + err - Optional error that indicates if the operation failed
    public isolated function close(error? err = ()) {
        self.baseSpan.close(err);
    }
}

# The kind of task a person decides on.
public enum TaskKind {
    HUMAN_TASK,
    REVIEW_ACTIVITY,
    # Either kind: an administrator's act names the task id, and the runtime knows which it is.
    TASK
}

# What a person decided: `complete` or `fail` for a human task; `proceed`,
# `proceed-with-input` or `reject` for a review activity.
public type TaskAction "complete"|"fail"|"proceed"|"proceed-with-input"|"reject"|"reassign"|"extendDeadline";

# An administrator's acts on a live task.
public type AdministrationAction "reassign"|"extendDeadline";

# Where a decision's user identity came from: `verified` when it was resolved from a
# credential the receiving service's auth layer validated (a JWT claim, a basic-auth
# username), `asserted` when the application or a forwarded header supplied it.
public type IdentitySource "asserted"|"verified";

# Decision content longer than this is cut, so one oversized submission cannot flood a span
# or a log line.
const int MAX_CONTENT_CHARS = 8192;

const string DECISION_ACCEPTED = "accepted";
const string DECISION_DENIED = "denied";
// A refusal that never resolved the task has no name for it; the uniform label
// contract uses the `none` sentinel for a dimension with no value.
const string UNKNOWN_TASK_NAME = "none";

# One decision a person makes on a task, as a span that also writes the decision's audit entry and counts it.
# The audit entry is written whether or not tracing or metrics are enabled.
public isolated distinct class TaskDecisionSpan {
    *WorkflowSpan;
    private final BaseSpanImp baseSpan;
    private final TaskKind kind;
    private final string taskId;
    private final TaskAction action;
    private string? userId = ();
    private string[] & readonly userRoles = [];
    private IdentitySource identitySource = "asserted";
    private string? contentJson = ();
    private string? taskInputJson = ();
    private string? taskName = ();
    private string? parentWorkflowId = ();
    private string[] & readonly assignedRoles = [];

    isolated function init(TaskKind kind, string taskId, TaskAction action) {
        self.kind = kind;
        self.taskId = taskId;
        self.action = action;
        Operations operation = kind == TASK ? ADMINISTER_TASK
            : kind == HUMAN_TASK ? (action == "fail" ? FAIL_HUMAN_TASK : COMPLETE_HUMAN_TASK)
            : COMPLETE_REVIEW_ACTIVITY;
        self.baseSpan = new (string `${operation} ${taskId}`);
        self.baseSpan.addTag(OPERATION_NAME, operation);
        self.baseSpan.addTag(kind == TASK ? TASK_ID : kind == HUMAN_TASK ? HUMAN_TASK_ID : REVIEW_ACTIVITY_ID, taskId);
        self.baseSpan.addTag(TASK_ACTION, action);
    }

    # Records who decided, as the caller identified them, and where that identity came from.
    # + identitySource - `verified` when resolved from a credential the receiving service validated
    public isolated function addDecider(string? userId, string[]? roles,
            IdentitySource identitySource = "asserted") {
        string[] & readonly presented = (roles ?: []).cloneReadOnly();
        lock {
            self.userId = userId;
            self.userRoles = presented;
            self.identitySource = identitySource;
        }
        if userId is string {
            self.baseSpan.addTag(USER_ID, userId);
        }
        if presented.length() > 0 {
            self.baseSpan.addTag(USER_ROLES, string:'join(",", ...presented));
        }
        self.baseSpan.addTag(IDENTITY_SOURCE, identitySource);
    }

    # Records what the person submitted. A no-op when `captureHumanTaskContent` is off.
    # + content - The submitted value
    public isolated function addContent(anydata content) {
        if !captureHumanTaskContent {
            return;
        }
        string text = boundedJson(content);
        lock {
            self.contentJson = text;
        }
        self.baseSpan.addTag(TASK_CONTENT, text);
    }

    # Records what the runtime confirmed on accepting the decision: task name, parent, allowed roles and input.
    # + receipt - The receipt the runtime returned for the accepted decision
    public isolated function addTaskDetails(map<anydata> receipt) {
        anydata name = receipt["taskName"];
        anydata parent = receipt["parentWorkflowId"];
        anydata root = receipt["rootWorkflowId"];
        anydata roles = receipt["assignedRoles"];
        string[] & readonly allowed = (roles is anydata[])
            ? (from anydata role in roles where role is string select role).cloneReadOnly()
            : [];
        string? shown = (captureHumanTaskContent && receipt.hasKey("taskInput"))
            ? boundedJson(receipt["taskInput"]) : ();
        lock {
            self.taskName = (name is string) ? name : ();
            self.parentWorkflowId = (parent is string) ? parent : ();
            self.assignedRoles = allowed;
            self.taskInputJson = shown;
        }
        if name is string {
            self.baseSpan.addTag(TASK_NAME, name);
        }
        if parent is string {
            // The run that owns the task, so the decision joins that run's trace rather than standing alone.
            self.baseSpan.addTag(INSTANCE_ID, parent);
        }
        if root is string && root != parent {
            // The top of the tree: a task under a child workflow joins the one trace the whole tree shares.
            self.baseSpan.addTag(ROOT_INSTANCE_ID, root);
        }
        if shown is string {
            self.baseSpan.addTag(TASK_INPUT, shown);
        }
    }

    # Closes the span, writes the decision's audit entry, and counts the decision.
    #
    # + err - The error the runtime refused the decision with, if it did
    public isolated function close(error? err = ()) {
        if err is error {
            // A refusal carries the owning run when the runtime got far enough to read the task's memo,
            // so a denied decision still joins that run's trace instead of standing in one of its own.
            var parent = err.detail()["parentWorkflowId"];
            if parent is string {
                lock {
                    self.parentWorkflowId = parent;
                }
                self.baseSpan.addTag(INSTANCE_ID, parent);
            }
            var root = err.detail()["rootWorkflowId"];
            if root is string && root != parent {
                self.baseSpan.addTag(ROOT_INSTANCE_ID, root);
            }
        }
        self.baseSpan.close(err);
        self.audit(err);
    }

    isolated function audit(error? err) {
        string? userId;
        string[] & readonly userRoles;
        IdentitySource identitySource;
        string? contentJson;
        string? taskInputJson;
        string? taskName;
        string? parentWorkflowId;
        string[] & readonly assignedRoles;
        lock {
            userId = self.userId;
            userRoles = self.userRoles;
            identitySource = self.identitySource;
            contentJson = self.contentJson;
            taskInputJson = self.taskInputJson;
            taskName = self.taskName;
            parentWorkflowId = self.parentWorkflowId;
            assignedRoles = self.assignedRoles;
        }
        string outcome = (err is ()) ? DECISION_ACCEPTED : DECISION_DENIED;
        recordTaskDecisionMetric(self.kind, taskName ?: UNKNOWN_TASK_NAME, self.action, err is (),
                (err is ()) ? "" : errorTypeName(err));
        DecisionAudit entry = {
            kind: self.kind,
            taskId: self.taskId,
            taskName,
            parentWorkflowId,
            action: self.action,
            outcome,
            userId,
            userRoles,
            identitySource,
            assignedRoles,
            decidedAt: nowText(),
            taskInput: taskInputJson,
            content: contentJson
        };
        if metricSamplesPublished {
            writeOrRetry(writeDecisionSample, DECISION_SAMPLE, entry, err);
        }
        writeOrRetry(writeDecisionAudit, DECISION_AUDIT_ENTRY, entry, err);
    }
}

// The fields of one decision's audit entry, shared by the entry and its metric sample.
type DecisionAudit readonly & record {|
    TaskKind kind;
    string taskId;
    string? taskName;
    string? parentWorkflowId;
    TaskAction action;
    string outcome;
    string? userId;
    string[] userRoles;
    IdentitySource identitySource;
    string[] assignedRoles;
    string decidedAt;
    string? taskInput;
    string? content;
|};

// What a lost write was, in the fallback line: the audit entry and the metric sample are written separately.
const DECISION_AUDIT_ENTRY = "decision audit entry";
const DECISION_SAMPLE = "decision metric sample";

// The decision already stands, so a log line that panics must not fail it. The runtime can refuse the first
// concurrent key-value log lines of a process (ballerina-lang#44895); a second attempt then succeeds.
isolated function writeOrRetry(isolated function (DecisionAudit, error?) write, string what, DecisionAudit entry,
        error? err) {
    error? failure = trap write(entry, err);
    if failure is error {
        failure = trap write(entry, err);
    }
    if failure is error {
        // No key-values: those are what the runtime refuses. The lost line stays visible by its task id.
        failure = trap log:printError(string `${what} not written for task '${entry.taskId}' ` +
                string `(action ${entry.action}, outcome ${entry.outcome}): ${failure.message()}`);
    }
}

// The decision's sample for log-based metrics: what was decided and on which task — never who, and never the
// content. Those stay on the audit entry.
isolated function writeDecisionSample(DecisionAudit entry, error? err) {
    log:printInfo("", logger = "workflow-metrics", sample = "task.decided", task_kind = entry.kind,
            task_name = entry.taskName ?: UNKNOWN_TASK_NAME, action = entry.action,
            outcome = (err is ()) ? "success" : "failure");
}

isolated function writeDecisionAudit(DecisionAudit entry, error? err) {
    string subject = entry.kind == HUMAN_TASK ? "human task" : entry.kind == TASK ? "task" : "review activity";
    if err is () {
        log:printInfo(string `${subject} decision ${entry.outcome}`, taskKind = entry.kind, taskId = entry.taskId,
                taskName = entry.taskName, parentWorkflowId = entry.parentWorkflowId, action = entry.action,
                outcome = entry.outcome, userId = entry.userId, userRoles = entry.userRoles,
                identitySource = entry.identitySource, assignedRoles = entry.assignedRoles,
                decidedAt = entry.decidedAt, taskInput = entry.taskInput, content = entry.content);
    } else {
        log:printWarn(string `${subject} decision ${entry.outcome}`, 'error = err, taskKind = entry.kind,
                taskId = entry.taskId, taskName = entry.taskName, parentWorkflowId = entry.parentWorkflowId,
                action = entry.action, outcome = entry.outcome, userId = entry.userId, userRoles = entry.userRoles,
                identitySource = entry.identitySource, assignedRoles = entry.assignedRoles,
                decidedAt = entry.decidedAt, taskInput = entry.taskInput, content = entry.content);
    }
}

# A value as JSON, cut at `MAX_CONTENT_CHARS` so one oversized payload cannot flood a span or a line.
isolated function boundedJson(anydata value) returns string {
    string text = value.toJsonString();
    return text.length() > MAX_CONTENT_CHARS ? text.substring(0, MAX_CONTENT_CHARS) + "…" : text;
}

# Represents a tracing span for starting a durable agent instance.
public isolated distinct class StartAgentSpan {
    *WorkflowSpan;
    private final BaseSpanImp baseSpan;

    isolated function init(string agentName) {
        self.baseSpan = new (string `${START_AGENT} ${agentName}`);
        self.baseSpan.addTag(OPERATION_NAME, START_AGENT);
        self.baseSpan.addTag(AGENT_NAME, agentName);
    }

    # Records the instance ID assigned to the started agent.
    #
    # + instanceId - The agent instance identifier
    public isolated function addInstanceId(string instanceId) {
        self.baseSpan.addTag(INSTANCE_ID, instanceId);
        // An agent instance is one conversation.
        self.baseSpan.addTag(CONVERSATION_ID, instanceId);
    }

    # Closes the span and records its final status.
    #
    # + err - Optional error that indicates if the operation failed
    public isolated function close(error? err = ()) {
        self.baseSpan.close(err);
    }
}

# Represents a tracing span for sending an event to a running durable agent.
public isolated distinct class SendAgentEventSpan {
    *WorkflowSpan;
    private final BaseSpanImp baseSpan;

    isolated function init(string agentName, string instanceId, string eventName) {
        self.baseSpan = new (string `${SEND_AGENT_EVENT} ${eventName}`);
        self.baseSpan.addTag(OPERATION_NAME, SEND_AGENT_EVENT);
        self.baseSpan.addTag(AGENT_NAME, agentName);
        self.baseSpan.addTag(INSTANCE_ID, instanceId);
        self.baseSpan.addTag(CONVERSATION_ID, instanceId);
        self.baseSpan.addTag(EVENT_NAME, eventName);
    }

    # Closes the span and records its final status.
    #
    # + err - Optional error that indicates if the operation failed
    public isolated function close(error? err = ()) {
        self.baseSpan.close(err);
    }
}

# Creates the span for starting a workflow instance.
# + return - The span
public isolated function createStartWorkflowSpan(string workflowType) returns StartWorkflowSpan {
    return new (workflowType);
}

# Creates the span for sending data to a workflow instance.
# + return - The span
public isolated function createSendDataSpan(string instanceId, string dataName) returns SendDataSpan {
    return new (instanceId, dataName);
}

# Creates the span for waiting on a workflow instance's result.
# + return - The span
public isolated function createGetWorkflowResultSpan(string instanceId) returns GetWorkflowResultSpan {
    return new (instanceId);
}

# Creates the span for a person's decision on a human task.
# + action - `complete` to submit a result, `fail` to reject the task
# + return - The span
public isolated function createHumanTaskDecisionSpan(string taskWorkflowId, "complete"|"fail" action)
        returns TaskDecisionSpan {
    return new (HUMAN_TASK, taskWorkflowId, action);
}

# Creates the span for an administrator's act on a live task or review.
# + action - `reassign` or `extendDeadline`
# + return - The span
public isolated function createTaskAdministrationSpan(string taskWorkflowId, AdministrationAction action)
        returns TaskDecisionSpan {
    return new (TASK, taskWorkflowId, action);
}

# Creates the span for a person's decision on a review activity.
# + action - `proceed`, `proceed-with-input` or `reject`
# + return - The span
public isolated function createReviewActivityDecisionSpan(string taskWorkflowId,
        "proceed"|"proceed-with-input"|"reject" action) returns TaskDecisionSpan {
    return new (REVIEW_ACTIVITY, taskWorkflowId, action);
}

# Creates the span for starting a durable agent instance.
# + return - The span
public isolated function createStartAgentSpan(string agentName) returns StartAgentSpan {
    return new (agentName);
}

# Creates the span for sending an event to a durable agent instance.
# + return - The span
public isolated function createSendAgentEventSpan(string agentName, string instanceId,
        string eventName) returns SendAgentEventSpan {
    return new (agentName, instanceId, eventName);
}

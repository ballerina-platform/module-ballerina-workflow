// Copyright (c) 2026, Choreo Labs LLC. (https://choreolabs.com).
//
// Choreo Labs licenses this file to you under the Apache License,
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

import ballerina/workflow;
import valid_wait_multiple.approvals;

type Input record {|
    string id;
|};

type Result record {|
    string status;
|};

type ApprovalDecision record {|
    boolean approved;
|};

@workflow:Activity
function prepareDraft(string id) returns string|error {
    return "draft " + id;
}

// A multiple wait on the events record.
@workflow:Workflow
function waitMultiple(
    workflow:Context ctx,
    Input input,
    record {|
        future<ApprovalDecision> ops;
        future<ApprovalDecision> compliance;
    |} events
) returns Result|error {
    record {|ApprovalDecision|error ops; ApprovalDecision|error compliance;|} decisions =
        wait {ops: events.ops, compliance: events.compliance};
    ApprovalDecision ops = check decisions.ops;
    ApprovalDecision compliance = check decisions.compliance;
    if ops.approved && compliance.approved {
        return {status: "APPROVED"};
    }
    return {status: "REJECTED"};
}

// A multiple wait in a loop, with error fields, next to an alternate wait and ctx->await.
@workflow:Workflow
function waitMultipleInALoop(
    workflow:Context ctx,
    Input input,
    record {|
        future<ApprovalDecision> ops;
        future<ApprovalDecision> compliance;
        future<string> note;
        future<string> override;
    |} events
) returns Result|error {
    while true {
        string _ = check ctx->callActivity(prepareDraft, {id: input.id});
        record {|ApprovalDecision|error ops; ApprovalDecision|error compliance;|} decisions =
            wait {ops: events.ops, compliance: events.compliance};
        ApprovalDecision ops = check decisions.ops;
        ApprovalDecision compliance = check decisions.compliance;
        if ops.approved && compliance.approved {
            break;
        }
        string _ = check wait events.note | events.override;
        [string, string] _ = check ctx->await([events.note, events.override]);
        // The compiler widens a multiple wait's futures to T|error, so a later single wait on one needs check
        ApprovalDecision _ = check wait events.ops;
    }
    return {status: "APPROVED"};
}

// A multiple wait on a bracketed event and on an event with a quoted name.
@workflow:Workflow
function waitMultipleBracketedAndQuoted(
    workflow:Context ctx,
    Input input,
    record {|
        future<string> 'type;
        future<string> reviewer;
    |} events
) returns string|error {
    record {|string|error kind; string|error reviewer;|} both = wait {kind: events.'type, reviewer: (events.reviewer)};
    return check both.kind + check both.reviewer;
}

type ApprovalEvents record {|
    future<ApprovalDecision> ops;
    future<ApprovalDecision> compliance;
|};

// The multiple wait widens ApprovalEvents' own fields, so the workflows below that share the type see it too.
@workflow:Workflow
function waitBothShared(workflow:Context ctx, Input input, ApprovalEvents events) returns Result|error {
    record {|ApprovalDecision|error ops; ApprovalDecision|error compliance;|} decisions =
        wait {ops: events.ops, compliance: events.compliance};
    boolean approved = (check decisions.ops).approved && (check decisions.compliance).approved;
    return {status: approved ? "APPROVED" : "REJECTED"};
}

@workflow:Workflow
function waitEitherShared(workflow:Context ctx, Input input, ApprovalEvents events) returns Result|error {
    ApprovalDecision decision = check wait events.ops | events.compliance;
    return {status: decision.approved ? "APPROVED" : "REJECTED"};
}

function bothApproved(ApprovalEvents events) returns boolean|error {
    record {|ApprovalDecision|error ops; ApprovalDecision|error compliance;|} decisions =
        wait {ops: events.ops, compliance: events.compliance};
    return (check decisions.ops).approved && (check decisions.compliance).approved;
}

@workflow:Workflow
function waitThroughAHelper(workflow:Context ctx, Input input, ApprovalEvents events) returns Result|error {
    return {status: check bothApproved(events) ? "APPROVED" : "REJECTED"};
}

type DecisionFuture future<ApprovalDecision>;

// Local copies of the events' futures, beside an event typed through a future type definition.
@workflow:Workflow
function waitOnLocalCopies(
    workflow:Context ctx,
    Input input,
    record {|
        future<ApprovalDecision> ops;
        future<ApprovalDecision> compliance;
        DecisionFuture audit;
    |} events
) returns Result|error {
    var ops = events.ops;
    var compliance = events.compliance;
    record {|ApprovalDecision|error ops; ApprovalDecision|error compliance;|} decisions = wait {ops, compliance};
    boolean approved = (check decisions.ops).approved && (check decisions.compliance).approved;
    ApprovalDecision _ = check wait ops;
    return {status: approved ? "APPROVED" : "REJECTED"};
}

// A multiple wait on an events record from another module of the package.
@workflow:Workflow
function waitOnAnotherModulesEvents(workflow:Context ctx, Input input, approvals:ReviewEvents events)
        returns string|error {
    record {|string|error legal; string|error finance;|} both = wait {legal: events.legal, finance: events.finance};
    return check both.legal + check both.finance;
}

// sendData is checked against the declared type of an event a multiple wait uses.
function approveBoth(string workflowId) returns error? {
    check workflow:sendData(waitMultipleInALoop, workflowId, "ops", {approved: true});
    ApprovalDecision decision = {approved: true};
    check workflow:sendData(waitMultipleInALoop, workflowId, "compliance", decision);
}

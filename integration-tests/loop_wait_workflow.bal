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

// Waits in loops, built by the compiler plugin as a consumer project is: each wait takes the next delivery.

import ballerina/workflow;

@workflow:Activity
function loopDraftActivity(string id, int round) returns string|error {
    return string `${id} draft ${round}`;
}

// The reported shape: activities and waits in a while loop that goes back on redo.
@workflow:Workflow
function reworkLoopWorkflow(
    workflow:Context ctx,
    WaitPatternInput input,
    record {|
        future<string> review;
        future<boolean> redo;
    |} events
) returns string[]|error {
    string[] trail = [];
    int round = 0;
    while true {
        round += 1;
        string draft = check ctx->callActivity(loopDraftActivity, {"id": input.id, "round": round});
        string review = check wait events.review;
        trail.push(draft + ": " + review);
        boolean redo = check wait events.redo;
        if !redo {
            break;
        }
    }
    return trail;
}

// A multiple wait in a loop: both approvers decide again until both approve.
@workflow:Workflow
function allApproversLoopWorkflow(
    workflow:Context ctx,
    WaitPatternInput input,
    record {|
        future<WaitDecision> ops;
        future<WaitDecision> compliance;
    |} events
) returns string[]|error {
    string[] rounds = [];
    int round = 0;
    while true {
        round += 1;
        string _ = check ctx->callActivity(loopDraftActivity, {"id": input.id, "round": round});
        record {|WaitDecision|error ops; WaitDecision|error compliance;|} decisions =
            wait {ops: events.ops, compliance: events.compliance};
        WaitDecision ops = check decisions.ops;
        WaitDecision compliance = check decisions.compliance;
        rounds.push(string `${ops.approved}+${compliance.approved}`);
        if ops.approved && compliance.approved {
            break;
        }
    }
    return rounds;
}

// An alternate wait and ctx->await on the same events in one loop.
@workflow:Workflow
function mixedWaitLoopWorkflow(
    workflow:Context ctx,
    WaitPatternInput input,
    record {|
        future<string> a;
        future<string> b;
    |} events
) returns string[]|error {
    string[] trail = [];
    foreach int round in 1 ... 2 {
        string _ = check ctx->callActivity(loopDraftActivity, {"id": input.id, "round": round});
        string first = check wait events.a | events.b;
        [string, string] [a, b] = check ctx->await([events.a, events.b]);
        trail.push(string `${first} then ${a}+${b}`);
    }
    return trail;
}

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

import ballerina/lang.runtime;
import ballerina/test;
import ballerina/time;
import ballerina/workflow;

@test:Config {
    groups: ["integration", "loop-waits"]
}
function testReworkLoopWaitsForFreshDataOnEachRound() returns error? {
    string id = uniqueId("rework-loop");
    string workflowId = check workflow:run(reworkLoopWorkflow, {id});
    check workflow:sendData(reworkLoopWorkflow, workflowId, "review", "needs totals");
    check workflow:sendData(reworkLoopWorkflow, workflowId, "redo", true);
    check workflow:sendData(reworkLoopWorkflow, workflowId, "review", "approved");
    check workflow:sendData(reworkLoopWorkflow, workflowId, "redo", false);
    anydata result = check workflow:getWorkflowResult(workflowId, 30);
    test:assertEquals(result, [string `${id} draft 1: needs totals`, string `${id} draft 2: approved`]);
}

@test:Config {
    groups: ["integration", "loop-waits"]
}
function testMultipleWaitInALoopWaitsForBothApproversEachRound() returns error? {
    string id = uniqueId("all-approvers-loop");
    string workflowId = check workflow:run(allApproversLoopWorkflow, {id});
    check workflow:sendData(allApproversLoopWorkflow, workflowId, "ops", {approverId: "ops", approved: false});
    check workflow:sendData(allApproversLoopWorkflow, workflowId, "compliance",
            {approverId: "compliance", approved: true});
    // The second round's approvers answer three seconds apart; the wait holds without blocking the workflow thread
    check workflow:sendData(allApproversLoopWorkflow, workflowId, "ops", {approverId: "ops", approved: true});
    decimal started = time:monotonicNow();
    runtime:sleep(3);
    check workflow:sendData(allApproversLoopWorkflow, workflowId, "compliance",
            {approverId: "compliance", approved: true});
    anydata result = check workflow:getWorkflowResult(workflowId, 30);
    test:assertEquals(result, ["false+true", "true+true"]);
    decimal elapsed = time:monotonicNow() - started;
    test:assertTrue(elapsed < 10d, string `The wait finished ${elapsed} s after the first approver answered`);
}

@test:Config {
    groups: ["integration", "loop-waits"]
}
function testAlternateWaitAndAwaitInALoopShareTheQueuedData() returns error? {
    string id = uniqueId("mixed-wait-loop");
    string workflowId = check workflow:run(mixedWaitLoopWorkflow, {id});
    // Sent ahead: each wait takes the oldest delivery it can, and the rest stay queued for later waits
    foreach [string, string] [name, value] in [["a", "a1"], ["a", "a2"], ["b", "b1"], ["b", "b2"], ["a", "a3"],
            ["b", "b3"]] {
        check workflow:sendData(mixedWaitLoopWorkflow, workflowId, name, value);
    }
    anydata result = check workflow:getWorkflowResult(workflowId, 30);
    test:assertEquals(result, ["a1 then a2+b1", "b2 then a3+b3"]);
}

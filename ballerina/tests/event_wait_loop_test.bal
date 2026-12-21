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

import ballerina/io;
import ballerina/lang.runtime;
import ballerina/test;

// Each wait on an event takes the next delivery of that event, so a loop waits afresh on every pass
// (ballerina-library#10112).

isolated int loopDraftCalls = 0;
isolated int loopPublishCalls = 0;
isolated int loopTimeoutMarks = 0;
isolated int loopPassMarks = 0;

@Activity
isolated function loopPrepareDraft(int pass) returns string|error {
    lock {
        loopDraftCalls += 1;
    }
    return string `draft ${pass}`;
}

@Activity
isolated function loopPublishDraft(string draft) returns string|error {
    lock {
        loopPublishCalls += 1;
    }
    return "published " + draft;
}

@Activity
isolated function loopStageItem(string item) returns string|error {
    return "staged " + item;
}

@Activity
isolated function loopMarkTimeout(int pass) returns int|error {
    lock {
        loopTimeoutMarks += 1;
    }
    return pass;
}

@Activity
isolated function loopMarkPass(int pass) returns int|error {
    lock {
        loopPassMarks += 1;
    }
    return pass;
}

// The reported shape: activities and waits in a while loop that goes round again on redo.
@Workflow
function loopReworkWorkflow(Context ctx, string caseId,
        record {| future<string> review; future<boolean> redo; |} events) returns string[]|error {
    string _ = check ctx->callActivity(loopStageItem, {item: caseId});
    string[] reviews = [];
    int pass = 0;
    while true {
        pass += 1;
        string draft = check ctx->callActivity(loopPrepareDraft, {pass});
        string review = check wait events.review;
        reviews.push(review);
        string _ = check ctx->callActivity(loopPublishDraft, {draft});
        boolean redo = check wait events.redo;
        if !redo {
            break;
        }
    }
    return reviews;
}

// A fixed number of passes, so the one-shot behaviour before the fix still ends: the fixture's shape.
@Workflow
function loopFixedPassesWorkflow(Context ctx, int passes,
        record {| future<string> review; |} events) returns string[]|error {
    string[] reviews = [];
    foreach int pass in 1 ... passes {
        string _ = check ctx->callActivity(loopPrepareDraft, {pass});
        string review = check wait events.review;
        reviews.push(review);
    }
    return reviews;
}

@Workflow
function loopForeachApprovalWorkflow(Context ctx, string[] items,
        record {| future<string> approval; |} events) returns string[]|error {
    string[] decisions = [];
    foreach string item in items {
        string _ = check ctx->callActivity(loopStageItem, {item});
        string approval = check wait events.approval;
        decisions.push(item + ":" + approval);
    }
    return decisions;
}

// Two waits on the same event, one after the other, take two deliveries.
@Workflow
function loopSameEventTwiceWorkflow(Context ctx, string caseId,
        record {| future<string> note; |} events) returns string[]|error {
    string _ = check ctx->callActivity(loopStageItem, {item: caseId});
    string first = check wait events.note;
    string second = check wait events.note;
    return [first, second];
}

@Workflow
function loopAlternateWaitWorkflow(Context ctx, int passes,
        record {| future<string> left; future<string> right; |} events) returns string[]|error {
    string[] picks = [];
    foreach int pass in 1 ... passes {
        string _ = check ctx->callActivity(loopStageItem, {item: string `pass ${pass}`});
        string pick = check wait events.left | events.right;
        picks.push(pick);
    }
    return picks;
}

// Review rounds: rework goes round the loop again, approve ends it.
@Workflow
function loopReviewRoundsWorkflow(Context ctx, string caseId,
        record {| future<string> approve; future<string> rework; |} events) returns string[]|error {
    string _ = check ctx->callActivity(loopStageItem, {item: caseId});
    string[] trail = [];
    int round = 0;
    while true {
        round += 1;
        string draft = check ctx->callActivity(loopPrepareDraft, {pass: round});
        string outcome = check wait events.approve | events.rework;
        trail.push(draft + " -> " + outcome);
        if outcome.startsWith("approve") {
            break;
        }
    }
    return trail;
}

@Workflow
function loopMultipleWaitWorkflow(Context ctx, int passes,
        record {| future<string> a; future<string> b; |} events) returns string[]|error {
    string[] pairs = [];
    foreach int pass in 1 ... passes {
        string _ = check ctx->callActivity(loopStageItem, {item: string `pass ${pass}`});
        record {| string|error a; string|error b; |} both = wait {a: events.a, b: events.b};
        pairs.push(check both.a + "+" + check both.b);
    }
    return pairs;
}

@Workflow
function loopAwaitWorkflow(Context ctx, int passes,
        record {| future<string> a; future<string> b; |} events) returns string[]|error {
    string[] pairs = [];
    foreach int _ in 1 ... passes {
        [string, string] [a, b] = check ctx->await([events.a, events.b]);
        pairs.push(a + "+" + b);
    }
    return pairs;
}

// A bounded wait that times out takes nothing: the delivery that did arrive is there for the next pass.
@Workflow
function loopAwaitTimeoutWorkflow(Context ctx, int passes,
        record {| future<string> a; future<string> b; future<string> go; |} events) returns string[]|error {
    string[] outcomes = [];
    foreach int pass in 1 ... passes {
        [string, string]|error got = ctx->await([events.a, events.b], timeout = {seconds: 2});
        if got is error {
            outcomes.push("timeout");
            int _ = check ctx->callActivity(loopMarkTimeout, {pass});
            string _ = check wait events.go;
            continue;
        }
        outcomes.push(got[0] + "+" + got[1]);
    }
    return outcomes;
}

// An alternate wait holds for its own events, whatever else of the run has arrived.
@Workflow
function loopMixedWaitWorkflow(Context ctx, string caseId,
        record {| future<string> a; future<string> b; future<string> c; |} events) returns string[]|error {
    string _ = check ctx->callActivity(loopStageItem, {item: caseId});
    string first = check wait events.a | events.b;
    string third = check wait events.c;
    string second = check wait events.a | events.b;
    return [first, third, second];
}

// A while loop inside a foreach: each batch reads items until its end marker.
@Workflow
function loopNestedWorkflow(Context ctx, int batches,
        record {| future<string> item; |} events) returns string[]|error {
    string[] staged = [];
    foreach int batch in 1 ... batches {
        while true {
            string item = check wait events.item;
            if item == "end" {
                break;
            }
            string _ = check ctx->callActivity(loopStageItem, {item});
            staged.push(string `${batch}:${item}`);
        }
    }
    return staged;
}

// One multiple wait whose events arrive at different times.
@Workflow
function loopStaggeredMultipleWaitWorkflow(Context ctx, string caseId,
        record {| future<string> a; future<string> b; |} events) returns string|error {
    string _ = check ctx->callActivity(loopStageItem, {item: caseId});
    record {| string|error a; string|error b; |} both = wait {a: events.a, b: events.b};
    return check both.a + "+" + check both.b;
}

// Waits that keep error deliveries as values, so a test can see which delivery each wait took.
@Workflow
function loopMultipleWaitErrorsWorkflow(Context ctx, int passes,
        record {| future<string> a; future<string> b; |} events) returns string[]|error {
    string[] pairs = [];
    foreach int pass in 1 ... passes {
        string _ = check ctx->callActivity(loopStageItem, {item: string `pass ${pass}`});
        record {| string|error a; string|error b; |} both = wait {a: events.a, b: events.b};
        pairs.push(describeDelivery(both.a) + "+" + describeDelivery(both.b));
    }
    return pairs;
}

@Workflow
function loopAlternateErrorsWorkflow(Context ctx, int passes,
        record {| future<string> left; future<string> right; |} events) returns string[]|error {
    string[] picks = [];
    foreach int pass in 1 ... passes {
        string _ = check ctx->callActivity(loopStageItem, {item: string `pass ${pass}`});
        string|error pick = wait events.left | events.right;
        picks.push(describeDelivery(pick));
    }
    return picks;
}

// An alternate wait and a multiple wait on the same events in one pass: both take from one queue per event.
@Workflow
function loopAlternateThenMultipleWorkflow(Context ctx, int passes,
        record {| future<string> a; future<string> b; |} events) returns string[]|error {
    string[] passesTaken = [];
    foreach int pass in 1 ... passes {
        string _ = check ctx->callActivity(loopStageItem, {item: string `pass ${pass}`});
        string first = check wait events.a | events.b;
        record {| string|error a; string|error b; |} both = wait {a: events.a, b: events.b};
        passesTaken.push(first + " then " + check both.a + "+" + check both.b);
    }
    return passesTaken;
}

@Workflow
function loopThreeWayMultipleWaitWorkflow(Context ctx, int passes,
        record {| future<string> a; future<string> b; future<string> c; |} events) returns string[]|error {
    string[] triples = [];
    foreach int pass in 1 ... passes {
        string _ = check ctx->callActivity(loopStageItem, {item: string `pass ${pass}`});
        record {| string|error a; string|error b; string|error c; |} all =
            wait {a: events.a, b: events.b, c: events.c};
        triples.push(check all.a + "+" + check all.b + "+" + check all.c);
    }
    return triples;
}

@Workflow
function loopThreeWayAlternateWorkflow(Context ctx, int passes,
        record {| future<string> a; future<string> b; future<string> c; |} events) returns string[]|error {
    string[] picks = [];
    foreach int pass in 1 ... passes {
        string _ = check ctx->callActivity(loopStageItem, {item: string `pass ${pass}`});
        string pick = check wait events.a | events.b | events.c;
        picks.push(pick);
    }
    return picks;
}

// A partial ctx->await (minCount 1) each time go arrives: it takes every delivery that is there by then.
@Workflow
function loopPartialAwaitWorkflow(Context ctx, int passes,
        record {| future<string> a; future<string> b; future<string> go; |} events) returns string[]|error {
    string[] got = [];
    foreach int pass in 1 ... passes {
        string _ = check wait events.go;
        [string?, string?] [a, b] = check ctx->await([events.a, events.b], 1);
        got.push(string `${a ?: "-"}+${b ?: "-"}`);
        int _ = check ctx->callActivity(loopMarkPass, {pass});
    }
    return got;
}

// An alternate wait, then a ctx->await on the same events: the await needs a delivery of each after it.
@Workflow
function loopAlternateThenAwaitWorkflow(Context ctx, int passes,
        record {| future<string> a; future<string> b; |} events) returns string[]|error {
    string[] passesTaken = [];
    foreach int pass in 1 ... passes {
        string _ = check ctx->callActivity(loopStageItem, {item: string `pass ${pass}`});
        string first = check wait events.a | events.b;
        [string, string] [a, b] = check ctx->await([events.a, events.b]);
        passesTaken.push(string `${first} then ${a}+${b}`);
    }
    return passesTaken;
}

// One event listed twice in a ctx->await is one future: it takes one delivery.
@Workflow
function loopAwaitSameEventTwiceWorkflow(Context ctx, string caseId,
        record {| future<string> a; |} events) returns string[]|error {
    string _ = check ctx->callActivity(loopStageItem, {item: caseId});
    [string, string] [first, again] = check ctx->await([events.a, events.a]);
    string next = check wait events.a;
    return [first, again, next];
}

// One event in two fields of a multiple wait.
@Workflow
function loopMultipleWaitSameEventTwiceWorkflow(Context ctx, string caseId,
        record {| future<string> a; |} events) returns string[]|error {
    string _ = check ctx->callActivity(loopStageItem, {item: caseId});
    record {| string|error x; string|error y; |} both = wait {x: events.a, y: events.a};
    string next = check wait events.a;
    return [check both.x, check both.y, next];
}

isolated function describeDelivery(string|error delivery) returns string =>
    delivery is error ? "error " + delivery.message() : delivery;

const LEGACY_ONE_SHOT_HISTORY = "tests/resources/legacy-one-shot-event-wait.history.json";

@test:BeforeSuite
function setupEventWaitLoopTests() returns error? {
    map<function> activities = {
        "loopPrepareDraft": loopPrepareDraft,
        "loopPublishDraft": loopPublishDraft,
        "loopStageItem": loopStageItem,
        "loopMarkTimeout": loopMarkTimeout,
        "loopMarkPass": loopMarkPass
    };
    _ = check registerWorkflowForTest(loopReworkWorkflow, "loopReworkWorkflow", activities);
    _ = check registerWorkflowForTest(loopFixedPassesWorkflow, "loopFixedPassesWorkflow", activities);
    _ = check registerWorkflowForTest(loopForeachApprovalWorkflow, "loopForeachApprovalWorkflow", activities);
    _ = check registerWorkflowForTest(loopSameEventTwiceWorkflow, "loopSameEventTwiceWorkflow", activities);
    _ = check registerWorkflowForTest(loopAlternateWaitWorkflow, "loopAlternateWaitWorkflow", activities);
    _ = check registerWorkflowForTest(loopReviewRoundsWorkflow, "loopReviewRoundsWorkflow", activities);
    _ = check registerWorkflowForTest(loopMultipleWaitWorkflow, "loopMultipleWaitWorkflow", activities);
    _ = check registerWorkflowForTest(loopAwaitWorkflow, "loopAwaitWorkflow", activities);
    _ = check registerWorkflowForTest(loopAwaitTimeoutWorkflow, "loopAwaitTimeoutWorkflow", activities);
    _ = check registerWorkflowForTest(loopMixedWaitWorkflow, "loopMixedWaitWorkflow", activities);
    _ = check registerWorkflowForTest(loopNestedWorkflow, "loopNestedWorkflow", activities);
    _ = check registerWorkflowForTest(loopStaggeredMultipleWaitWorkflow, "loopStaggeredMultipleWaitWorkflow",
            activities);
    _ = check registerWorkflowForTest(loopMultipleWaitErrorsWorkflow, "loopMultipleWaitErrorsWorkflow", activities);
    _ = check registerWorkflowForTest(loopAlternateErrorsWorkflow, "loopAlternateErrorsWorkflow", activities);
    _ = check registerWorkflowForTest(loopAlternateThenMultipleWorkflow, "loopAlternateThenMultipleWorkflow",
            activities);
    _ = check registerWorkflowForTest(loopThreeWayMultipleWaitWorkflow, "loopThreeWayMultipleWaitWorkflow",
            activities);
    _ = check registerWorkflowForTest(loopThreeWayAlternateWorkflow, "loopThreeWayAlternateWorkflow", activities);
    _ = check registerWorkflowForTest(loopPartialAwaitWorkflow, "loopPartialAwaitWorkflow", activities);
    _ = check registerWorkflowForTest(loopAlternateThenAwaitWorkflow, "loopAlternateThenAwaitWorkflow", activities);
    _ = check registerWorkflowForTest(loopAwaitSameEventTwiceWorkflow, "loopAwaitSameEventTwiceWorkflow",
            activities);
    _ = check registerWorkflowForTest(loopMultipleWaitSameEventTwiceWorkflow,
            "loopMultipleWaitSameEventTwiceWorkflow", activities);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testWhileLoopWaitsForFreshEventsOnEachPass() returns error? {
    int draftsBefore = draftCount();
    int publishedBefore = publishCount();
    string id = check run(loopReworkWorkflow, "CASE-LOOP-1");
    check sendData(loopReworkWorkflow, id, "review", "needs work");
    check sendData(loopReworkWorkflow, id, "redo", true);

    // Pass 2 has prepared its draft and must now hold on the review wait.
    check waitForCount(draftCount, draftsBefore + 2);
    runtime:sleep(1);
    test:assertEquals(draftCount() - draftsBefore, 2, "Pass 2 waits for a new review before going round again");
    test:assertEquals(publishCount() - publishedBefore, 1, "Pass 2 does not publish before its review arrives");
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "The run is parked on the review wait");
    // A worker restarting now replays the history so far and must park at the same wait.
    check replayHistoryJson(check exportHistoryJson(id));

    check sendData(loopReworkWorkflow, id, "review", "looks good");
    check sendData(loopReworkWorkflow, id, "redo", false);
    string[] reviews = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(reviews, ["needs work", "looks good"]);
    test:assertEquals(draftCount() - draftsBefore, 2);
    test:assertEquals(publishCount() - publishedBefore, 2);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testDeliveriesSentAheadAreTakenInOrder() returns error? {
    string id = check run(loopFixedPassesWorkflow, 3);
    check sendData(loopFixedPassesWorkflow, id, "review", "r1");
    check sendData(loopFixedPassesWorkflow, id, "review", "r2");
    check sendData(loopFixedPassesWorkflow, id, "review", "r3");
    string[] reviews = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(reviews, ["r1", "r2", "r3"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testForeachLoopWaitsOncePerItem() returns error? {
    string id = check run(loopForeachApprovalWorkflow, ["laptop", "monitor", "dock"]);
    check sendData(loopForeachApprovalWorkflow, id, "approval", "yes");
    check sendData(loopForeachApprovalWorkflow, id, "approval", "no");
    runtime:sleep(1);
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "The third item waits for its own approval");
    check sendData(loopForeachApprovalWorkflow, id, "approval", "yes");
    string[] decisions = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(decisions, ["laptop:yes", "monitor:no", "dock:yes"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testTwoWaitsOnOneEventTakeTwoDeliveries() returns error? {
    string id = check run(loopSameEventTwiceWorkflow, "CASE-LOOP-2");
    check sendData(loopSameEventTwiceWorkflow, id, "note", "first");
    runtime:sleep(1);
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "The second wait does not reuse the first delivery");
    check sendData(loopSameEventTwiceWorkflow, id, "note", "second");
    string[] notes = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(notes, ["first", "second"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testAlternateWaitInALoopTakesOneDeliveryPerPass() returns error? {
    string id = check run(loopAlternateWaitWorkflow, 4);
    check sendData(loopAlternateWaitWorkflow, id, "right", "R1");
    check sendData(loopAlternateWaitWorkflow, id, "left", "L1");
    // Whatever is queued when a pass starts, it takes the earliest delivery; the other side keeps its own.
    check sendData(loopAlternateWaitWorkflow, id, "left", "L2");
    check sendData(loopAlternateWaitWorkflow, id, "right", "R2");
    string[] picks = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(picks, ["R1", "L1", "L2", "R2"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testAlternateWaitLosingSideKeepsItsDelivery() returns error? {
    string id = check run(loopAlternateWaitWorkflow, 2);
    check sendData(loopAlternateWaitWorkflow, id, "left", "L1");
    check sendData(loopAlternateWaitWorkflow, id, "right", "R1");
    string[] picks = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(picks, ["L1", "R1"], "The losing side is still there for the next pass");
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testAlternateWaitSkipsAnErrorDelivery() returns error? {
    string id = check run(loopAlternateWaitWorkflow, 2);
    // A serialized error converts to an error value, which an alternate wait skips for the other side
    check sendData(loopAlternateWaitWorkflow, id, "left", {"__error__": true, "message": "rejected"});
    runtime:sleep(1);
    check sendData(loopAlternateWaitWorkflow, id, "right", "R1");
    check sendData(loopAlternateWaitWorkflow, id, "left", "L2");
    string[] picks = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(picks, ["R1", "L2"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testAlternateWaitReturnsAnErrorWhenEverySideFails() returns error? {
    string id = check run(loopAlternateErrorsWorkflow, 2);
    check sendData(loopAlternateErrorsWorkflow, id, "left", {"__error__": true, "message": "left rejected"});
    check sendData(loopAlternateErrorsWorkflow, id, "right", {"__error__": true, "message": "right rejected"});
    // Both errors are taken by the first pass, so the second pass gets the value sent after them
    check sendData(loopAlternateErrorsWorkflow, id, "left", "L2");
    string[] picks = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(picks.length(), 2);
    test:assertTrue(picks[0].startsWith("error "), "Every side failed, so the wait returns an error: " + picks[0]);
    test:assertEquals(picks[1], "L2");
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testMultipleWaitInALoopKeepsAnErrorDelivery() returns error? {
    string id = check run(loopMultipleWaitErrorsWorkflow, 2);
    check sendData(loopMultipleWaitErrorsWorkflow, id, "a", {"__error__": true, "message": "a rejected"});
    check sendData(loopMultipleWaitErrorsWorkflow, id, "b", "B1");
    check sendData(loopMultipleWaitErrorsWorkflow, id, "a", "A2");
    check sendData(loopMultipleWaitErrorsWorkflow, id, "b", "B2");
    string[] pairs = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(pairs, ["error a rejected+B1", "A2+B2"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testReviewRoundsRepeatTheActivityUntilApproved() returns error? {
    int draftsBefore = draftCount();
    string id = check run(loopReviewRoundsWorkflow, "CASE-LOOP-3");
    check sendData(loopReviewRoundsWorkflow, id, "rework", "rework: totals");
    check sendData(loopReviewRoundsWorkflow, id, "rework", "rework: dates");
    check waitForCount(draftCount, draftsBefore + 3);
    runtime:sleep(1);
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "Round 3 waits for a decision");
    check sendData(loopReviewRoundsWorkflow, id, "approve", "approve: ok");
    string[] trail = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(trail, ["draft 1 -> rework: totals", "draft 2 -> rework: dates", "draft 3 -> approve: ok"]);
    test:assertEquals(draftCount() - draftsBefore, 3, "The activity runs once per round");
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testMultipleWaitInALoopPairsDeliveriesInOrder() returns error? {
    string id = check run(loopMultipleWaitWorkflow, 2);
    check sendData(loopMultipleWaitWorkflow, id, "a", "a1");
    check sendData(loopMultipleWaitWorkflow, id, "a", "a2");
    runtime:sleep(1);
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "The multiple wait holds until b arrives");
    check sendData(loopMultipleWaitWorkflow, id, "b", "b1");
    check sendData(loopMultipleWaitWorkflow, id, "b", "b2");
    string[] pairs = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(pairs, ["a1+b1", "a2+b2"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testAwaitInALoopPairsDeliveriesInOrder() returns error? {
    string id = check run(loopAwaitWorkflow, 2);
    check sendData(loopAwaitWorkflow, id, "b", "b1");
    check sendData(loopAwaitWorkflow, id, "a", "a1");
    check sendData(loopAwaitWorkflow, id, "a", "a2");
    runtime:sleep(1);
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "Pass 2 waits for a second b");
    check sendData(loopAwaitWorkflow, id, "b", "b2");
    string[] pairs = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(pairs, ["a1+b1", "a2+b2"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testTimedOutAwaitLeavesItsDeliveryForTheNextPass() returns error? {
    int marksBefore = timeoutMarkCount();
    string id = check run(loopAwaitTimeoutWorkflow, 2);
    check sendData(loopAwaitTimeoutWorkflow, id, "a", "a1");
    check waitForCount(timeoutMarkCount, marksBefore + 1);
    check sendData(loopAwaitTimeoutWorkflow, id, "b", "b1");
    check sendData(loopAwaitTimeoutWorkflow, id, "go", "go");
    string[] outcomes = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(outcomes, ["timeout", "a1+b1"], "The timed-out pass took nothing");
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testAlternateWaitHoldsWhileAnotherEventHasArrived() returns error? {
    string id = check run(loopMixedWaitWorkflow, "CASE-LOOP-4");
    check sendData(loopMixedWaitWorkflow, id, "c", "c1");
    runtime:sleep(1);
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "c does not satisfy a wait on a or b");
    check replayHistoryJson(check exportHistoryJson(id));
    check sendData(loopMixedWaitWorkflow, id, "b", "b1");
    check sendData(loopMixedWaitWorkflow, id, "a", "a1");
    string[] got = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(got, ["b1", "c1", "a1"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testNestedLoopsShareOneEventQueue() returns error? {
    string id = check run(loopNestedWorkflow, 2);
    foreach string item in ["x1", "x2", "end", "y1", "end"] {
        check sendData(loopNestedWorkflow, id, "item", item);
    }
    string[] staged = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(staged, ["1:x1", "1:x2", "2:y1"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testMultipleWaitHoldsUntilEveryEventArrives() returns error? {
    string id = check run(loopStaggeredMultipleWaitWorkflow, "CASE-LOOP-5");
    check sendData(loopStaggeredMultipleWaitWorkflow, id, "a", "a1");
    runtime:sleep(3);
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "The multiple wait holds until b arrives");
    check replayHistoryJson(check exportHistoryJson(id));
    check sendData(loopStaggeredMultipleWaitWorkflow, id, "b", "b1");
    string got = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(got, "a1+b1");
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testAlternateThenMultipleWaitTakeFromOneQueue() returns error? {
    string id = check run(loopAlternateThenMultipleWorkflow, 2);
    foreach [string, string] [event, value] in [["a", "a1"], ["a", "a2"], ["b", "b1"], ["b", "b2"], ["b", "b3"]] {
        check sendData(loopAlternateThenMultipleWorkflow, id, event, value);
    }
    // Pass 2's alternate wait takes b2, the earliest left; its multiple wait then holds for a third a.
    runtime:sleep(1);
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "Pass 2's multiple wait holds until a3 arrives");
    check replayHistoryJson(check exportHistoryJson(id));
    check sendData(loopAlternateThenMultipleWorkflow, id, "a", "a3");
    string[] got = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(got, ["a1 then a2+b1", "b2 then a3+b3"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testThreeWayMultipleWaitPairsUnevenArrivals() returns error? {
    string id = check run(loopThreeWayMultipleWaitWorkflow, 2);
    foreach [string, string] [event, value] in [["a", "a1"], ["a", "a2"], ["c", "c1"], ["b", "b1"], ["c", "c2"]] {
        check sendData(loopThreeWayMultipleWaitWorkflow, id, event, value);
    }
    runtime:sleep(1);
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "Pass 2 holds for a second b");
    check sendData(loopThreeWayMultipleWaitWorkflow, id, "b", "b2");
    string[] got = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(got, ["a1+b1+c1", "a2+b2+c2"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testThreeWayAlternateWaitTakesDeliveriesInArrivalOrder() returns error? {
    string id = check run(loopThreeWayAlternateWorkflow, 4);
    foreach [string, string] [event, value] in [["c", "c1"], ["a", "a1"], ["c", "c2"], ["b", "b1"]] {
        check sendData(loopThreeWayAlternateWorkflow, id, event, value);
    }
    string[] got = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(got, ["c1", "a1", "c2", "b1"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testPartialAwaitTakesEveryDeliveryThatIsThere() returns error? {
    int marksBefore = passMarkCount();
    string id = check run(loopPartialAwaitWorkflow, 3);
    // Pass 1 finds a and b both there and takes both; pass 2 finds only a, pass 3 only b.
    check sendData(loopPartialAwaitWorkflow, id, "a", "a1");
    check sendData(loopPartialAwaitWorkflow, id, "b", "b1");
    check sendData(loopPartialAwaitWorkflow, id, "go", "go");
    check waitForCount(passMarkCount, marksBefore + 1);
    check sendData(loopPartialAwaitWorkflow, id, "a", "a2");
    check sendData(loopPartialAwaitWorkflow, id, "go", "go");
    check waitForCount(passMarkCount, marksBefore + 2);
    check sendData(loopPartialAwaitWorkflow, id, "b", "b2");
    check sendData(loopPartialAwaitWorkflow, id, "go", "go");
    string[] got = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(got, ["a1+b1", "a2+-", "-+b2"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testAwaitAfterAnAlternateWaitNeedsADeliveryOfEach() returns error? {
    string id = check run(loopAlternateThenAwaitWorkflow, 1);
    check sendData(loopAlternateThenAwaitWorkflow, id, "b", "b1");
    check sendData(loopAlternateThenAwaitWorkflow, id, "a", "a1");
    runtime:sleep(1);
    InstanceStatus status = check getStatus(id);
    test:assertEquals(status, RUNNING, "The alternate wait took b1, so the await holds for a second b");
    check replayHistoryJson(check exportHistoryJson(id));
    check sendData(loopAlternateThenAwaitWorkflow, id, "b", "b2");
    string[] got = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(got, ["b1 then a1+b2"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testAwaitListingAnEventTwiceTakesOneDelivery() returns error? {
    string id = check run(loopAwaitSameEventTwiceWorkflow, "CASE-LOOP-6");
    check sendData(loopAwaitSameEventTwiceWorkflow, id, "a", "a1");
    check sendData(loopAwaitSameEventTwiceWorkflow, id, "a", "a2");
    string[] got = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(got, ["a1", "a1", "a2"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testMultipleWaitNamingAnEventTwiceTakesOneDelivery() returns error? {
    string id = check run(loopMultipleWaitSameEventTwiceWorkflow, "CASE-LOOP-7");
    check sendData(loopMultipleWaitSameEventTwiceWorkflow, id, "a", "a1");
    check sendData(loopMultipleWaitSameEventTwiceWorkflow, id, "a", "a2");
    string[] got = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(got, ["a1", "a1", "a2"]);
    check verifyLoopHistory(id);
}

@test:Config {groups: ["unit", "event-wait-loop"]}
function testAHistoryRecordedBeforeRepeatableWaitsReplays() returns error? {
    // Captured on 1.0.5, where pass 2 and 3 reused pass 1's review. The version gate keeps that on replay.
    check replayHistoryFile(LEGACY_ONE_SHOT_HISTORY);
    string history = check io:fileReadString(LEGACY_ONE_SHOT_HISTORY);
    test:assertFalse(history.includes(REPEATABLE_WAITS_MARKER), "The legacy run predates the version marker");
}

// "repeatable-event-waits" as the version marker's JSON-encoded change id appears in an exported history.
final string REPEATABLE_WAITS_MARKER = "\"repeatable-event-waits\"".toBytes().toBase64();

// The run took the versioned path, no workflow task failed (a deadlock or non-determinism shows as one), and the
// whole history replays.
function verifyLoopHistory(string id) returns error? {
    string history = check exportHistoryJson(id);
    test:assertTrue(history.includes(REPEATABLE_WAITS_MARKER), "The run records the repeatable waits version");
    test:assertFalse(history.includes("EVENT_TYPE_WORKFLOW_TASK_FAILED"), "No workflow task failed: " + id);
    check replayHistoryJson(history);
}

isolated function waitForCount(isolated function () returns int counter, int target) returns error? {
    foreach int attempt in 1 ... 100 {
        if counter() >= target {
            return;
        }
        runtime:sleep(0.1);
    }
    return error(string `Timed out waiting for the count to reach ${target}, at ${counter()}`);
}

isolated function draftCount() returns int {
    lock {
        return loopDraftCalls;
    }
}

isolated function publishCount() returns int {
    lock {
        return loopPublishCalls;
    }
}

isolated function timeoutMarkCount() returns int {
    lock {
        return loopTimeoutMarks;
    }
}

isolated function passMarkCount() returns int {
    lock {
        return loopPassMarks;
    }
}

// Copyright (c) 2026, Choreo Labs LLC. (https://choreolabs.com).
//
// Choreo Labs licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

import ballerina/test;

// An `on fail` handler is workflow code: it runs again on replay and must make the same decisions.

type SurveyReport record {|
    string reportId;
    decimal damageAmount;
|};

// Long enough that a slow runner still delivers the report of the in-time test before the deadline.
const decimal SURVEY_DEADLINE_SECONDS = 5;

isolated int escalateCalls = 0;
isolated int payCalls = 0;
isolated int compensateCalls = 0;

@Activity
isolated function escalateClaim(string claimId) returns string|error {
    lock {
        escalateCalls += 1;
    }
    return "escalated " + claimId;
}

@Activity
isolated function payClaim(string claimId, decimal amount) returns string|error {
    lock {
        payCalls += 1;
    }
    return string `paid ${claimId} ${amount}`;
}

@Activity
isolated function notifyClaimsTeam(string claimId) returns string|error {
    return "notified " + claimId;
}

@Activity
isolated function reserveFunds(string claimId) returns string|error {
    return error("no funds for " + claimId);
}

@Activity
isolated function releaseReservation(string claimId, string reason) returns string|error {
    lock {
        compensateCalls += 1;
    }
    return string `released ${claimId}: ${reason}`;
}

// A deadline on a data wait: when it passes, the handler escalates and the run stops.
@Workflow
function surveyDeadlineWorkflow(Context ctx, string claimId,
        record {| future<SurveyReport> surveyReport; |} events) returns string|error {
    SurveyReport report;
    do {
        [SurveyReport] [received] = check ctx->await([events.surveyReport], timeout = {seconds: SURVEY_DEADLINE_SECONDS});
        report = received;
    } on fail {
        string escalated = check ctx->callActivity(escalateClaim, {claimId});
        return escalated;
    }
    string paid = check ctx->callActivity(payClaim, {claimId, amount: report.damageAmount});
    return paid;
}

// Same definition with a different handler step; replaying the history above against it must diverge.
@Workflow
function surveyDeadlineChangedHandlerWorkflow(Context ctx, string claimId,
        record {| future<SurveyReport> surveyReport; |} events) returns string|error {
    SurveyReport report;
    do {
        [SurveyReport] [received] = check ctx->await([events.surveyReport], timeout = {seconds: SURVEY_DEADLINE_SECONDS});
        report = received;
    } on fail {
        string notified = check ctx->callActivity(notifyClaimsTeam, {claimId});
        return notified;
    }
    string paid = check ctx->callActivity(payClaim, {claimId, amount: report.damageAmount});
    return paid;
}

// A failed activity caught by `on fail`, which compensates and returns a value instead of failing the run.
@Workflow
function compensatingWorkflow(Context ctx, string claimId) returns string|error {
    do {
        string reserved = check ctx->callActivity(reserveFunds, {claimId});
        return reserved;
    } on fail error err {
        string released = check ctx->callActivity(releaseReservation, {claimId, reason: err.message()});
        return released;
    }
}

@test:BeforeSuite
function setupErrorHandlerReplayTests() returns error? {
    map<function> activities = {
        "escalateClaim": escalateClaim,
        "payClaim": payClaim,
        "notifyClaimsTeam": notifyClaimsTeam,
        "reserveFunds": reserveFunds,
        "releaseReservation": releaseReservation
    };
    _ = check registerWorkflowForTest(surveyDeadlineWorkflow, "surveyDeadlineWorkflow", activities);
    _ = check registerWorkflowForTest(surveyDeadlineChangedHandlerWorkflow, "surveyDeadlineChangedHandlerWorkflow",
            activities);
    _ = check registerWorkflowForTest(compensatingWorkflow, "compensatingWorkflow", activities);
}

@test:Config {groups: ["unit", "on-fail-replay"]}
function testDeadlineHandlerRunsOnceAndReplays() returns error? {
    int escalatedBefore = escalateCount();
    int paidBefore = payCount();
    string id = check run(surveyDeadlineWorkflow, "CLM-OF-001");
    string result = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(result, "escalated CLM-OF-001");
    test:assertEquals(escalateCount() - escalatedBefore, 1, "The handler's activity runs once");
    test:assertEquals(payCount() - paidBefore, 0, "The handler returns, so pay never runs");

    string history = check exportHistoryJson(id);
    int? timerFired = history.indexOf("EVENT_TYPE_TIMER_FIRED");
    int? activityScheduled = history.indexOf("EVENT_TYPE_ACTIVITY_TASK_SCHEDULED");
    if timerFired is () || activityScheduled is () {
        test:assertFail("The history records the deadline timer firing and the escalation");
    }
    test:assertTrue(timerFired < activityScheduled, "The deadline timer fires before the handler escalates");
    check replayHistoryJson(history);
    test:assertEquals(escalateCount() - escalatedBefore, 1, "Replay reuses the recorded result, it does not call again");
}

@test:Config {groups: ["unit", "on-fail-replay"]}
function testDataInTimeSkipsHandlerAndReplays() returns error? {
    int escalatedBefore = escalateCount();
    string id = check run(surveyDeadlineWorkflow, "CLM-OF-002");
    check sendData(surveyDeadlineWorkflow, id, "surveyReport", {reportId: "SR-1", damageAmount: 1200.5d});
    string result = check waitForResult(id, timeout = {seconds: 30});
    test:assertEquals(result, "paid CLM-OF-002 1200.5");
    test:assertEquals(escalateCount() - escalatedBefore, 0, "A report in time skips the handler");
    check replayHistoryJson(check exportHistoryJson(id));
}

@test:Config {groups: ["unit", "on-fail-replay"]}
function testChangedHandlerDoesNotReplayTheRecordedHistory() returns error? {
    string id = check run(surveyDeadlineWorkflow, "CLM-OF-003");
    string _ = check waitForResult(id, timeout = {seconds: 30});
    string history = check exportHistoryJson(id);
    string renamed = re `"workflow-surveyDeadlineWorkflow"`.replaceAll(history,
            "\"workflow-surveyDeadlineChangedHandlerWorkflow\"");
    test:assertNotEquals(renamed, history, "The history names the workflow type");
    error? replayed = replayHistoryJson(renamed);
    if replayed is () {
        test:assertFail("A handler that schedules a different activity must not replay the recorded history");
    }
    string message = replayed.message();
    test:assertTrue(message.includes("NonDeterministicException"), "Replay fails as non-deterministic: " + message);
    test:assertTrue(message.includes("EVENT_TYPE_ACTIVITY_TASK_SCHEDULED"), "The activity step diverges: " + message);
    test:assertTrue(message.includes("escalateClaim"), "The error names the recorded activity: " + message);
    test:assertTrue(message.includes("notifyClaimsTeam"), "The error names the changed activity: " + message);
}

@test:Config {groups: ["unit", "on-fail-replay"]}
function testCompensatingHandlerRunsOnceAndReplays() returns error? {
    int before = compensateCount();
    string id = check run(compensatingWorkflow, "CLM-OF-004");
    string result = check waitForResult(id, timeout = {seconds: 30});
    test:assertTrue(result.startsWith("released CLM-OF-004: "), "The handler compensates: " + result);
    test:assertTrue(result.includes("no funds for CLM-OF-004"), "The handler sees the activity's error: " + result);
    test:assertEquals(compensateCount() - before, 1, "The compensation runs once");
    check replayHistoryJson(check exportHistoryJson(id));
    test:assertEquals(compensateCount() - before, 1, "Replay does not compensate again");
}

isolated function escalateCount() returns int {
    lock {
        return escalateCalls;
    }
}

isolated function payCount() returns int {
    lock {
        return payCalls;
    }
}

isolated function compensateCount() returns int {
    lock {
        return compensateCalls;
    }
}

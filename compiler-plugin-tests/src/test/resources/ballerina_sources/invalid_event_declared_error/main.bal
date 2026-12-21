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

type Input record {|
    string id;
|};

type Verdict string|error;

// The multiple wait widens a and b to future<string|error>, which is accepted. note and verdict declare error
// themselves, so they are rejected even though the same multiple wait reads them.
@workflow:Workflow
function declaredErrorEventWorkflow(
    workflow:Context ctx,
    Input input,
    record {|
        future<string> a;
        future<string> b;
        future<string|error> note;
        future<Verdict> verdict;
    |} events
) returns string|error {
    record {|string|error a; string|error b; string|error note; Verdict verdict;|} all =
        wait {a: events.a, b: events.b, note: events.note, verdict: events.verdict};
    return check all.a + check all.b + check all.note + check all.verdict;
}

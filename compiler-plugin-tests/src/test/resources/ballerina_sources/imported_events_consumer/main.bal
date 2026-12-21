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
import test_samples/imported_events_lib;

type Input record {|
    string id;
|};

// The events record comes from another package, so the plugin cannot read its declared types. It keeps the
// types as the compiler gives them: note's declared error is rejected, and so are legal and finance, which the
// multiple wait widened to string|error.
@workflow:Workflow
function waitOnImportedEvents(workflow:Context ctx, Input input, imported_events_lib:ReviewEvents events)
        returns string|error {
    record {|string|error legal; string|error finance;|} both = wait {legal: events.legal, finance: events.finance};
    return check both.legal + check both.finance;
}

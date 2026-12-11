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

package io.ballerina.lib.workflow.context;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.Map;

/**
 * A tool call's span records the arguments the tool received, not the wrapper activity's envelope.
 */
public class ToolArgumentsTest {

    @Test
    public void testAFunctionToolRecordsItsOwnArguments() {
        Map<String, Object> envelope = Map.of("agentName", "stockAgent", "toolName", "checkStock",
                "arguments", Map.of("sku", "A"));
        Assert.assertEquals(AgentContextNative.toolArgumentsOf("executeAgentTool", envelope), Map.of("sku", "A"));
    }

    @Test
    public void testAnActivityToolRecordsItsNamedArguments() {
        Map<String, Object> namedArgs = Map.of("arguments", "--verbose", "item", "laptop");
        Assert.assertEquals(AgentContextNative.toolArgumentsOf("lookup", namedArgs), namedArgs);
    }
}

/*
 * Copyright (c) 2026, WSO2 LLC. (https://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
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

package io.ballerina.lib.workflow.observability;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.Map;

/**
 * A tool call's span carries the GenAI attributes trace viewers list tool executions by.
 */
public class AgentStepTelemetryTest {

    @Test
    public void testAToolCallCarriesTheGenAiToolAttributes() {
        Map<String, String> tags = AgentStepTelemetry.stepTags(
                AgentStep.toolCall("workflow-stockAgent", "executeAgentTool", "checkStock", 12, null));
        Assert.assertEquals(tags.get(AgentStepTelemetry.GEN_AI_OPERATION_NAME), "execute_tool");
        Assert.assertEquals(tags.get(AgentStepTelemetry.GEN_AI_TOOL_NAME), "checkStock");
        Assert.assertEquals(tags.get(AgentStepTelemetry.GEN_AI_TOOL_TYPE), "function");
        Assert.assertEquals(tags.get("workflow.agent.tool"), "checkStock");
    }

    @Test
    public void testAModelCallIsNotAToolExecution() {
        Map<String, String> tags = AgentStepTelemetry.stepTags(
                AgentStep.modelCall("workflow-stockAgent", "llmChat", 12, null));
        Assert.assertFalse(tags.containsKey(AgentStepTelemetry.GEN_AI_OPERATION_NAME));
        Assert.assertFalse(tags.containsKey(AgentStepTelemetry.GEN_AI_TOOL_NAME));
    }
}

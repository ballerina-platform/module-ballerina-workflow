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

// ============================================================================
// Durable AI agent workflows (object-model workflow:DurableAgent declarations) —
// exercised through the REAL compiler-plugin codegen path against the shared
// Temporal dev server.
// The model is a scripted mock ai:ModelProvider so no credentials are needed.
// ============================================================================

import ballerina/ai;
import ballerina/jballerina.java;
import ballerina/workflow;

# Inventory-lookup tool exposed to the agent; runs as a durable activity.
#
# + item - Item to look up
# + return - Availability text, or an error
@workflow:Activity
function agentCheckStock(string item) returns string|error {
    return item + " is in stock";
}

// Scripted mock: first turn requests an agentCheckStock tool call; once a tool
// result is present in the conversation, produce the final answer from it.
isolated client class AgentMockModelProvider {
    *ai:ModelProvider;

    isolated remote function chat(ai:ChatMessage[]|ai:ChatUserMessage messages,
            ai:ChatCompletionFunctions[] tools = [], string? stop = ())
            returns ai:ChatAssistantMessage|ai:Error {
        if messages is ai:ChatMessage[] {
            foreach ai:ChatMessage message in messages {
                if message is ai:ChatFunctionMessage && message.name == "agentCheckStock" {
                    string? content = message.content;
                    return {role: ai:ASSISTANT, content: "Stock check result: " + (content ?: "")};
                }
            }
        }
        return {
            role: ai:ASSISTANT,
            toolCalls: [{name: "agentCheckStock", arguments: {"item": "laptop"}, id: "call-1"}]
        };
    }

    isolated remote function generate(ai:Prompt prompt, typedesc<anydata> td = <>)
            returns td|ai:Error = @java:Method {
        'class: "io.ballerina.lib.workflow.test.TestNatives",
        name: "mockGenerate"
    } external;
}

final AgentMockModelProvider agentMockModel = new;

// ── AI tools (ToolDecl / ai:ToolConfig) ──────────────────────────────────────

// Deliberately NOT @ai:AgentTool: the ai:ToolConfig carries its own metadata.
isolated function quoteItemPrice(string item) returns string {
    return item + " costs $500";
}

final ai:ToolConfig agentQuoteTool = {
    name: "agentQuoteTool",
    description: "Quotes the price of an item",
    caller: quoteItemPrice
};

isolated client class ToolAgentMockModelProvider {
    *ai:ModelProvider;

    isolated remote function chat(ai:ChatMessage[]|ai:ChatUserMessage messages,
            ai:ChatCompletionFunctions[] tools = [], string? stop = ())
            returns ai:ChatAssistantMessage|ai:Error {
        if messages is ai:ChatMessage[] {
            foreach ai:ChatMessage message in messages {
                if message is ai:ChatFunctionMessage && message.name == "agentQuoteTool" {
                    string? content = message.content;
                    return {role: ai:ASSISTANT, content: "Quote: " + (content ?: "")};
                }
            }
        }
        return {
            role: ai:ASSISTANT,
            toolCalls: [{name: "agentQuoteTool", arguments: {"item": "laptop"}, id: "call-tool-1"}]
        };
    }

    isolated remote function generate(ai:Prompt prompt, typedesc<anydata> td = <>)
            returns td|ai:Error = @java:Method {
        'class: "io.ballerina.lib.workflow.test.TestNatives",
        name: "mockGenerate"
    } external;
}

final ToolAgentMockModelProvider toolAgentMockModel = new;

# Tool-driven durable agent: the ToolDecl entry wraps an ai:ToolConfig whose caller is a
# plain function; the plugin forwards the declaration to registerDurableAgentTool and the
# runner executes the tool durably through the built-in executeAgentTool activity.
final workflow:DurableAgent quoteAgent = check new ({
    systemPrompt: {role: "", instructions: "You are a pricing assistant. Use agentQuoteTool."},
    model: toolAgentMockModel,
    tools: [{tool: agentQuoteTool}]
});

isolated client class McpToolAgentMockModelProvider {
    *ai:ModelProvider;

    isolated remote function chat(ai:ChatMessage[]|ai:ChatUserMessage messages,
            ai:ChatCompletionFunctions[] tools = [], string? stop = ())
            returns ai:ChatAssistantMessage|ai:Error {
        if messages is ai:ChatMessage[] {
            foreach ai:ChatMessage message in messages {
                if message is ai:ChatFunctionMessage && message.name == "quoteItemPriceMcp" {
                    string? content = message.content;
                    return {role: ai:ASSISTANT, content: "MCP quote: " + (content ?: "")};
                }
            }
        }
        return {
            role: ai:ASSISTANT,
            toolCalls: [{name: "quoteItemPriceMcp", arguments: {"item": "laptop"}, id: "call-mcp-1"}]
        };
    }

    isolated remote function generate(ai:Prompt prompt, typedesc<anydata> td = <>)
            returns td|ai:Error = @java:Method {
        'class: "io.ballerina.lib.workflow.test.TestNatives",
        name: "mockGenerate"
    } external;
}

final McpToolAgentMockModelProvider mcpToolAgentMockModel = new;

# MCP-tool-driven durable agent. The `ai:McpToolKit` connects to its server eagerly on
# construction, so an in-package toolkit cannot be part of the module-level declaration
# (listeners start after module init); the integration test constructs the toolkit at
# run time and registers it through the same `registerDurableAgentTool` path the
# compiler plugin generates.
final workflow:DurableAgent mcpQuoteAgent = check new ({
    systemPrompt: {role: "", instructions: "You are a pricing assistant. Use quoteItemPriceMcp."},
    model: mcpToolAgentMockModel
});

# Prompt-driven durable agent: reasons over the run query.
final workflow:DurableAgent stockCheckAgent = check new ({
    systemPrompt: {role: "", instructions: "You are an inventory assistant. Use agentCheckStock for availability."},
    model: agentMockModel,
    activities: [agentCheckStock]
});

# The same agent declared with shorthand fields: `{systemPrompt, model}` is
# `{systemPrompt: systemPrompt, model: model}`, so it registers and runs like stockCheckAgent.
final AgentMockModelProvider model = agentMockModel;
final readonly & ai:SystemPrompt systemPrompt =
        {role: "", instructions: "You are an inventory assistant. Use agentCheckStock for availability."};

final workflow:DurableAgent shorthandStockAgent = check new ({systemPrompt, model, activities: [agentCheckStock]});

# Chat-driven durable agent: waits durably for the first chat event before reasoning.
final workflow:DurableAgent chatDrivenStockAgent = check new ({
    systemPrompt: {role: "", instructions: "You are an inventory assistant. Use agentCheckStock for availability."},
    model: agentMockModel,
    activities: [agentCheckStock],
    events: {
        // Explicit SINGLE_EVENT: this agent takes exactly one chat message per run and
        // completes after answering it (channels default to MULTI_EVENT).
        chat: {request: string, response: string, cardinality: workflow:SINGLE_EVENT}
    }
});

// Scripted conversation driven by the loop's framework-owned continuity: turn 1
// answers, later turns echo the latest user (chat) message, "bye" ends it.
isolated client class ConversationMockModelProvider {
    *ai:ModelProvider;

    isolated remote function chat(ai:ChatMessage[]|ai:ChatUserMessage messages,
            ai:ChatCompletionFunctions[] tools = [], string? stop = ())
            returns ai:ChatAssistantMessage|ai:Error {
        // Framework-owned continuity: each chat message arrives as a user message and
        // the loop re-arms the chat wait after every answer — the mock never waits itself.
        string? lastChat = ();
        int userTurns = 0;
        if messages is ai:ChatMessage[] {
            foreach ai:ChatMessage message in messages {
                if message is ai:ChatUserMessage {
                    userTurns += 1;
                    string|ai:Prompt content = message.content;
                    if content is string {
                        lastChat = content;
                    }
                }
            }
        }
        if userTurns <= 1 {
            return {role: ai:ASSISTANT, content: "Turn 1 answer"};
        }
        string chatText = lastChat ?: "";
        if chatText.includes("bye") {
            return {
                role: ai:ASSISTANT,
                content: "Conversation ended",
                toolCalls: [{name: "endConversation", arguments: {}}]
            };
        }
        return {role: ai:ASSISTANT, content: "Echo: " + chatText};
    }

    isolated remote function generate(ai:Prompt prompt, typedesc<anydata> td = <>)
            returns td|ai:Error = @java:Method {
        'class: "io.ballerina.lib.workflow.test.TestNatives",
        name: "mockGenerate"
    } external;
}

final ConversationMockModelProvider conversationMockModel = new;

# Multi-turn conversational agent (MULTI_EVENT chat channel): the model answers
# each turn and the loop re-arms the chat wait until the user says bye.
final workflow:DurableAgent conversationalStockAgent = check new ({
    systemPrompt: {role: "", instructions: "Chat with the user until they say bye."},
    model: conversationMockModel,
    events: {
        chat: {request: string, response: string, cardinality: workflow:MULTI_EVENT}
    }
});

# Chats with the conversational agent from a workflow: the second turn ends the conversation,
# and its reply must still reach this workflow.
@workflow:Workflow
function conversationFromWorkflow(workflow:Context ctx) returns string[]|error {
    string agentId = check conversationalStockAgent.run("hello");
    string firstTurn = check conversationalStockAgent.sendData(agentId, "chat", "how are you");
    string firstReply = check conversationalStockAgent.waitForDataResult(agentId, firstTurn);
    string lastTurn = check conversationalStockAgent.sendData(agentId, "chat", "ok bye");
    string lastReply = check conversationalStockAgent.waitForDataResult(agentId, lastTurn);
    return [firstReply, lastReply];
}

// ── Retry policies on an agent's activity ─────────────────────────────────────

isolated int flakyStockAttempts = 0;

# Fails twice, then answers: the automatic retries of a RetryBeforeReview policy recover it.
#
# + item - Item to look up
# + return - Availability text, or an error on the first two attempts
@workflow:Activity
isolated function agentFlakyStock(string item) returns string|error {
    lock {
        flakyStockAttempts += 1;
        if flakyStockAttempts <= 2 {
            return error("Inventory service unavailable");
        }
    }
    return item + " is in stock";
}

isolated function flakyStockAttemptCount() returns int {
    lock {
        return flakyStockAttempts;
    }
}

isolated client class FlakyStockMockModelProvider {
    *ai:ModelProvider;

    isolated remote function chat(ai:ChatMessage[]|ai:ChatUserMessage messages,
            ai:ChatCompletionFunctions[] tools = [], string? stop = ())
            returns ai:ChatAssistantMessage|ai:Error {
        if messages is ai:ChatMessage[] {
            foreach ai:ChatMessage message in messages {
                if message is ai:ChatFunctionMessage && message.name == "agentFlakyStock" {
                    string? content = message.content;
                    return {role: ai:ASSISTANT, content: "Stock check result: " + (content ?: "")};
                }
            }
        }
        return {
            role: ai:ASSISTANT,
            toolCalls: [{name: "agentFlakyStock", arguments: {"item": "tablet"}, id: "call-flaky-1"}]
        };
    }

    isolated remote function generate(ai:Prompt prompt, typedesc<anydata> td = <>)
            returns td|ai:Error = @java:Method {
        'class: "io.ballerina.lib.workflow.test.TestNatives",
        name: "mockGenerate"
    } external;
}

final FlakyStockMockModelProvider flakyStockMockModel = new;

# Retries before review: the review is raised only when the automatic retries are spent.
final workflow:DurableAgent retryBeforeReviewAgent = check new ({
    systemPrompt: {role: "", instructions: "You are an inventory assistant. Use agentFlakyStock for availability."},
    model: flakyStockMockModel,
    activities: [{activity: agentFlakyStock, retryPolicy: {maxRetries: 3, retryDelay: 0.1, userRoles: "Operator"}}]
});

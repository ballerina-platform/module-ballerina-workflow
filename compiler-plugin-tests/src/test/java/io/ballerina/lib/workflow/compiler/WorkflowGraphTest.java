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

package io.ballerina.lib.workflow.compiler;

import io.ballerina.lib.workflow.compiler.descriptor.WorkflowDescriptorBuilder;
import io.ballerina.projects.DocumentId;
import io.ballerina.projects.Module;
import io.ballerina.projects.ModuleId;
import io.ballerina.projects.PackageCompilation;
import io.ballerina.projects.ProjectEnvironmentBuilder;
import io.ballerina.projects.directory.BuildProject;
import io.ballerina.projects.environment.Environment;
import io.ballerina.projects.environment.EnvironmentBuilder;
import io.ballerina.tools.diagnostics.Diagnostic;
import io.ballerina.tools.diagnostics.DiagnosticSeverity;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the descriptor's {@code graph}: that it describes each workflow's durable steps with a
 * stable per-call-site identity, links them the way control flow runs, draws an agent as the star
 * its model implies — and that the runtime is handed the very same identities, by the source
 * modifier, at every call site.
 *
 * <p>The assertions are structural rather than golden where the claim is about meaning ("both
 * arms of the {@code if} get their own site", "a loop body returns to its loop"); the golden
 * document in {@link WorkflowDescriptorTest} pins the serialized shape.
 *
 * @since 0.9.0
 */
public class WorkflowGraphTest {

    private static final Path RESOURCE_DIRECTORY = Paths.get("src", "test", "resources",
            "ballerina_sources").toAbsolutePath();
    private static final Path DISTRIBUTION_PATH = Paths.get("../", "target", "ballerina-runtime")
            .toAbsolutePath();
    private static final String PACKAGE = "graph_generation";
    private static final String AGENT_PACKAGE = "graph_agent_generation";

    static {
        System.setProperty("ballerina.home", DISTRIBUTION_PATH.toString());
    }

    /** The built document, parsed once: every test here reads the same descriptor. */
    private Map<String, Object> descriptor;

    @BeforeClass
    public void buildDescriptor() {
        descriptor = descriptorOf(PACKAGE);
    }

    private static Map<String, Object> descriptorOf(String packageName) {
        BuildProject project = loadProject(packageName);
        PackageCompilation compilation = project.currentPackage().getCompilation();
        Assert.assertEquals(compilation.diagnosticResult().errorCount(), 0,
                "Compilation errors: " + compilation.diagnosticResult().diagnostics());
        byte[] bytes = WorkflowDescriptorBuilder.build(project.currentPackage(), compilation);
        Assert.assertNotNull(bytes, "The package declares workflows or agents; a descriptor must be built");
        return MiniJson.parseObject(new String(bytes, StandardCharsets.UTF_8));
    }

    // ── The motivating case ───────────────────────────────────────────────────

    @Test
    public void testBothArmsOfABranchGetTheirOwnSite() {
        Map<String, Object> graph = graphOf("shipOrder");
        List<Map<String, Object>> ledgerCalls = nodesTargeting(graph, "postToLedger");

        Assert.assertEquals(ledgerCalls.size(), 2,
                "postToLedger is called from two arms, so the graph has two nodes for it");
        Assert.assertEquals(ledgerCalls.get(0).get("stepId"), "postToLedger#1");
        Assert.assertEquals(ledgerCalls.get(1).get("stepId"), "postToLedger#2");

        // The identity has to say which arm, or the whole exercise is pointless.
        Assert.assertEquals(ledgerCalls.get(0).get("branch"), "then",
                "The first call is in the if arm");
        Assert.assertEquals(ledgerCalls.get(1).get("branch"), "then",
                "The second is the then arm of the else-if, which nests inside the outer else");
        Assert.assertNotEquals(ledgerCalls.get(0).get("parent"), ledgerCalls.get(1).get("parent"),
                "Two same-named branches are only distinguishable by their parent branch node");
    }

    @Test
    public void testElseIfNestsInsideTheOuterElse() {
        Map<String, Object> graph = graphOf("shipOrder");
        Map<String, Object> outerBranch = nodeAt(graph, "if#1");
        Map<String, Object> innerBranch = nodeAt(graph, "if#2");

        Assert.assertEquals(outerBranch.get("kind"), "BRANCH");
        Assert.assertEquals(outerBranch.get("label"), "stock.inStock",
                "A branch carries its condition as display text");
        Assert.assertEquals(innerBranch.get("parent"), "if#1");
        Assert.assertEquals(innerBranch.get("branch"), "else",
                "`else if` is an if inside the outer else arm");
        Assert.assertTrue(hasEdge(graph, "if#1", "if#2", "else"),
                "The outer branch enters the else-if on its else arm");
    }

    @Test
    public void testAChosenStepIdBecomesTheNodesIdentity() {
        Map<String, Object> graph = graphOf("namedSteps");
        List<Map<String, Object>> calls = nodesTargeting(graph, "bookCarrier");

        Assert.assertEquals(calls.get(0).get("stepId"), "book-primary",
                "A chosen id is what the graph publishes, so an execution reporting it can be placed");
        Assert.assertEquals(calls.get(1).get("stepId"), "bookCarrier#2",
                "and the ordinal is still consumed, so naming one call never renumbers a sibling");
        Assert.assertTrue(hasEdgeFrom(graph, "book-primary", null),
                "Edges refer to whichever id the node carries");
    }

    @Test
    public void testADuplicateChosenStepIdIsDisambiguatedEverywhere() {
        // Sharing an id is repaired rather than rejected — and the repair has to reach the call as
        // well as the graph, or the execution would report "book" for a node described as "book#2".
        BuildProject project = loadProject("duplicate_step_id");
        project.currentPackage().runCodeGenAndModifyPlugins();
        PackageCompilation compilation = project.currentPackage().getCompilation();
        Assert.assertEquals(compilation.diagnosticResult().errorCount(), 0,
                "A duplicate is a warning, not an error: " + compilation.diagnosticResult().diagnostics());

        Map<String, Object> graph = asObject(((Map<?, ?>) ((List<?>) descriptorOf("duplicate_step_id")
                .get("workflows")).get(0)).get("graph"));
        List<Map<String, Object>> calls = nodesTargeting(graph, "bookCarrier");
        Assert.assertEquals(calls.get(0).get("stepId"), "book", "The first step keeps the chosen id");
        Assert.assertEquals(calls.get(1).get("stepId"), "book#2", "and the second is suffixed");

        String rewritten = allSourcesOf(project);
        Assert.assertTrue(rewritten.contains("stepId = \"book#2\""),
                "The suffixed id must be written back to the call, so the run reports what the graph says");
        Assert.assertTrue(rewritten.contains("stepId = \"book#3\""),
                "A sleep claiming the same id is the same collision: suffixed, and written back");
    }

    @Test
    public void testAPositionalOptionsRecordSurvivesTheStepIdInjection() {
        // The options record is the API's forward-compatibility door, and it can travel
        // positionally in three shapes: at the step-id index with no id written, after an
        // explicit `()`, and after a chosen id. The injector must not mistake it for a step
        // id (dropping the caller's retryPolicy compiles and silently un-gates the activity),
        // and must not strand it behind a named argument (which does not parse).
        BuildProject project = loadProject("options_record_positional");
        project.currentPackage().runCodeGenAndModifyPlugins();
        PackageCompilation compilation = project.currentPackage().getCompilation();
        Assert.assertEquals(compilation.diagnosticResult().errorCount(), 0,
                "Every record shape must still compile after the rewrite: "
                        + compilation.diagnosticResult().diagnostics());

        // Whitespace-flattened: a retained record keeps its original line break, and the
        // assertions are about argument order, not layout.
        String rewritten = allSourcesOf(project).replaceAll("\\s+", " ");
        Assert.assertTrue(rewritten.contains("\"postToLedger#1\", {")
                        && rewritten.contains("retryPolicy: {userRoles: [\"OPS\"]}"),
                "Shape 1: the explicit () is replaced POSITIONALLY and the record survives"
                        + " (a comment above the field rides inside the record)");
        Assert.assertTrue(rewritten.contains("\"firstReview#1\", {userRoles: \"MANAGER\""),
                "Shape 2: same door on awaitHumanTask, ride-along field intact");
        Assert.assertFalse(rewritten.contains("stepId = \"firstReview#1\"")
                        || rewritten.contains("stepId = \"postToLedger#1\""),
                "A named replacement would strand the record behind a named argument");
        Assert.assertTrue(rewritten.contains("\"final-signoff\", {userRoles: [\"MANAGER\", \"AUDITOR\"]}"),
                "Shape 3: a chosen id is preserved verbatim, record intact");

        // And the descriptor saw the retryPolicy riding the positional record: the gated
        // activity must carry its ON_FAILURE review activity, or the ICP has nothing to draw.
        Map<String, Object> workflow = asObject(((List<?>) descriptorOf("options_record_positional")
                .get("workflows")).get(0));
        List<?> reviews = (List<?>) workflow.get("reviewActivities");
        Assert.assertTrue(reviews != null && reviews.stream().map(WorkflowGraphTest::asObject)
                        .anyMatch(r -> "postToLedger".equals(r.get("activity"))),
                "A HumanReview retryPolicy inside the positional options record gates the activity");
        Assert.assertTrue(reviews.stream().map(WorkflowGraphTest::asObject)
                        .anyMatch(r -> "postToAudit".equals(r.get("activity"))),
                "The shorthand field {retryPolicy} gates the activity through the captured "
                        + "variable's declared type");
    }

    @Test
    public void testAGatedActivityDrawsItsReviewAsANode() {
        // A review used to exist at runtime — with a step id in its memo — and nowhere in
        // the picture. It is now a node of its own, hanging off the step it belongs to.
        Map<String, Object> graph = asObject(((Map<?, ?>) ((List<?>) descriptorOf("options_record_positional")
                .get("workflows")).get(0)).get("graph"));
        List<Map<String, Object>> reviews = new ArrayList<>();
        for (Object node : (List<?>) graph.get("nodes")) {
            if ("REVIEW".equals(asObject(node).get("kind"))) {
                reviews.add(asObject(node));
            }
        }
        Assert.assertEquals(reviews.size(), 2,
                "Both gated activities raise a review: the explicit policy and the shorthand one");

        Map<String, Object> review = reviews.stream()
                .filter(r -> "postToLedger".equals(r.get("target"))).findFirst().orElseThrow();
        String reviewedStepId = "postToLedger#1";
        Assert.assertEquals(review.get("stepId"), reviewedStepId + "#review",
                "A review's id is the reviewed step's plus #review — what the runtime reports");
        Map<String, Object> metadata = asObject(review.get("metadata"));
        Assert.assertEquals(metadata.get("reviewedStepId"), reviewedStepId);
        Assert.assertEquals(metadata.get("trigger"), "ON_FAILURE");
        Assert.assertEquals(metadata.get("userRoles"), List.of("OPS"),
                "The declared roles are drawn with the review");

        Assert.assertTrue(hasEdge(graph, reviewedStepId, reviewedStepId + "#review", "on failure"),
                "The review hangs off its step by a labelled edge");
        // And never sits IN the flow: nothing may follow a review.
        for (Object edge : (List<?>) graph.get("edges")) {
            Assert.assertNotEquals(asObject(edge).get("from"), reviewedStepId + "#review",
                    "A review is no step's predecessor — on the happy path it never happens");
        }
    }

    @Test
    public void testAnOptionsRecordAtTheStepIdIndexIsLeftForTheCompiler() {
        // An options record written one parameter early is ill-typed source — a step id is a
        // string?. The injector must not "repair" it: replacing the mapping silently drops what
        // the author wrote, appending a named stepId adds a bogus "redeclared argument" error,
        // and reading the mapping as a chosen id adds WORKFLOW_161 noise. The author gets the
        // compiler's own type diagnostic, and only that.
        BuildProject project = loadProject("invalid_options_record_at_step_id");
        project.currentPackage().runCodeGenAndModifyPlugins();
        PackageCompilation compilation = project.currentPackage().getCompilation();
        List<Diagnostic> errors = new ArrayList<>();
        compilation.diagnosticResult().diagnostics().forEach(d -> {
            if (d.diagnosticInfo().severity() == DiagnosticSeverity.ERROR) {
                errors.add(d);
            }
        });
        Assert.assertTrue(errors.stream().anyMatch(e -> e.message().contains("string?")),
                "The compiler's own type mismatch is the message: " + errors);
        Assert.assertTrue(errors.stream().noneMatch(e -> e.message().contains("redeclared argument")),
                "An appended stepId would redeclare the argument the mapping already (ill-)binds: " + errors);
        compilation.diagnosticResult().diagnostics().forEach(d ->
                Assert.assertNotEquals(d.diagnosticInfo().code(), "WORKFLOW_161",
                        "A mapping is never read as a chosen step id"));
    }

    // ── Structure ─────────────────────────────────────────────────────────────

    @Test
    public void testSequentialStepsAreLinkedInOrder() {
        Map<String, Object> graph = graphOf("shipOrder");
        Assert.assertTrue(hasEdge(graph, "checkStock#1", "if#1", null),
                "The step before the branch flows into it");
        Assert.assertTrue(hasEdge(graph, "postToLedger#1", "bookCarrier#1", null),
                "Siblings in the same arm run in sequence");
    }

    @Test
    public void testAnUnguardedBranchCanBeSkipped() {
        // `if decision.approved { ctx.sleep(...) }` has no else, so control can bypass the arm:
        // the branch node itself must remain an exit, or a following step looks unreachable.
        Map<String, Object> graph = graphOf("shipOrder");
        Map<String, Object> innerIf = nodeAt(graph, "if#3");
        Assert.assertEquals(innerIf.get("kind"), "BRANCH");
        Assert.assertTrue(hasEdge(graph, "if#3", "sleep#1", "then"));
        Assert.assertFalse(hasEdge(graph, "sleep#1", "if#3", null),
                "A branch is not a loop: its arm does not flow back");
    }

    @Test
    public void testALoopBodyReturnsToItsLoop() {
        Map<String, Object> graph = graphOf("retryShipments");
        Map<String, Object> loop = nodeAt(graph, "while#1");
        Assert.assertEquals(loop.get("kind"), "LOOP");
        // The body's first and last items may be CODE nodes now (the loop counter), so entry and
        // repeat are asserted by the loop's own end of each edge.
        Assert.assertTrue(hasEdgeFrom(graph, "while#1", "body"),
                "The loop enters its body");
        Assert.assertTrue(hasEdgeTo(graph, "while#1", "repeat"),
                "and the body's tail returns to it");
        // The loop, not its body, is what the next step follows.
        Assert.assertTrue(hasEdge(graph, "while#1", "foreach#1", null));
    }

    @Test
    public void testForeachIsALoopOverItsExpression() {
        Map<String, Object> graph = graphOf("retryShipments");
        Map<String, Object> loop = nodeAt(graph, "foreach#1");
        Assert.assertEquals(loop.get("kind"), "LOOP");
        Assert.assertEquals(loop.get("label"), "0 ..< request.quantity");
        Assert.assertTrue(hasEdge(graph, "foreach#1", "notifyWarehouse#1", "body"));
    }

    @Test
    public void testFailureHandlingIsItsOwnArm() {
        Map<String, Object> graph = graphOf("reconcileShipment");
        Map<String, Object> tryNode = nodeAt(graph, "do#1");
        Assert.assertEquals(tryNode.get("kind"), "TRY");
        Assert.assertTrue(hasEdge(graph, "do#1", "notifyWarehouse#1", "do"),
                "The guarded block is one arm");
        Assert.assertTrue(hasEdge(graph, "do#1", "notifyWarehouse#2", "onFail"),
                "and the handler is the other — so a failed execution is drawn on the path it took");
    }

    @Test
    public void testEventWaitsAndMatchClausesAreDescribed() {
        Map<String, Object> graph = graphOf("reconcileShipment");
        Map<String, Object> wait = nodeAt(graph, "wait#1");
        Assert.assertEquals(wait.get("kind"), "EVENT_WAIT");
        Assert.assertEquals(wait.get("target"), "managerDecision");

        Map<String, Object> match = nodeAt(graph, "match#1");
        Assert.assertEquals(match.get("kind"), "BRANCH");
        Assert.assertTrue(hasEdge(graph, "match#1", "postToLedger#1", "true"),
                "A match clause's patterns label the edge into it");
        Assert.assertTrue(hasEdge(graph, "match#1", "bookCarrier#1", "false"));
    }

    @Test
    public void testMultipleWaitIsAnEventWaitOnAllItsEvents() {
        Map<String, Object> document = descriptorOf("valid_wait_multiple");
        Map<String, Object> loop = graphOf(document, "waitMultipleInALoop");
        Map<String, Object> all = nodeAt(loop, "wait#1");
        Assert.assertEquals(all.get("kind"), "EVENT_WAIT");
        Assert.assertEquals(all.get("target"), "ops&compliance", "A multiple wait waits for all of its events");
        Assert.assertEquals(nodeAt(loop, "wait#2").get("target"), "note|override",
                "and an alternate wait for the first of them");
        Assert.assertEquals(nodeAt(loop, "wait#3").get("target"), "ops");
        Assert.assertEquals(nodeAt(graphOf(document, "waitMultipleBracketedAndQuoted"), "wait#1").get("target"),
                "type&reviewer");
        Map<String, Object> copies = graphOf(document, "waitOnLocalCopies");
        Assert.assertEquals(nodeAt(copies, "wait#1").get("target"), "ops&compliance",
                "A local copy of an event's future waits on that event");
        Assert.assertEquals(nodeAt(copies, "wait#2").get("target"), "ops");
        Assert.assertEquals(nodeAt(graphOf(document, "waitOnAnotherModulesEvents"), "wait#1").get("target"),
                "legal&finance");
    }

    @Test
    public void testAMultipleWaitKeepsTheDeclaredEventTypes() {
        Map<String, Object> document = descriptorOf("valid_wait_multiple");
        // The multiple wait widens the shared record's fields to T|error; every workflow sharing it publishes T.
        for (String workflow : List.of("waitBothShared", "waitEitherShared", "waitThroughAHelper",
                "waitOnLocalCopies")) {
            for (Object event : (List<?>) workflowOf(document, workflow).get("events")) {
                String type = String.valueOf(((Map<?, ?>) ((Map<?, ?>) event).get("payload")).get("type"));
                Assert.assertTrue(type.endsWith("ApprovalDecision"), workflow + " publishes " + type);
            }
        }
        for (Object event : (List<?>) workflowOf(document, "waitOnAnotherModulesEvents").get("events")) {
            Assert.assertEquals(((Map<?, ?>) ((Map<?, ?>) event).get("payload")).get("type"), "string",
                    "A record from another module of the package publishes its declared type");
        }
    }

    @Test
    public void testHumanTaskSitesAreDescribed() {
        Map<String, Object> graph = graphOf("shipOrder");
        Map<String, Object> task = nodeAt(graph, "restockApproval#1");
        Assert.assertEquals(task.get("kind"), "HUMAN_TASK");
        Assert.assertEquals(task.get("target"), "restockApproval");
        Assert.assertEquals(task.get("branch"), "else");
    }

    @Test
    public void testLexicalPositionsAreCarriedForDisplay() {
        Map<String, Object> graph = graphOf("shipOrder");
        Assert.assertEquals(graph.get("file"), "main.bal");
        for (Map<String, Object> node : nodesOf(graph)) {
            Assert.assertTrue(((Number) node.get("line")).intValue() > 0,
                    "Every node carries a one-based line: " + node);
            Assert.assertTrue(((Number) node.get("column")).intValue() > 0,
                    "Every node carries a one-based column: " + node);
        }
    }

    @Test
    public void testASleepIsStampedLikeAnyOtherStep() {
        // A sleep alone in a branch arm used to be placeable only by order, and two sleeps with the
        // same duration in opposite arms were indistinguishable. It carries its own id now.
        Map<String, Object> graph = graphOf("shipOrder");
        Assert.assertEquals(nodeAt(graph, "sleep#1").get("kind"), "SLEEP");

        BuildProject project = loadProject(PACKAGE);
        project.currentPackage().runCodeGenAndModifyPlugins();
        Assert.assertEquals(project.currentPackage().getCompilation().diagnosticResult().errorCount(), 0,
                "The rewritten sources must still compile: "
                        + project.currentPackage().getCompilation().diagnosticResult().diagnostics());
        Assert.assertTrue(allSourcesOf(project).contains("stepId = \"sleep#1\""),
                "ctx.sleep is a method rather than a remote call, and must be stamped all the same");
    }

    @Test
    public void testAwaitingAnotherWorkflowsResultIsAStep() {
        // `workflow:getWorkflowResult` inside a workflow is routed through an implicit activity, so
        // it appears in history as `workflow:getResult` — a durable wait the author wrote, which an
        // earlier draft of the spec would have filtered away as internal machinery. Its siblings
        // `workflow:run` and `workflow:sendData` cannot appear at all: they are compile errors
        // inside a workflow (WORKFLOW_138).
        Map<String, Object> graph = graphOf("orchestrateShipment");
        Assert.assertEquals(nodeAt(graph, "awaitResult#1").get("kind"), "AWAIT_RESULT");
        Assert.assertTrue(hasEdge(graph, "retryShipments#1", "awaitResult#1", null),
                "and it sequences like any other step");
    }

    @Test
    public void testAChildWorkflowStartIsStamped() {
        // Stamping this call once broke every runChildWorkflow in the integration package, because
        // the method had no stepId parameter. It has one now, so the guard is that the id arrives —
        // and the earlier failure is why this is pinned where feedback costs a minute, not eight.
        Map<String, Object> graph = graphOf("dispatchShipment");
        Assert.assertEquals(nodeAt(graph, "retryShipments#1").get("kind"), "CHILD_WORKFLOW");

        BuildProject project = loadProject(PACKAGE);
        project.currentPackage().runCodeGenAndModifyPlugins();
        Assert.assertEquals(project.currentPackage().getCompilation().diagnosticResult().errorCount(), 0,
                "The rewritten sources must still compile: "
                        + project.currentPackage().getCompilation().diagnosticResult().diagnostics());
        Assert.assertTrue(allSourcesOf(project).contains("stepId = \"retryShipments#1\""),
                "so two starts of the same child workflow are distinguishable in the parent's diagram");
    }

    // ── The agent's star ──────────────────────────────────────────────────────

    @Test
    public void testAnAgentIsDrawnAsAStar() {
        // Its own package: the agent's ai:Wso2ModelProvider brings in ballerina/ai.
        Map<String, Object> graph = agentGraphOf(descriptorOf(AGENT_PACKAGE), "expenseAgent");

        Assert.assertEquals(nodeAt(graph, "agent").get("target"), "expenseAgent");
        Assert.assertEquals(nodeAt(graph, "model").get("label"), "expenseModel",
                "Which model reference was configured is structure worth drawing");

        // Channels feed the agent; capabilities hang off it. The direction is the semantics.
        Assert.assertTrue(hasEdge(graph, "event:billSubmitted", "agent", "in"));
        Assert.assertTrue(hasEdge(graph, "task:approveExpense", "agent", "in"));
        Assert.assertTrue(hasEdge(graph, "agent", "tool:makePayment", "out"));
        Assert.assertTrue(hasEdge(graph, "agent", "tool:validateClaim", "out"));
        Assert.assertTrue(hasEdge(graph, "agent", "model", "out"));

        Assert.assertEquals(nodeAt(graph, "tool:makePayment").get("source"), "ACTIVITY",
                "An activity-backed tool is drawn differently from an AI tool");
        Assert.assertEquals(nodeAt(graph, "tool:validateClaim").get("source"), "AI_TOOL");

        // Peers are tools too, named by their `agent` reference. A workflow function peer carries the
        // workflow's input as the tool's input; a peer agent takes a free-text query.
        Assert.assertTrue(hasEdge(graph, "agent", "tool:auditAgent", "out"));
        Assert.assertEquals(nodeAt(graph, "tool:auditAgent").get("source"), "PEER");
        Assert.assertTrue(hasEdge(graph, "agent", "tool:archiveExpense", "out"));
        Assert.assertEquals(nodeAt(graph, "tool:archiveExpense").get("source"), "PEER_WORKFLOW");
        Map<String, Object> archiveTool = toolOf(descriptorOf(AGENT_PACKAGE), "expenseAgent", "archiveExpense");
        Assert.assertEquals(asObject(archiveTool.get("input")).get("type"), "ExpenseClaim",
                "A record input is the tool's schema itself, the shape the runtime advertises to the model");

        // @display labels ride on the display-only `label` slot; `target` stays the identity.
        Assert.assertEquals(nodeAt(graph, "agent").get("label"), "Expense agent",
                "The agent variable's @display label names the agent node");
        Assert.assertEquals(nodeAt(graph, "tool:makePayment").get("label"), "Make payment",
                "An activity's @display label names its tool node");
        Assert.assertEquals(nodeAt(graph, "task:approveExpense").get("label"), "Approve expense",
                "A human task's constant title names its node");
        Assert.assertNull(nodeAt(graph, "tool:validateClaim").get("label"),
                "A tool without a label has none — the console falls back to the target");
    }

    // ── Literal unions are enums ──────────────────────────────────────────────

    @Test
    public void testLiteralUnionsAreEnumsNotAnyOfObjects() {
        // ballerina-library#9232: `"OPS"|"SALES"|"R&D"` is a value set. It used to render as three
        // `{"type":"object"}` members under anyOf and mark the slot lossy, while the runtime form
        // schema for the same task already said `enum`.
        Map<String, Object> document = descriptorOf("descriptor_generation");
        Map<String, Object> result = null;
        for (Object workflow : (List<?>) document.get("workflows")) {
            Map<?, ?> entry = (Map<?, ?>) workflow;
            if ("expenseApproval".equals(entry.get("name"))) {
                Map<?, ?> task = (Map<?, ?>) ((List<?>) entry.get("humanTasks")).get(0);
                result = asObject(task.get("result"));
            }
        }
        Assert.assertNotNull(result, "expenseApproval has a human task");
        Assert.assertNull(result.get("lossy"), "A record of literal unions is exact: " + result);
        Map<String, Object> properties = asObject(asObject(result.get("schema")).get("properties"));

        Assert.assertEquals(String.valueOf(properties.get("costCentre")), "{enum=[OPS, SALES, R&D], type=string}");
        // An enum declaration is the union of its members' values, in the order the compiler keeps
        // that union (not the declaration's); the runtime reads the same union, so the two agree.
        Assert.assertEquals(String.valueOf(properties.get("department")), "{enum=[SALES, OPS], type=string}");
        Assert.assertEquals(String.valueOf(properties.get("altDepartment")),
                "{enum=[SALES, OPS, null], type=[string, null]}", "Nil joins the enum and widens the type");
        Assert.assertEquals(String.valueOf(properties.get("viaConst")), "{enum=[OPS, R&D], type=string}",
                "A const reference contributes its value, not its name");
        // MiniJson reads every number as a double; the golden document pins the integer spelling.
        Assert.assertEquals(String.valueOf(properties.get("level")), "{enum=[1.0, 2.0, 3.0], type=integer}");
        Assert.assertEquals(String.valueOf(properties.get("mixed")), "{enum=[1.0, a]}",
                "Values of different types keep the enum and drop the type");
        Assert.assertEquals(String.valueOf(properties.get("option")), "{enum=[x, y, null], type=[string, null]}");
        Assert.assertEquals(String.valueOf(properties.get("single")), "{enum=[only], type=string}");
        Assert.assertEquals(String.valueOf(properties.get("nestedNil")), "{enum=[x, z, null], type=[string, null]}",
                "A nil inside a nested literal union is the union's nil");
    }

    // ── The runtime gets the same ids ─────────────────────────────────────────

    @Test
    public void testEveryDurableCallSiteIsStampedWithItsDescriptorSite() {
        BuildProject project = loadProject(PACKAGE);
        project.currentPackage().runCodeGenAndModifyPlugins();
        PackageCompilation compilation = project.currentPackage().getCompilation();
        Assert.assertEquals(compilation.diagnosticResult().errorCount(), 0,
                "The rewritten sources must still compile: "
                        + compilation.diagnosticResult().diagnostics());

        String rewritten = allSourcesOf(project);
        // Whatever the descriptor claims about activities and human tasks, the rewritten source
        // must actually pass — otherwise the graph describes sites no execution can report.
        List<String> stampable = new ArrayList<>();
        for (Object workflow : (List<?>) descriptor.get("workflows")) {
            Map<String, Object> graph = asObject(((Map<?, ?>) workflow).get("graph"));
            for (Map<String, Object> node : nodesOf(graph)) {
                String kind = (String) node.get("kind");
                if ("ACTIVITY".equals(kind) || "HUMAN_TASK".equals(kind)) {
                    stampable.add((String) node.get("stepId"));
                }
            }
        }
        Assert.assertFalse(stampable.isEmpty(), "The test package calls activities");
        for (String site : stampable) {
            Assert.assertTrue(rewritten.contains("stepId = \"" + site + "\""),
                    "Call site " + site + " is in the descriptor but was never injected");
        }
    }

    @Test
    public void testAChosenStepIdReachesTheCallUnchanged() {
        // Honouring the chosen id is only safe because the graph records the same one — that pair
        // is what the validator's uniqueness and constant-ness rules protect.
        BuildProject project = loadProject("graph_step_id_chosen");
        project.currentPackage().runCodeGenAndModifyPlugins();
        PackageCompilation compilation = project.currentPackage().getCompilation();
        Assert.assertEquals(compilation.diagnosticResult().errorCount(), 0,
                "Compilation errors: " + compilation.diagnosticResult().diagnostics());

        String rewritten = allSourcesOf(project);
        Assert.assertTrue(rewritten.contains("stepId = \"stock-check\""),
                "The chosen id stays at the call site");
        Assert.assertFalse(rewritten.contains("stepId = \"checkStock#1\""),
                "and no generated id is added alongside it");
        Assert.assertEquals(rewritten.split("stepId = ", -1).length - 1, 1,
                "Exactly one step id per call");

        Map<String, Object> chosen = descriptorOf("graph_step_id_chosen");
        Map<String, Object> graph = graphOf(chosen, "shipOrder");
        Assert.assertEquals(nodeAt(graph, "stock-check").get("target"), "checkStock",
                "and the graph carries the same id, which is what makes the join work");
    }

    @Test
    public void testExitsCodeAndEmptyBranches() {
        // Three ways an `if` can mislead a drawing, each with its own rule. A guard that only
        // returns keeps a terminal EXIT leaf — the one thing that can explain a run that
        // completed without reaching later steps. A branch holding only non-durable code keeps a
        // single collapsed CODE node, so the diagram reads like the source without drowning the
        // steps. A construct with nothing at all below it is pruned, and its ordinal is not
        // reused: a gap means a construct exists there in source, so a construct gaining its
        // first step later does not move its siblings' identities.
        Map<String, Object> descriptor = descriptorOf("graph_early_return");
        Map<String, Object> graph = graphOf(descriptor, "settleOrder");

        Map<String, Object> guardExit = nodeAt(graph, "return#1");
        Assert.assertEquals(guardExit.get("kind"), "EXIT");
        Assert.assertEquals(guardExit.get("mode"), "return");
        Assert.assertEquals(guardExit.get("parent"), "if#1");
        Assert.assertEquals(guardExit.get("branch"), "then");

        // The code-only branch is kept, its two statements collapsed to one display node.
        Map<String, Object> code = nodeAt(graph, "code#1");
        Assert.assertEquals(code.get("kind"), "CODE");
        Assert.assertEquals(code.get("label"), "2 statements");
        Assert.assertEquals(code.get("parent"), "if#2");

        // The truly empty branch is pruned; the next construct keeps its own ordinal.
        Assert.assertFalse(hasNode(graph, "if#3"), "A construct with nothing below it is pruned");
        Assert.assertTrue(hasNode(graph, "if#4"), "and its ordinal is not reused by the next one");

        // A top-level return is the body ending, not a node.
        Assert.assertFalse(hasNode(graph, "return#3"), "Only arm-resident exits are nodes");

        // Flow: exits are terminal, so later steps are reached only on the paths that skip them.
        Assert.assertTrue(hasEdge(graph, "if#2", "chargeCard#1", null),
                "flow continues across the pruned construct");
        Assert.assertFalse(hasEdge(graph, "return#1", "chargeCard#1", null),
                "and never out of an exit");
        Assert.assertTrue(hasEdge(graph, "if#4", "archiveOrder#1", null));
        Assert.assertFalse(hasEdge(graph, "bookCarrier#1", "archiveOrder#1", null),
                "an arm that returns contributes no exit toward the next step");
    }

    @Test
    public void testNestedControlFlowKeepsItsLineage() {
        // A while holding an if, whose arm holds another while and another if. A consumer
        // reconstructs the drawing from parent links alone, so what matters here is lineage:
        // every step's parent chain names each enclosing construct in order, and ordinals count
        // constructs of a kind across the whole body, not per nesting level.
        Map<String, Object> descriptor = descriptorOf("graph_nested_control_flow");
        Map<String, Object> graph = graphOf(descriptor, "routeShipment");

        // The parent chain of the innermost step: bookCarrier -> while#2 -> if#1 -> while#1 -> top.
        Map<String, Object> carrier = nodeAt(graph, "bookCarrier#1");
        Assert.assertEquals(carrier.get("parent"), "while#2");
        Assert.assertEquals(carrier.get("branch"), "body");
        Map<String, Object> innerWhile = nodeAt(graph, "while#2");
        Assert.assertEquals(innerWhile.get("parent"), "if#1");
        Assert.assertEquals(innerWhile.get("branch"), "then");
        Map<String, Object> outerIf = nodeAt(graph, "if#1");
        Assert.assertEquals(outerIf.get("parent"), "while#1");
        Assert.assertEquals(outerIf.get("branch"), "body");
        Assert.assertNull(nodeAt(graph, "while#1").get("parent"),
                "The outer while is a top-level node");

        // The sibling if nested in the same arm gets the next ordinal of its kind, not a reset.
        Map<String, Object> innerIf = nodeAt(graph, "if#2");
        Assert.assertEquals(innerIf.get("parent"), "if#1");
        Assert.assertEquals(innerIf.get("branch"), "then");
        Assert.assertEquals(nodeAt(graph, "postToLedger#1").get("parent"), "if#2");
        Assert.assertEquals(nodeAt(graph, "postToLedger#1").get("branch"), "then");
        Assert.assertEquals(nodeAt(graph, "sleep#1").get("parent"), "if#2");
        Assert.assertEquals(nodeAt(graph, "sleep#1").get("branch"), "else");

        // The untaken arm of the outer if is described too.
        Assert.assertEquals(nodeAt(graph, "notifyWarehouse#1").get("parent"), "if#1");
        Assert.assertEquals(nodeAt(graph, "notifyWarehouse#1").get("branch"), "else");

        // Both loops carry their own repeat edges — nesting must not collapse them into one.
        // The loop tails are the counter increments, captured as CODE nodes, so the repeat edges
        // are asserted by destination: what matters is that each loop is re-entered from inside
        // its own body, whatever kind of node happens to sit last on it.
        Assert.assertTrue(hasEdge(graph, "while#1", "if#1", "body"), "outer loop enters its body");
        Assert.assertTrue(hasEdgeTo(graph, "while#2", "repeat"), "inner loop repeats");
        Assert.assertTrue(hasEdgeTo(graph, "while#1", "repeat"), "outer loop repeats");
    }

    @Test
    public void testAChosenStepIdWithEscapesSurvivesTheRoundTrip() {
        // The graph reads the id decoded — escapes resolved — and the injector splices it back into
        // source. Without re-escaping, an id holding a quote, backslash or line break would emit
        // source that no longer parses, or parses to a different id than the graph recorded.
        BuildProject project = loadProject("graph_step_id_escaped");
        project.currentPackage().runCodeGenAndModifyPlugins();
        PackageCompilation compilation = project.currentPackage().getCompilation();
        Assert.assertEquals(compilation.diagnosticResult().errorCount(), 0,
                "The rewritten source must still parse: " + compilation.diagnosticResult().diagnostics());

        String decoded = "q\"uote b\\ack\nline";
        Map<String, Object> descriptor = descriptorOf("graph_step_id_escaped");
        Map<String, Object> graph = graphOf(descriptor, "shipOrder");
        Assert.assertEquals(nodeAt(graph, decoded).get("target"), "checkStock",
                "The graph carries the decoded id");

        String rewritten = allSourcesOf(project);
        Assert.assertTrue(rewritten.contains("stepId = \"q\\\"uote b\\\\ack\\nline\""),
                "and the call site re-escapes it, so both name the same step: " + rewritten);
    }

    @Test
    public void testABlankStepIdFallsBackToTheGeneratedOne() {
        // Naming a node after nothing is never what was meant, and "" is what an empty form field
        // produces — so a blank id is treated as absent. Its own package, because the assertions
        // below search the whole rewritten source.
        BuildProject project = loadProject("graph_step_id_blank");
        project.currentPackage().runCodeGenAndModifyPlugins();
        Assert.assertEquals(project.currentPackage().getCompilation().diagnosticResult().errorCount(), 0,
                "Compilation errors: " + project.currentPackage().getCompilation().diagnosticResult().diagnostics());

        Map<String, Object> graph = graphOf(descriptorOf("graph_step_id_blank"), "shipOrder");
        Assert.assertEquals(nodeAt(graph, "checkStock#1").get("target"), "checkStock",
                "The graph describes the generated id, not an empty one");
        Assert.assertTrue(allSourcesOf(project).contains("stepId = \"checkStock#1\""),
                "and the generated id replaces the blank at the call");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Map<String, Object> graphOf(String workflowName) {
        return graphOf(descriptor, workflowName);
    }

    private static Map<?, ?> workflowOf(Map<String, Object> document, String workflowName) {
        for (Object workflow : (List<?>) document.get("workflows")) {
            if (workflowName.equals(((Map<?, ?>) workflow).get("name"))) {
                return (Map<?, ?>) workflow;
            }
        }
        throw new AssertionError("No workflow '" + workflowName + "' in the descriptor");
    }

    private static Map<String, Object> graphOf(Map<String, Object> document, String workflowName) {
        for (Object workflow : (List<?>) document.get("workflows")) {
            Map<?, ?> entry = (Map<?, ?>) workflow;
            if (workflowName.equals(entry.get("name"))) {
                Map<String, Object> graph = asObject(entry.get("graph"));
                Assert.assertNotNull(graph, "Workflow '" + workflowName + "' has no graph");
                return graph;
            }
        }
        throw new AssertionError("No workflow '" + workflowName + "' in the descriptor");
    }

    private static Map<String, Object> toolOf(Map<String, Object> document, String agentName, String toolName) {
        for (Object agent : (List<?>) document.get("agents")) {
            Map<?, ?> entry = (Map<?, ?>) agent;
            if (agentName.equals(entry.get("name"))) {
                for (Object tool : (List<?>) entry.get("tools")) {
                    if (toolName.equals(((Map<?, ?>) tool).get("name"))) {
                        return asObject(tool);
                    }
                }
            }
        }
        throw new AssertionError("No tool '" + toolName + "' on agent '" + agentName + "'");
    }

    private static Map<String, Object> agentGraphOf(Map<String, Object> document, String agentName) {
        for (Object agent : (List<?>) document.get("agents")) {
            Map<?, ?> entry = (Map<?, ?>) agent;
            if (agentName.equals(entry.get("name"))) {
                return asObject(entry.get("graph"));
            }
        }
        throw new AssertionError("No agent '" + agentName + "' in the descriptor");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> nodesOf(Map<String, Object> graph) {
        return (List<Map<String, Object>>) (List<?>) graph.get("nodes");
    }

    /** Whether any edge with this source and label exists, whatever its destination. */
    @SuppressWarnings("unchecked")
    private static boolean hasEdgeFrom(Map<String, Object> graph, String from, String when) {
        for (Object raw : (List<Object>) graph.get("edges")) {
            Map<?, ?> edge = (Map<?, ?>) raw;
            if (from.equals(edge.get("from")) && (when == null || when.equals(edge.get("when")))) {
                return true;
            }
        }
        return false;
    }

    /** Whether any edge with this destination and label exists, whatever its source. */
    @SuppressWarnings("unchecked")
    private static boolean hasEdgeTo(Map<String, Object> graph, String to, String when) {
        for (Object raw : (List<Object>) graph.get("edges")) {
            Map<?, ?> edge = (Map<?, ?>) raw;
            if (to.equals(edge.get("to")) && (when == null || when.equals(edge.get("when")))) {
                return true;
            }
        }
        return false;
    }

    /** Whether the graph has a node with this step id — for asserting absence, which nodeAt cannot. */
    private static boolean hasNode(Map<String, Object> graph, String stepId) {
        for (Map<String, Object> node : nodesOf(graph)) {
            if (stepId.equals(node.get("stepId"))) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> nodeAt(Map<String, Object> graph, String stepId) {
        for (Map<String, Object> node : nodesOf(graph)) {
            if (stepId.equals(node.get("stepId"))) {
                return node;
            }
        }
        throw new AssertionError("No node '" + stepId + "' in " + graph.get("nodes"));
    }

    private static List<Map<String, Object>> nodesTargeting(Map<String, Object> graph, String target) {
        List<Map<String, Object>> matches = new ArrayList<>();
        for (Map<String, Object> node : nodesOf(graph)) {
            if (target.equals(node.get("target"))) {
                matches.add(node);
            }
        }
        return matches;
    }

    /** Whether the graph links {@code from} to {@code to}; {@code when} of null means any. */
    @SuppressWarnings("unchecked")
    private static boolean hasEdge(Map<String, Object> graph, String from, String to, String when) {
        for (Object raw : (List<Object>) graph.get("edges")) {
            Map<?, ?> edge = (Map<?, ?>) raw;
            if (from.equals(edge.get("from")) && to.equals(edge.get("to"))
                    && (when == null || when.equals(edge.get("when")))) {
                return true;
            }
        }
        return false;
    }

    private static String allSourcesOf(BuildProject project) {
        StringBuilder sources = new StringBuilder();
        for (ModuleId moduleId : project.currentPackage().moduleIds()) {
            Module module = project.currentPackage().module(moduleId);
            for (DocumentId documentId : module.documentIds()) {
                sources.append(module.document(documentId).syntaxTree().toSourceCode());
            }
        }
        return sources.toString();
    }

    private static BuildProject loadProject(String packageName) {
        Path projectDirPath = RESOURCE_DIRECTORY.resolve(packageName);
        Assert.assertTrue(Files.isDirectory(projectDirPath), "Missing test package: " + projectDirPath);
        Environment environment = EnvironmentBuilder.getBuilder()
                .setBallerinaHome(DISTRIBUTION_PATH).build();
        return BuildProject.load(ProjectEnvironmentBuilder.getBuilder(environment), projectDirPath);
    }

    /**
     * Just enough JSON to read the canonical descriptor back: objects, arrays, strings, numbers,
     * booleans and null. The descriptor is written by hand too (see {@code DescriptorJson}), so
     * reading it with a hand-written parser keeps the tests free of a dependency the plugin
     * itself does not have.
     */
    static final class MiniJson {

        private final String text;
        private int at;

        private MiniJson(String text) {
            this.text = text;
        }

        @SuppressWarnings("unchecked")
        static Map<String, Object> parseObject(String json) {
            MiniJson parser = new MiniJson(json);
            Object value = parser.value();
            if (!(value instanceof Map)) {
                throw new IllegalArgumentException("Not a JSON object: " + json);
            }
            return (Map<String, Object>) value;
        }

        private Object value() {
            skipSpace();
            char c = text.charAt(at);
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Map<String, Object> object() {
            Map<String, Object> result = new LinkedHashMap<>();
            expect('{');
            skipSpace();
            if (peek() == '}') {
                at++;
                return result;
            }
            while (true) {
                skipSpace();
                String key = string();
                skipSpace();
                expect(':');
                result.put(key, value());
                skipSpace();
                char c = text.charAt(at++);
                if (c == '}') {
                    return result;
                }
                if (c != ',') {
                    throw new IllegalArgumentException("Expected , or } at " + at);
                }
            }
        }

        private List<Object> array() {
            List<Object> result = new ArrayList<>();
            expect('[');
            skipSpace();
            if (peek() == ']') {
                at++;
                return result;
            }
            while (true) {
                result.add(value());
                skipSpace();
                char c = text.charAt(at++);
                if (c == ']') {
                    return result;
                }
                if (c != ',') {
                    throw new IllegalArgumentException("Expected , or ] at " + at);
                }
            }
        }

        private String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (true) {
                char c = text.charAt(at++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                char escaped = text.charAt(at++);
                switch (escaped) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        sb.append((char) Integer.parseInt(text.substring(at, at + 4), 16));
                        at += 4;
                    }
                    default -> sb.append(escaped);
                }
            }
        }

        private Object number() {
            int start = at;
            while (at < text.length() && "-+.eE0123456789".indexOf(text.charAt(at)) >= 0) {
                at++;
            }
            String raw = text.substring(start, at);
            return raw.contains(".") || raw.contains("e") || raw.contains("E")
                    ? Double.valueOf(raw) : Long.valueOf(raw);
        }

        private Object literal(String word, Object result) {
            if (!text.startsWith(word, at)) {
                throw new IllegalArgumentException("Unexpected token at " + at);
            }
            at += word.length();
            return result;
        }

        private char peek() {
            return text.charAt(at);
        }

        private void expect(char c) {
            if (text.charAt(at++) != c) {
                throw new IllegalArgumentException("Expected '" + c + "' at " + (at - 1));
            }
        }

        private void skipSpace() {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
                at++;
            }
        }
    }
}

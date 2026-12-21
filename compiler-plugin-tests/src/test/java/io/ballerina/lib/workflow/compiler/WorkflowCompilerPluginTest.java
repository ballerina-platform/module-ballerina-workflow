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

import io.ballerina.projects.DiagnosticResult;
import io.ballerina.projects.DocumentId;
import io.ballerina.projects.JBallerinaBackend;
import io.ballerina.projects.JvmTarget;
import io.ballerina.projects.Module;
import io.ballerina.projects.ModuleId;
import io.ballerina.projects.PackageCompilation;
import io.ballerina.projects.ProjectEnvironmentBuilder;
import io.ballerina.projects.directory.BuildProject;
import io.ballerina.projects.environment.Environment;
import io.ballerina.projects.environment.EnvironmentBuilder;
import io.ballerina.tools.diagnostics.Diagnostic;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Tests for workflow compiler plugin.
 * Tests the code modifier that detects @Workflow functions and transforms @Activity calls.
 * Also tests the validator that checks @Workflow and @Activity function signatures.
 *
 * @since 0.1.0
 */
public class WorkflowCompilerPluginTest {

    private static final Path RESOURCE_DIRECTORY = Paths.get("src", "test", "resources",
            "ballerina_sources").toAbsolutePath();
    private static final Path DISTRIBUTION_PATH = Paths.get("../", "target", "ballerina-runtime")
            .toAbsolutePath();

    @Test
    public void testPluginInitialization() {
        WorkflowCompilerPlugin plugin = new WorkflowCompilerPlugin();
        Assert.assertNotNull(plugin);
    }

    // ===== Valid test cases =====

    @Test(groups = "valid")
    public void testValidWorkflowWithActivities() {
        String packagePath = "valid_process_with_activities";
        DiagnosticResult diagnosticResult = getDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for valid workflow with activities. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testWorkflowWithNoActivities() {
        String packagePath = "process_no_activities";
        DiagnosticResult diagnosticResult = getDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for workflow with no activities. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testMultipleWorkflowFunctions() {
        String packagePath = "multiple_processes";
        DiagnosticResult diagnosticResult = getDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for multiple workflow functions. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidWorkflowWithContext() {
        String packagePath = "valid_process_with_context";
        DiagnosticResult diagnosticResult = getDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for workflow with workflow:Context. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidNoArgActivity() {
        String packagePath = "valid_no_arg_activity";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for callActivity with empty args for no-arg activity. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidActivityTypedescDependent() {
        String packagePath = "valid_activity_typedesc_dependent";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for dependently-typed activity with inferred typedesc default. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

        @Test(groups = "valid")
        public void testValidCallActivityWithModuleFinalClientArg() {
        String packagePath = "valid_call_activity_client_module_final";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
            "Expected no validation errors for module-level final client argument. Errors: "
                + getDiagnosticMessages(diagnosticResult));
        }

    // ===== Invalid test cases - Validation errors =====

    // A step id names one node of the workflow's graph. A value the build cannot describe is an
    // error; a duplicate is repaired and reported, because duplicating one is easy and refusing to
    // build over it would be worse than renaming it.

    @Test(groups = "invalid")
    public void testInvalidStepIdNotConstant() {
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("invalid_step_id_not_constant");
        Assert.assertEquals(diagnosticResult.errorCount(), 2,
                "Expected one error per step id computed per execution — the callActivity's and the sleep's");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_161);
    }

    @Test(groups = "invalid")
    public void testNamedArgsMapValidatesLikeThePositionalForm() {
        // ballerina-library#9092: `callActivity(payClaim, args = {a: 3})` drew WORKFLOW_109 for
        // every required parameter because only the second argument SLOT was read as the map.
        // The fixture's first two calls use the named form validly; the third misnames a key,
        // proving the named map's contents are validated rather than skipped.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("call_activity_named_args");
        Assert.assertEquals(diagnosticResult.errorCount(), 2,
                "Only the misnamed key's call may error — a missing 'a' and an extra 'b': "
                        + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_109);
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_110);
    }

    @Test(groups = "invalid")
    public void testTaskTypesMustNameAType() {
        // A payloadType computed per execution can be neither published in the descriptor nor
        // relied on as the shape a task's payload is checked against. The fixture's second
        // call names its types and must stay clean, so this also pins that the rule does not
        // fire on the ordinary form.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("invalid_task_type_not_constant");
        Assert.assertEquals(diagnosticResult.errorCount(), 1,
                "Only the computed payloadType may error: " + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_162);
    }

    @Test(groups = "invalid")
    public void testDuplicateStepIdWarnsRatherThanFailing() {
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("duplicate_step_id");
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "A duplicate step id is repaired, not rejected: " + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_160);
        long duplicateWarnings = diagnosticResult.warnings().stream()
                .filter(d -> WorkflowDiagnostic.WORKFLOW_160.getCode().equals(d.diagnosticInfo().code()))
                .count();
        Assert.assertEquals(duplicateWarnings, 2,
                "Both later claims of 'book' — the second callActivity's and the sleep's — must warn");
    }

    @Test(groups = "invalid")
    public void testInvalidActivityTypedescDefault() {
        String packagePath = "invalid_activity_typedesc_default";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 1,
                "Expected exactly 1 validation error for activity with explicitly defaultable typedesc param."
                        + " Diagnostics: " + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_114);
    }

    @Test(groups = "invalid")
    public void testInvalidActivityTypedescRequired() {
        String packagePath = "invalid_activity_typedesc_required";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 1,
                "Expected exactly 1 validation error for activity with required typedesc param. Diagnostics: "
                        + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_114);
    }

    @Test(groups = "invalid")
    public void testInvalidActivityParam() throws IOException {
        String packagePath = "invalid_activity_param";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for activity with non-anydata parameter");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_103);
        assertDiagnosticStartsAt(diagnosticResult, packagePath, WorkflowDiagnostic.WORKFLOW_103,
                30, "MyClass obj");
    }

    @Test(groups = "invalid")
    public void testInvalidActivityReturn() throws IOException {
        String packagePath = "invalid_activity_return";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for activity with non-anydata return type");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_104);
        assertDiagnosticStartsAt(diagnosticResult, packagePath, WorkflowDiagnostic.WORKFLOW_104,
                30, "MyClass|error");
    }

    @Test(groups = "invalid")
    public void testInvalidWorkflowParam() throws IOException {
        String packagePath = "invalid_process_param";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for workflow with non-anydata input parameter");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_101);
        assertDiagnosticStartsAt(diagnosticResult, packagePath, WorkflowDiagnostic.WORKFLOW_101,
                39, "InvalidInput input");
    }

    @Test(groups = "invalid")
    public void testInvalidWorkflowReturn() throws IOException {
        String packagePath = "invalid_process_return";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for workflow with non-anydata return type");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_105);
        assertDiagnosticStartsAt(diagnosticResult, packagePath, WorkflowDiagnostic.WORKFLOW_105,
                39, "InvalidResult|error");
    }

    @Test(groups = "invalid")
    public void testInvalidWorkflowEvents() throws IOException {
        String packagePath = "invalid_process_events";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for workflow with invalid events parameter type");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_102);
        assertDiagnosticStartsAt(diagnosticResult, packagePath, WorkflowDiagnostic.WORKFLOW_102,
                31, "string events");
    }

    @Test(groups = "invalid")
    public void testInvalidEventNonAnydataType() {
        String packagePath = "invalid_event_non_anydata_type";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for future<T> field with non-anydata constraint type");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_129);
    }

    @Test(groups = "invalid")
    public void testInvalidEventDeclaredError() {
        String packagePath = "invalid_event_declared_error";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 4,
                "Expected WORKFLOW_129 for the four events declared with error, not for the widened ones. "
                        + "Diagnostics: " + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_129);
    }

    @Test
    public void testImportedEventsRecordKeepsItsTypes() throws IOException {
        // The events record comes from another package, published to the test distribution's repository as a bala.
        Path balaRoot = DISTRIBUTION_PATH.resolve(Paths.get("repo", "bala", "test_samples"));
        Path cacheRoot = DISTRIBUTION_PATH.resolve(Paths.get("repo", "cache", "test_samples"));
        Path balaDir = Files.createTempDirectory("imported-events-bala");
        try {
            BuildProject library = BuildProject.load(getEnvironmentBuilder(),
                    RESOURCE_DIRECTORY.resolve("imported_events_lib"));
            PackageCompilation libraryCompilation = library.currentPackage().getCompilation();
            Assert.assertEquals(libraryCompilation.diagnosticResult().errorCount(), 0,
                    "The library compiles: " + getDiagnosticMessages(libraryCompilation.diagnosticResult()));
            JBallerinaBackend.from(libraryCompilation, JvmTarget.JAVA_21)
                    .emit(JBallerinaBackend.OutputType.BALA, balaDir);
            Path bala;
            try (Stream<Path> files = Files.list(balaDir)) {
                bala = files.filter(file -> file.toString().endsWith(".bala")).findFirst().orElseThrow();
            }
            unzip(bala, balaRoot.resolve(Paths.get("imported_events_lib", "0.1.0", "any")));

            DiagnosticResult result = getValidationDiagnosticResult("imported_events_consumer");
            String messages = getDiagnosticMessages(result);
            // Without the record's source the plugin keeps the types: the declared error of note is rejected,
            // and so are legal and finance, which the multiple wait widened (the documented limitation).
            Assert.assertEquals(result.errorCount(), 3, "Expected WORKFLOW_129 for note, legal and finance. "
                    + "Diagnostics: " + messages);
            for (String event : List.of("note", "legal", "finance")) {
                Assert.assertTrue(messages.contains("'" + event + "'"), event + " is reported: " + messages);
            }
            assertDiagnosticContains(result, WorkflowDiagnostic.WORKFLOW_129);
        } finally {
            deleteTree(balaRoot);
            deleteTree(cacheRoot);
            deleteTree(balaDir);
        }
    }

    private static void unzip(Path archive, Path destination) throws IOException {
        Path target = destination.normalize();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                Path out = target.resolve(entry.getName()).normalize();
                if (!out.startsWith(target)) {
                    throw new IOException("Bala entry outside the target: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    Files.copy(zip, out, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    @Test(groups = "valid")
    public void testValidEventAnydataTypes() {
        String packagePath = "valid_event_anydata_types";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for events record with anydata future<T> fields "
                        + "(boolean, int, string, json, xml, table). Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testWorkflowFunctionPeerRegistersAsAWorkflowPeer() {
        // ballerina-library#9319: a @workflow:Workflow function in `peers` is a tool that starts the
        // workflow, so its registration carries the kind; a peer agent's registration is unchanged.
        String packagePath = "valid_durable_agent_workflow_peer";
        DiagnosticResult validationResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(validationResult.errorCount(), 0,
                "Expected no errors for workflow function peers. Errors: " + getDiagnosticMessages(validationResult));
        BuildProject project = BuildProject.load(getEnvironmentBuilder(), RESOURCE_DIRECTORY.resolve(packagePath));
        DiagnosticResult declResult = project.currentPackage().runCodeGenAndModifyPlugins();
        Assert.assertEquals(declResult.errorCount(), 0,
                "Expected no declaration errors for workflow function peers. Errors: "
                        + getDiagnosticMessages(declResult));
        String generated = allSourcesOf(project);
        Assert.assertTrue(generated.contains("registerDurableAgentPeer(\"claimAgent\", \"departmentApproval\", "
                + "\"departmentApproval\", {\"description\": \"Asks one department to approve the claim.\"}, "
                + "kind = \"WORKFLOW\");"), "The workflow peer registers with its kind:\n" + generated);
        Assert.assertTrue(generated.contains("registerDurableAgentPeer(\"claimAgent\", \"archiveCase\", "
                + "\"archiveCase\", (), kind = \"WORKFLOW\");"),
                "A workflow peer without metadata still registers with its kind:\n" + generated);
        // A workflow from another module registers under its plain name, the name the peer is started by.
        Assert.assertTrue(generated.contains("registerDurableAgentPeer(\"claimAgent\", \"closeCase\", "
                + "\"closeCase\", (), kind = \"WORKFLOW\");"),
                "A qualified workflow reference registers as a workflow peer:\n" + generated);
        Assert.assertTrue(generated.contains("\\\"name\\\":\\\"closeCase\\\""),
                "The submodule's descriptor registers the workflow under its plain name:\n" + generated);
    }

    @Test(groups = "invalid")
    public void testInvalidWorkflowFunctionPeer() {
        String packagePath = "invalid_durable_agent_workflow_peer";
        DiagnosticResult diagnosticResult = getDiagnosticResult(packagePath);
        List<Diagnostic> plainFunction = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_171");
        Assert.assertEquals(plainFunction.size(), 1, "A plain function peer is rejected once. Got: "
                + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticLine(plainFunction.get(0), 40);
        assertMessageContains(plainFunction.get(0), "notifyDepartment");
        List<Diagnostic> allowedEvents = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_172");
        Assert.assertEquals(allowedEvents.size(), 1, "allowedEvents on a workflow peer is rejected once. Got: "
                + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticLine(allowedEvents.get(0), 41);
        assertMessageContains(allowedEvents.get(0), "departmentApproval");
    }

    @Test(groups = "invalid")
    public void testTaskInputTypeMustNotDeclareExcludedUsers() {
        // However the reserved field gets into the record it is rejected; look-alike audience names are not reserved.
        String packagePath = "invalid_durable_agent_task_input_reserved";
        DiagnosticResult diagnosticResult = getDiagnosticResult(packagePath);
        List<Diagnostic> reserved = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_173");
        Map<Integer, String> expected = new TreeMap<>(Map.of(
                61, "optionalField", 62, "requiredField", 63, "includedField", 64, "aliasField",
                65, "readonlyField"));
        Map<Integer, String> actual = new TreeMap<>();
        for (Diagnostic diagnostic : reserved) {
            assertMessageContains(diagnostic, "'excludedUsers'");
            int line = diagnostic.location().lineRange().startLine().line() + 1;
            actual.put(line, diagnostic.message().replaceAll(".*human task '([^']+)'.*", "$1"));
        }
        Assert.assertEquals(actual, expected, "Each reserved-field shape is rejected once, and only those. Got: "
                + getDiagnosticMessages(diagnosticResult));
        Assert.assertEquals(diagnosticResult.errorCount(), reserved.size(),
                "The fixture has no other errors. Got: " + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testCallActivityOnUnrelatedClient() {
        String packagePath = "valid_call_activity_unrelated_client";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for a callActivity remote method on a non-workflow client. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
        // The modifier stamps the context's steps with a stepId; a client's same-named method takes none.
        BuildProject project = BuildProject.load(getEnvironmentBuilder(), RESOURCE_DIRECTORY.resolve(packagePath));
        DiagnosticResult modified = project.currentPackage().runCodeGenAndModifyPlugins();
        Assert.assertEquals(modified.errorCount(), 0,
                "Expected the rewritten sources to compile. Errors: " + getDiagnosticMessages(modified));
        String rewritten = allSourcesOf(project);
        Assert.assertTrue(rewritten.contains("inbox->awaitHumanTask(\"review\")")
                && rewritten.contains("inbox->runChildWorkflow(review)")
                && rewritten.contains("recorder->callActivity(count)"),
                "A client's same-named remote methods must not be stamped with a stepId:\n" + rewritten);
    }

    @Test(groups = "invalid")
    public void testInvalidCallActivityNoAnnotation() {
        String packagePath = "invalid_call_activity_no_annotation";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for callActivity with non-activity function");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_107);
    }

    @Test(groups = "invalid")
    public void testInvalidDirectActivityCall() {
        String packagePath = "invalid_direct_activity_call";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for direct @Activity function call in @Workflow function");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_108);
    }

    @Test(groups = "invalid")
    public void testInvalidCallActivityMissingParam() {
        String packagePath = "invalid_call_activity_missing_param";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for callActivity with missing required parameter");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_109);
    }

    @Test(groups = "invalid")
    public void testInvalidNoArgActivityWithRequiredParams() {
        String packagePath = "invalid_no_arg_activity_with_required_params";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for callActivity with empty args when activity requires parameters");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_109);
    }

    @Test(groups = "invalid")
    public void testInvalidCallActivityExtraParam() {
        String packagePath = "invalid_call_activity_extra_param";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for callActivity with extra parameter");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_110);
    }

    @Test(groups = "invalid")
    public void testInvalidCallActivityReturnType() {
        String packagePath = "invalid_call_activity_return_type";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 2,
                "Expected one error per callActivity call whose contextually expected type is "
                        + "incompatible with the activity return type. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_137);
    }

    @Test(groups = "valid")
    public void testValidCallActivityReturnType() {
        String packagePath = "valid_call_activity_return_type";
        DiagnosticResult diagnosticResult = getDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for callActivity calls with compatible expected types. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidCallActivityRestParams() {
        String packagePath = "invalid_call_activity_rest_params";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for callActivity with activity having rest parameters");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_111);
    }

    @Test(groups = "invalid")
    public void testInvalidCallActivityClientArgNonReference() {
        String packagePath = "invalid_call_activity_client_non_reference";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 3,
                "Expected exactly 3 validation errors for non-reference client argument. Diagnostics: "
                        + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_124);
    }

    @Test(groups = "invalid")
    public void testInvalidCallActivityClientArgNotModuleFinal() {
        String packagePath = "invalid_call_activity_client_not_module_final";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 1,
            "Expected exactly 1 validation error for client argument that is not module-level final/configurable."
                        + " Diagnostics: " + getDiagnosticMessages(diagnosticResult));
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_125);
    }

    @Test(groups = "valid")
    public void testValidWaitMultiple() {
        String packagePath = "valid_wait_multiple";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for wait { ... } on events, alone and in a loop. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidAwaitTyped() {
        String packagePath = "valid_wait_for_data_typed";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for valid typed ctx->await usage. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidAwaitUnionAndBinding() {
        // ctx->await uses `typedesc<anydata|error|(anydata|error)[]> T = <>` returning `T`, so the result
        // can be captured as `[..]|error` without a forced `check`, destructured via a tuple-binding
        // pattern, and use per-position error members (`[A|error, B|error]`).
        String packagePath = "valid_await_union_and_binding";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for ctx->await union-LHS, tuple-binding and per-position-error patterns. "
                        + "Errors: " + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitPerPositionErrorMismatch() {
        // The widened typedesc constraint admits per-position error tuples, so the compiler plugin must
        // still validate that each position matches its future's inner type (WORKFLOW_117).
        String packagePath = "invalid_await_per_position_error_mismatch";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        // The fixture swaps both tuple members, so both positions must be validated.
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_117");
        Assert.assertEquals(diags.size(), 2, "Expected 2 WORKFLOW_117 errors (both positions swapped)");
        assertMessageContains(diags.get(0), "position 0");
        assertMessageContains(diags.get(1), "position 1");
    }

    @Test(groups = "valid")
    public void testValidAwaitWithTimeout() {
        String packagePath = "valid_await_with_timeout";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for ctx->await with timeout parameter. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidCallHumanTaskWithTimeout() {
        String packagePath = "valid_timeout";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for awaitHumanTask with time:Duration timeout field. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidCallHumanTaskTimeoutNoValue() {
        String packagePath = "invalid_timeout_no_value";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 1,
                "Expected exactly one type error for awaitHumanTask with int literal 30 as timeout "
                        + "(not assignable to time:Duration?). Got: " + getDiagnosticMessages(diagnosticResult));
        Assert.assertTrue(getDiagnosticMessages(diagnosticResult).contains("Duration?"),
                "Expected timeout type incompatibility in diagnostics: " + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidCallHumanTaskTimeoutNotDuration() {
        String packagePath = "invalid_timeout_not_future";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 1,
                "Expected exactly one type error for awaitHumanTask with future<int> passed as timeout "
                        + "(not assignable to time:Duration?). Got: " + getDiagnosticMessages(diagnosticResult));
        Assert.assertTrue(getDiagnosticMessages(diagnosticResult).contains("Duration?"),
                "Expected timeout type incompatibility in diagnostics: " + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidCallHumanTaskTimeoutStringValue() {
        String packagePath = "invalid_timeout_string_value";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 1,
                "Expected exactly one type error for awaitHumanTask with string value passed as timeout "
                        + "(not assignable to time:Duration?). Got: " + getDiagnosticMessages(diagnosticResult));
        Assert.assertTrue(getDiagnosticMessages(diagnosticResult).contains("Duration?"),
                "Expected timeout type incompatibility in diagnostics: " + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitNotFromEvents() {
        String packagePath = "invalid_wait_for_data_not_from_events";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for ctx->await futures not from events parameter");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_116);
    }

    @Test(groups = "invalid")
    public void testInvalidWorkflowWithWorker() {
        String packagePath = "invalid_workflow_worker";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for named worker declaration inside @Workflow function");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_118);
    }

    @Test(groups = "invalid")
    public void testInvalidWorkflowWithFork() {
        String packagePath = "invalid_workflow_fork";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for fork statement inside @Workflow function");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_119);
    }

    @Test(groups = "invalid")
    public void testInvalidWorkflowWithStart() {
        String packagePath = "invalid_workflow_start";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for start action inside @Workflow function");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_120);
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitScalarTypeMismatch() {
        String packagePath = "invalid_await_scalar_type_mismatch";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for scalar type mismatch in ctx->await with single future");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_121);
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitScalarMultiFuture() {
        String packagePath = "invalid_await_scalar_multi_future";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for scalar type used with multiple futures in ctx->await");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_122);
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitPrimitiveTypeMismatch() {
        String packagePath = "invalid_await_primitive_type_mismatch";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for string result from future<int>");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_121);
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitRecordMismatch() {
        String packagePath = "invalid_await_record_mismatch";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for ApprovalDecision result from future<PaymentInfo>");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_121);
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitTupleSwapped() {
        String packagePath = "invalid_await_tuple_swapped";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_117");
        Assert.assertEquals(diags.size(), 2, "Expected 2 WORKFLOW_117 errors (both positions swapped)");
        // Errors should point at LHS tuple type members on line 43
        for (Diagnostic d : diags) {
            assertDiagnosticLine(d, 43);
            assertMessageContains(d, "Return type mismatch");
        }
        assertMessageContains(diags.get(0), "position 0");
        assertMessageContains(diags.get(1), "position 1");
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitTupleWrongMember() {
        String packagePath = "invalid_await_tuple_wrong_member";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_117");
        // Only position 1 is wrong (AuditDecision vs ComplianceDecision)
        Assert.assertEquals(diags.size(), 1, "Expected 1 WORKFLOW_117 error at position 1");
        assertDiagnosticLine(diags.get(0), 48);
        assertMessageContains(diags.get(0), "position 1");
        assertMessageContains(diags.get(0), "Return type mismatch");
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitScalarThreeFutures() {
        String packagePath = "invalid_await_scalar_three_futures";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for boolean scalar type used with 3 futures");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_122);
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitPartialNotNilable() {
        String packagePath = "invalid_await_partial_not_nilable";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_123");
        Assert.assertEquals(diags.size(), 3, "Expected 3 WORKFLOW_123 errors (one per non-nilable member)");
        // All errors should point at the LHS tuple type on line 45
        for (Diagnostic d : diags) {
            assertDiagnosticLine(d, 45);
        }
        // Verify messages contain position index and minCount/futureCount info
        assertMessageContains(diags.get(0), "position 0");
        assertMessageContains(diags.get(1), "position 1");
        assertMessageContains(diags.get(2), "position 2");
        for (Diagnostic d : diags) {
            assertMessageContains(d, "minCount (2)");
            assertMessageContains(d, "futures (3)");
            assertMessageContains(d, "nilable");
        }
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitPartialNamedMinCount() {
        String packagePath = "invalid_await_partial_named_mincount";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_123");
        Assert.assertEquals(diags.size(), 2, "Expected 2 WORKFLOW_123 errors");
        for (Diagnostic d : diags) {
            assertDiagnosticLine(d, 39);
            assertMessageContains(d, "minCount (1)");
            assertMessageContains(d, "futures (2)");
        }
        assertMessageContains(diags.get(0), "position 0");
        assertMessageContains(diags.get(1), "position 1");
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitPartialMixedNilable() {
        String packagePath = "invalid_await_partial_mixed_nilable";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_123");
        // Position 0 is nilable (ApprovalDecision?), so only positions 1 and 2 should error
        Assert.assertEquals(diags.size(), 2, "Expected 2 WORKFLOW_123 errors (positions 1 and 2 only)");
        for (Diagnostic d : diags) {
            assertDiagnosticLine(d, 46);
            assertMessageContains(d, "minCount (1)");
            assertMessageContains(d, "futures (3)");
        }
        assertMessageContains(diags.get(0), "position 1");
        assertMessageContains(diags.get(1), "position 2");
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitPartialNoBinding() {
        String packagePath = "invalid_await_partial_no_binding";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_123");
        Assert.assertEquals(diags.size(), 2, "Expected 2 WORKFLOW_123 errors");
        for (Diagnostic d : diags) {
            assertDiagnosticLine(d, 44);
            assertMessageContains(d, "minCount (1)");
            assertMessageContains(d, "futures (2)");
        }
        assertMessageContains(diags.get(0), "position 0");
        assertMessageContains(diags.get(1), "position 1");
    }

    @Test(groups = "invalid")
    public void testInvalidAwaitPartialTwoFutures() {
        String packagePath = "invalid_await_partial_two_futures";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_123");
        Assert.assertEquals(diags.size(), 2, "Expected 2 WORKFLOW_123 errors");
        for (Diagnostic d : diags) {
            assertDiagnosticLine(d, 43);
            assertMessageContains(d, "minCount (1)");
            assertMessageContains(d, "futures (2)");
        }
        assertMessageContains(diags.get(0), "position 0");
        assertMessageContains(diags.get(1), "position 1");
    }

    @Test(groups = "valid")
    public void testValidAwaitPartialNilableNoBinding() {
        String packagePath = "valid_await_partial_nilable_no_binding";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for nilable tuple without binding pattern. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidAwaitPartialNamedMinCount() {
        String packagePath = "valid_await_partial_named_mincount";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for nilable tuple with named minCount arg. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidAwaitMinCountEqualsFutures() {
        String packagePath = "valid_await_mincount_equals_futures";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors when minCount equals future count (non-nilable is fine). Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidAwaitPartialMixedTypes() {
        String packagePath = "valid_await_partial_mixed_types";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for partial wait with mixed types, all nilable. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidAwaitOptionalFutures() {
        // Regression test: futures whose inner type is itself optional (future<int?>,
        // future<string?>) must be accepted when matched against the same optional
        // tuple member type ([int?, string?]).  With minCount = 1 < 2 futures the
        // WORKFLOW_123 nilable check passes (int? and string? are both nilable), and
        // the WORKFLOW_117 subtype check must also pass because int? subtypeOf int?.
        String packagePath = "valid_await_optional_futures";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for ctx->await with future<int?>/future<string?> "
                        + "matched against [int?, string?]. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    // ===== workflow:run input validation =====

    @Test(groups = "valid")
    public void testValidRunWithAnydataInput() {
        // Any anydata subtype (string, int, record, mapping constructor) is a valid
        // workflow input and must be accepted by workflow:run without diagnostics.
        String packagePath = "valid_run_anydata_input";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for workflow:run with anydata inputs (string/int/record). Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidRunInputTypeMismatch() {
        String packagePath = "invalid_run_input_type_mismatch";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_131");
        Assert.assertEquals(diags.size(), 4,
                "Expected 4 WORKFLOW_131 errors for mismatched workflow:run input types "
                        + "(string/int/nil/mapping against incompatible declared types). Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidRunInputNotAccepted() {
        String packagePath = "invalid_run_input_not_accepted";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for workflow:run input to a no-input workflow");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_132);
    }

    @Test(groups = "invalid")
    public void testInvalidRunWithNonWorkflowFunction() {
        String packagePath = "invalid_run_not_workflow_function";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for workflow:run with a non-@Workflow function");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_130);
    }

    // ===== child workflow composition validation =====

    @Test(groups = "valid")
    public void testValidChildWorkflowComposition() {
        // runChildWorkflow/getChildWorkflowResult/waitForChildWorkflow/callWorkflow/
        // sendDataToChildWorkflow used correctly inside a workflow produce no diagnostics.
        String packagePath = "valid_child_workflow_composition";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for valid child-workflow composition. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidRunInsideWorkflow() {
        // workflow:run and workflow:sendData are client verbs; inside a workflow body the
        // child-workflow context methods must be used instead.
        String packagePath = "invalid_run_inside_workflow";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_138");
        Assert.assertEquals(diags.size(), 2,
                "Expected 2 WORKFLOW_138 errors (workflow:run and workflow:sendData inside a "
                        + "workflow body). Errors: " + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidChildWorkflowTarget() {
        String packagePath = "invalid_child_workflow_target";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_139");
        Assert.assertEquals(diags.size(), 2,
                "Expected 2 WORKFLOW_139 errors (runChildWorkflow with a plain function and "
                        + "callWorkflow with an @Activity function). Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidChildWorkflowInput() {
        String packagePath = "invalid_child_workflow_input";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation errors for child workflow input mismatches");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_140);
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_141);
        // The omitted-input case reports WORKFLOW_140 with '()' as the found type.
        List<Diagnostic> mismatches = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_140");
        Assert.assertEquals(mismatches.size(), 2,
                "Expected the int-input and omitted-input mismatches. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    // ===== workflow:sendData event name and data type validation =====

    @Test(groups = "invalid")
    public void testInvalidSendDataUnknownEventName() {
        String packagePath = "invalid_send_data_unknown_event";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for sendData with an unknown event name");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_134);
    }

    @Test(groups = "invalid")
    public void testInvalidSendDataTypeMismatch() {
        String packagePath = "invalid_send_data_type_mismatch";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for sendData with a mismatched data type");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_135);
    }

    @Test(groups = "invalid")
    public void testInvalidSendDataToWorkflowWithoutEvents() {
        String packagePath = "invalid_send_data_no_events";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for sendData targeting a workflow without events");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_133);
    }

    // ===== Mandatory workflow:Context validation =====

    @Test(groups = "invalid")
    public void testInvalidWorkflowMissingContext() {
        String packagePath = "invalid_workflow_missing_context";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_100");
        Assert.assertEquals(diags.size(), 3,
                "Expected 3 WORKFLOW_100 errors for @Workflow functions without a leading "
                        + "workflow:Context parameter. Errors: " + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidDirectWorkflowFunctionCall() {
        String packagePath = "invalid_direct_workflow_call";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertTrue(diagnosticResult.errorCount() > 0,
                "Expected validation error for a direct call to a @Workflow function");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_136);
    }

    /**
     * Get diagnostic result for the given package path.
     * Uses runCodeGenAndModifyPlugins() to run the code modifier.
     *
     * @param packagePath the relative path to the test package
     * @return the diagnostic result
     */
    private DiagnosticResult getDiagnosticResult(String packagePath) {
        Path projectDirPath = RESOURCE_DIRECTORY.resolve(packagePath);
        BuildProject project = BuildProject.load(getEnvironmentBuilder(), projectDirPath);
        return project.currentPackage().runCodeGenAndModifyPlugins();
    }

    /**
     * Get diagnostic result for validation tests.
     * Runs the full compilation to get all diagnostics including CodeAnalyzer validation.
     *
     * @param packagePath the relative path to the test package
     * @return the diagnostic result
     */
    private DiagnosticResult getValidationDiagnosticResult(String packagePath) {
        Path projectDirPath = RESOURCE_DIRECTORY.resolve(packagePath);
        BuildProject project = BuildProject.load(getEnvironmentBuilder(), projectDirPath);
        // Get compilation diagnostics which include CodeAnalyzer results
        return project.currentPackage().getCompilation().diagnosticResult();
    }

    /**
     * Get the project environment builder with Ballerina home set.
     *
     * @return the project environment builder
     */
    private static ProjectEnvironmentBuilder getEnvironmentBuilder() {
        Environment environment = EnvironmentBuilder.getBuilder().setBallerinaHome(DISTRIBUTION_PATH).build();
        return ProjectEnvironmentBuilder.getBuilder(environment);
    }

    /**
     * Get all diagnostic messages as a single string for debugging.
     *
     * @param diagnosticResult the diagnostic result
     * @return a string containing all diagnostic messages
     */
    private String getDiagnosticMessages(DiagnosticResult diagnosticResult) {
        StringBuilder messages = new StringBuilder();
        for (Diagnostic diagnostic : diagnosticResult.diagnostics()) {
            // The file is named as well as the position. A diagnostic these tests did not
            // expect usually comes from somewhere other than the package under test — a
            // dependency recompiled from source, say — and "at 747:13" alone cannot say
            // where, which is exactly the case that is hard to diagnose from CI output.
            messages.append("\n").append(diagnostic.diagnosticInfo().severity())
                    .append(" [").append(diagnostic.diagnosticInfo().code()).append("]")
                    .append(": ").append(diagnostic.message())
                    .append(" at ").append(diagnostic.location().lineRange().fileName())
                    .append(":").append(diagnostic.location().lineRange().startLine().line() + 1)
                    .append(":").append(diagnostic.location().lineRange().startLine().offset() + 1);
        }
        return messages.toString();
    }

    /**
     * Assert that the diagnostic result contains a diagnostic with the given code.
     *
     * @param diagnosticResult the diagnostic result
     * @param expectedDiagnostic the expected diagnostic enum
     */
    private void assertDiagnosticContains(DiagnosticResult diagnosticResult, WorkflowDiagnostic expectedDiagnostic) {
        assertDiagnosticContains(diagnosticResult, expectedDiagnostic.getCode());
    }

    /**
     * Assert that the diagnostic result contains a diagnostic with the given code.
     *
     * @param diagnosticResult the diagnostic result
     * @param expectedCode the expected diagnostic code
     */
    private void assertDiagnosticContains(DiagnosticResult diagnosticResult, String expectedCode) {
        boolean found = false;
        for (Diagnostic diagnostic : diagnosticResult.diagnostics()) {
            if (diagnostic.diagnosticInfo().code().equals(expectedCode)) {
                found = true;
                break;
            }
        }
        Assert.assertTrue(found, "Expected diagnostic with code " + expectedCode + ". Got: "
                + getDiagnosticMessages(diagnosticResult));
    }

    /**
     * Get all diagnostics with the given code.
     *
     * @param diagnosticResult the diagnostic result
     * @param code the diagnostic code
     * @return list of matching diagnostics
     */
    private List<Diagnostic> getDiagnosticsWithCode(DiagnosticResult diagnosticResult, String code) {
        List<Diagnostic> matching = new ArrayList<>();
        for (Diagnostic diagnostic : diagnosticResult.diagnostics()) {
            if (diagnostic.diagnosticInfo().code().equals(code)) {
                matching.add(diagnostic);
            }
        }
        return matching;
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

    // Signature diagnostics sit on the offending parameter or return type, not on the function name.
    private void assertDiagnosticStartsAt(DiagnosticResult diagnosticResult, String packagePath,
                                          WorkflowDiagnostic expected, int line, String text) throws IOException {
        List<Diagnostic> diagnostics = getDiagnosticsWithCode(diagnosticResult, expected.getCode());
        Assert.assertEquals(diagnostics.size(), 1, getDiagnosticMessages(diagnosticResult));
        Diagnostic diagnostic = diagnostics.get(0);
        String sourceLine = Files.readAllLines(RESOURCE_DIRECTORY.resolve(packagePath).resolve("main.bal"))
                .get(line - 1);
        assertDiagnosticLine(diagnostic, line);
        Assert.assertEquals(diagnostic.location().lineRange().startLine().offset(), sourceLine.indexOf(text),
                expected.getCode() + " should start at '" + text + "' in: " + sourceLine);
    }

    /**
     * Assert that a diagnostic has the expected line number (1-based).
     *
     * @param diagnostic the diagnostic
     * @param expectedLine the expected 1-based line number
     */
    private void assertDiagnosticLine(Diagnostic diagnostic, int expectedLine) {
        int actualLine = diagnostic.location().lineRange().startLine().line() + 1;
        Assert.assertEquals(actualLine, expectedLine,
                "Diagnostic '" + diagnostic.diagnosticInfo().code() + "' expected at line "
                        + expectedLine + " but found at line " + actualLine
                        + ". Message: " + diagnostic.message());
    }

    /**
     * Assert that a diagnostic message contains the given substring.
     *
     * @param diagnostic the diagnostic
     * @param substring the expected substring
     */
    private void assertMessageContains(Diagnostic diagnostic, String substring) {
        Assert.assertTrue(diagnostic.message().contains(substring),
                "Expected message to contain '" + substring + "' but got: " + diagnostic.message());
    }

    // ===== direct-AI-call validation (WORKFLOW_148) =====
    //
    // These fixtures deliberately do NOT import ballerina/ai: the ai compiler
    // plugin needs swagger-core, which is not on the BuildProject test harness
    // classpath (it works under a real `bal build`). Validation of the workflow
    // diagnostics and the tool-registration codegen needs only ballerina/workflow.
    // End-to-end runs with a real ai:ModelProvider are covered by the package unit
    // tests and the integration test / example.

                    @Test(groups = "invalid")
    public void testInvalidDirectAiCall() {
        // Direct model-provider/agent calls inside a @Workflow body are non-deterministic;
        // the same calls wrapped in @workflow:Activity functions are valid.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("invalid_direct_ai_call");
        List<Diagnostic> aiCallDiags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_148");
        Assert.assertEquals(aiCallDiags.size(), 2,
                "Expected exactly the two direct AI calls inside the workflow to be flagged. Got: "
                        + getDiagnosticMessages(diagnosticResult));
    }

            // ===== object-model durable agent declaration test cases =====

    @Test(groups = "valid")
    public void testValidDurableAgentObject() {
        // A module-level `final workflow:DurableAgent x = new ({...})` with activities
        // (bare + decl form), an @ai:AgentTool, events, and human tasks compiles cleanly,
        // including the generated module-init registration.
        DiagnosticResult diagnosticResult = getDiagnosticResult("valid_durable_agent_object");
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for a valid object-model durable agent. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidDurableAgentToolDecls() {
        // The `tools` capability accepts every declared shape: a bare @ai:AgentTool function,
        // ToolDecl mappings gating a function or an ai:ToolConfig (requiresApproval/userRoles
        // forwarded as named registration arguments), and toolkit/config variable references.
        DiagnosticResult diagnosticResult = getDiagnosticResult("valid_durable_agent_tool_decls");
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for declared agent tools in all shapes. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidDurableAgentExplicitNew() {
        // The explicit `check new workflow:DurableAgent({...})` constructor form must be
        // recognized and registered the same as the implicit `check new ({...})` form.
        DiagnosticResult diagnosticResult = getDiagnosticResult("valid_durable_agent_explicit_new");
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for an explicitly constructed durable agent. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidDurableAgentMetadataKeys() {
        // Declaration metadata is re-emitted as source for the generated registration, so a key
        // that is not a plain identifier has to survive the round trip: a peer's `'wait` (a
        // keyword, which emitted bare parses as the wait action) and a string-literal key
        // carrying escapes (which double if the key is unquoted and escaped again). Either one
        // fails as a parse error in generated source the author never wrote.
        DiagnosticResult diagnosticResult = getDiagnosticResult("valid_durable_agent_meta_keys");
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for declaration metadata keyed by a keyword or a string "
                        + "literal. Errors: " + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentNotFinal() {
        DiagnosticResult diagnosticResult = getDiagnosticResult("invalid_durable_agent_not_final");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_149);
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentLocalDeclaration() {
        DiagnosticResult diagnosticResult = getDiagnosticResult("invalid_durable_agent_local");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_149);
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentFactoryInit() {
        // A factory-call initializer hides the config from the compiler: without the
        // WORKFLOW_151 error the agent would compile cleanly, never be registered at
        // module init, and fail at runtime on its first run().
        DiagnosticResult diagnosticResult = getDiagnosticResult("invalid_durable_agent_factory_init");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_151);
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentNamedArgs() {
        // Named constructor arguments are legal Ballerina against init(*DurableAgentConfig)
        // but are not the inline mapping form the registration generator reads.
        DiagnosticResult diagnosticResult = getDiagnosticResult("invalid_durable_agent_named_args");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_151);
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentWildcardBinding() {
        // A wildcard binding has no stable variable name to register the agent under.
        DiagnosticResult diagnosticResult = getDiagnosticResult("invalid_durable_agent_wildcard_binding");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_151);
    }

    @Test(groups = "valid")
    public void testDurableAgentShorthandFieldsRegister() {
        // ballerina-library#9378: a shorthand field ('{model}') is the variable of the same name, so the
        // agent registers as it would with 'model: model'. Before the fix it compiled and was never
        // registered, failing its first run().
        String packagePath = "valid_durable_agent_shorthand";
        DiagnosticResult validationResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(validationResult.errorCount(), 0,
                "Expected no errors for shorthand fields. Errors: " + getDiagnosticMessages(validationResult));
        BuildProject project = BuildProject.load(getEnvironmentBuilder(), RESOURCE_DIRECTORY.resolve(packagePath));
        DiagnosticResult declResult = project.currentPackage().runCodeGenAndModifyPlugins();
        Assert.assertEquals(declResult.errorCount(), 0,
                "Expected the generated registration to compile. Errors: " + getDiagnosticMessages(declResult));
        String generated = allSourcesOf(project);
        Assert.assertTrue(generated.contains("registerDurableAgentDecl(\"shorthandAgent\", model, systemPrompt, "
                + "maxIter, json, resultType, (), 50);"), "The agent registers from its shorthand fields:\n"
                + generated);
        Assert.assertTrue(generated.contains("registerDurableAgentActivity(\"shorthandAgent\", \"activity\", "
                + "activity, {\"description\": description}, ());"),
                "A shorthand activity declaration registers:\n" + generated);
        Assert.assertTrue(generated.contains("registerDurableAgentEvent(\"shorthandAgent\", \"chat\", request, (), "
                + "\"MULTI_EVENT\");"), "A shorthand event request type registers:\n" + generated);
        Assert.assertTrue(generated.contains("registerDurableAgentHumanTask(\"shorthandAgent\", \"signoff\", "
                + "{\"userRoles\": [\"MANAGER\"]}, resultType, ());"),
                "A shorthand human task result type registers:\n" + generated);
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentCapabilityVariable() {
        // Capabilities held in a variable cannot be registered from the declaration.
        DiagnosticResult diagnosticResult = getDiagnosticResult("invalid_durable_agent_capability_variable");
        long count = diagnosticResult.diagnostics().stream()
                .filter(d -> d.diagnosticInfo().code().equals(WorkflowDiagnostic.WORKFLOW_174.getCode())).count();
        Assert.assertEquals(count, 2, "Expected 'activities' and the 'chat' event to be reported. Diagnostics: "
                + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentConfigSpread() {
        // A spread brings in fields, the model and system prompt here, that the registration cannot read.
        DiagnosticResult diagnosticResult = getDiagnosticResult("invalid_durable_agent_config_spread");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_175);
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentAliasNotFinal() {
        // Detection is semantic: a DurableAgent declared through a type alias is still
        // subject to the placement rules and cannot silently escape them.
        DiagnosticResult diagnosticResult = getDiagnosticResult("invalid_durable_agent_alias_not_final");
        assertDiagnosticContains(diagnosticResult, WorkflowDiagnostic.WORKFLOW_149);
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentSendDataChannels() {
        // sendData call sites are validated against the agent's declared channels:
        // an undeclared channel is WORKFLOW_152; keeping the correlation token of a
        // one-way channel (no response type) is WORKFLOW_153.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("invalid_durable_agent_send_data");
        // Two undeclared channels (positional + named-argument form) and two kept one-way
        // tokens (direct + through a type alias); the discarded sends stay clean.
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_152").size(), 2,
                "Both undeclared-channel sends should be flagged. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_153").size(), 2,
                "Both kept one-way tokens should be flagged. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
        Assert.assertEquals(diagnosticResult.errorCount(), 4,
                "Exactly the four misuses should be flagged. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidDurableAgentMapCapabilities() {
        // The mapping form of events/humanTasks: keys are the names, constant by construction.
        // Channels declared this way drive sendData validation (declared channels, typed
        // payloads, one-way token discard) exactly as the array form did — with no
        // deprecation warning, since this IS the primary form.
        DiagnosticResult validationResult = getValidationDiagnosticResult("valid_durable_agent_map_capabilities");
        Assert.assertEquals(validationResult.errorCount(), 0,
                "Expected no errors for the mapping-form call sites. Errors: "
                        + getDiagnosticMessages(validationResult));
        // The declaration-side diagnostics (deprecation, computed keys, callbackChannel) run
        // in the code-modify phase.
        DiagnosticResult declResult = getDiagnosticResult("valid_durable_agent_map_capabilities");
        Assert.assertEquals(declResult.errorCount(), 0,
                "Expected no declaration errors for the mapping form. Errors: "
                        + getDiagnosticMessages(declResult));
        Assert.assertEquals(getDiagnosticsWithCode(declResult, "WORKFLOW_159").size(), 0,
                "The mapping form must not be flagged as deprecated. Diagnostics: "
                        + getDiagnosticMessages(declResult));
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentSendDataPayload() {
        // The data argument of sendData must fit the channel's declared request type — the
        // sendData counterpart of run's WORKFLOW_154: a mistyped scalar, a scalar where a
        // record is declared, an unknown field, a missing required field (the defaulted one
        // is not demanded), a mistyped field, and the named-argument form.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("invalid_durable_agent_send_data_payload");
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_158").size(), 6,
                "All six sendData payload misuses should be flagged. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
        Assert.assertEquals(diagnosticResult.errorCount(), 6,
                "Exactly the six misuses should be flagged. Errors: "
                        + getDiagnosticMessages(diagnosticResult));

        String allMessages = getDiagnosticMessages(diagnosticResult);
        Assert.assertTrue(allMessages.contains("data-event channel 'orders' of durable agent 'orderAgent'"),
                "The channel and agent should be named. Errors: " + allMessages);
        Assert.assertTrue(allMessages.contains("has no field 'quantity'"),
                "The unknown field should be named. Errors: " + allMessages);
        Assert.assertTrue(allMessages.contains("requires the field 'qty'"),
                "The missing required field should be named — and only it, 'note' has a default. "
                        + "Errors: " + allMessages);
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentGateFields() {
        // requiresApproval and userRoles are gone from ActivityDecl and ToolDecl alike; each
        // occurrence names approvalPolicy as its replacement instead of being ignored.
        DiagnosticResult diagnosticResult = getDiagnosticResult("invalid_durable_agent_gate_fields");
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_163").size(), 3,
                "Each removed gate field should be flagged. Errors: " + getDiagnosticMessages(diagnosticResult));
        Assert.assertTrue(getDiagnosticMessages(diagnosticResult).contains("approvalPolicy"),
                "The replacement should be named. Errors: " + getDiagnosticMessages(diagnosticResult));
        Assert.assertEquals(diagnosticResult.errorCount(), 3,
                "Only the removed fields should be flagged. Errors: " + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentMapNames() {
        // A computed key in the mapping form has no static name (WORKFLOW_156, for a channel
        // and a human task alike), and a peer written against the 0.9 fields — name, 'wait,
        // callbackChannel — is rejected field by field (WORKFLOW_163) rather than ignored.
        DiagnosticResult diagnosticResult = getDiagnosticResult("invalid_durable_agent_map_names");
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_156").size(), 2,
                "Both computed keys should be flagged. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_163").size(), 3,
                "Each removed peer field should be flagged. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
        Assert.assertEquals(diagnosticResult.errorCount(), 5,
                "Exactly the five declaration misuses should be flagged. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

@Test(groups = "valid")
    public void testValidDurableAgentRunInput() {
        // Query-only runs, matching typed payloads (positional, named, and shorthand),
        // complete inline constructors including nested records, list/map/fixed-array/readonly
        // input types, a builtin inputType, a spread payload, the open json default taking any
        // shape, and explicit nil all compile clean.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("valid_durable_agent_run_input");
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors for valid run inputs. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentRunInput() {
        // A payload for a query-only agent, two mistyped payloads (positional and named), a
        // list where a record is declared, and — the cases an inline constructor used to slip
        // past — an unknown field, missing required fields, a mistyped field, an unknown and a
        // missing field one level down, a bad array member, tuple arity/member mismatches, a
        // builtin inputType, a readonly intersection, fixed-array arity, and the two fields a
        // spread does not excuse.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("invalid_durable_agent_run_input");
        List<Diagnostic> runInputErrors = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_154");
        Assert.assertEquals(runInputErrors.size(), 17,
                "All seventeen run-input misuses should be flagged. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
        Assert.assertEquals(diagnosticResult.errorCount(), 17,
                "Exactly the seventeen misuses should be flagged. Errors: "
                        + getDiagnosticMessages(diagnosticResult));

        // The message must say what is wrong with the payload, not just that it is wrong — and
        // it must keep the quotes that tell an identifier apart from the prose around it.
        String allMessages = getDiagnosticMessages(diagnosticResult);
        Assert.assertTrue(allMessages.contains("takes no input payload"),
                "The query-only agent should be named as taking no payload. Errors: " + allMessages);
        Assert.assertTrue(allMessages.contains("has no field 'quantity'"),
                "The unknown field should be named. Errors: " + allMessages);
        Assert.assertTrue(allMessages.contains("has no field 'shipTo.country'"),
                "A nested unknown field should be named with its path. Errors: " + allMessages);
        Assert.assertTrue(allMessages.contains("requires the fields 'qty' and 'shipTo'"),
                "Both missing required fields should be named. Errors: " + allMessages);
        Assert.assertTrue(allMessages.contains("'qty' expects 'int', but the payload gives 'string'"),
                "A mistyped field should name both types. Errors: " + allMessages);
        Assert.assertTrue(allMessages.contains("expects 2 members, but 3 were given"),
                "A tuple arity mismatch should report both counts. Errors: " + allMessages);
        Assert.assertTrue(allMessages.contains("expects 3 members, but 4 were given"),
                "A fixed-length array arity mismatch should report both counts. Errors: " + allMessages);
    }

    @Test(groups = "valid")
    public void testValidRunWithId() {
        // runWithId puts the id second and the input third, positionally or by name, with
        // either policy; every form must pass the input check that run's does.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("valid_run_with_id");
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "runWithId calls with matching inputs must compile. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "invalid")
    public void testInvalidRunWithId() {
        // The run checks apply at the shifted input position, plus the id's own check: a
        // literal that the runtime would refuse is a compile error.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("invalid_run_with_id");
        String messages = getDiagnosticMessages(diagnosticResult);
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_138").size(), 1,
                "runWithId inside a workflow body. Errors: " + messages);
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_130").size(), 1,
                "a non-workflow target. Errors: " + messages);
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_131").size(), 1,
                "a mistyped input at the third position. Errors: " + messages);
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_132").size(), 1,
                "an input for a no-input workflow. Errors: " + messages);
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_166").size(), 6,
                "blank, escaped-blank, reserved-prefix, over-long and over-long-in-bytes ids, plus the agent's "
                        + "blank id. Errors: " + messages);
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_154").size(), 1,
                "the agent's mistyped payload at the third position. Errors: " + messages);
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_170").size(), 1,
                "an agent's runWithId inside a workflow body. Errors: " + messages);
        Assert.assertEquals(diagnosticResult.errorCount(), 12,
                "Exactly the twelve misuses should be flagged. Errors: " + messages);
        Assert.assertTrue(messages.contains("'workflow:runWithId'"),
                "The run messages name the function that was called: " + messages);
        Assert.assertTrue(messages.contains("reserved") && messages.contains("blank")
                && messages.contains("255") && messages.contains("256 bytes"),
                "Each id refusal says why, and the length is counted in bytes: " + messages);
    }

    @Test(groups = "invalid")
    public void testInvalidResultReads() {
        // The client-side reads: refused inside a workflow body, a negative literal wait bound
        // is an error, and `check` straight on a non-blocking read in a resource or remote
        // function is the anti-pattern warning — while a tested read, a bounded wait and a
        // plain script's `check` pass.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("invalid_result_reads");
        String messages = getDiagnosticMessages(diagnosticResult);
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_167").size(), 4,
                "getResult, waitForResult and getStatus inside a workflow, plus the agent's getStatus. Diagnostics: "
                        + messages);
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_168").size(), 4,
                "a negative field on each literal bound, parenthesised and field-held agent included. "
                        + "Diagnostics: " + messages);
        Assert.assertEquals(getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_169").size(), 5,
                "four checks in the resource function (one through a field-held agent, one parenthesised) and one "
                        + "checkpanic in the service class's remote function; none in the client class. Diagnostics: "
                        + messages);
        Assert.assertEquals(diagnosticResult.errorCount(), 8,
                "Only the reads inside the workflow and the negative bounds are errors. Diagnostics: " + messages);
        Assert.assertTrue(messages.contains("ctx->waitForChildWorkflow") && messages.contains("'minutes'")
                && messages.contains("a child has no separate status read"),
                "The messages name the alternative and the offending field: " + messages);
    }

    @Test(groups = "invalid")
    public void testInvalidDisplayLabelBlank() {
        // A @display label is published as the declaration's console name, so a blank one on a
        // workflow, an activity or a durable agent is an error; an unrelated function is not
        // the descriptor's business and passes.
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult("invalid_display_label_blank");
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_165");
        Assert.assertEquals(diags.size(), 5,
                "Expected 5 WORKFLOW_165 errors — the workflow, the activity, the agent, an escape that "
                        + "evaluates to whitespace and a blank constant reference. Errors: "
                        + diagnosticResult.errors());
        Assert.assertEquals(diagnosticResult.errorCount(), 5,
                "Expected the blank labels to be the only compiler errors. Errors: "
                        + diagnosticResult.errors());
        String messages = getDiagnosticMessages(diagnosticResult);
        Assert.assertTrue(messages.contains("'expenseApproval'") && messages.contains("'makePayment'")
                && messages.contains("'expenseAgent'") && messages.contains("'refund'")
                && messages.contains("'notify'"), "Each message names its declaration: " + messages);
    }

    @Test(groups = "invalid")
    public void testInvalidHumanTaskNameNotConstant() {
        // Capability names drive the designer and the Temporal registration, so they must be
        // compile-time constant strings: an interpolated agent-task name and a variable
        // workflow-task name are each flagged; a non-interpolated template passes.
        DiagnosticResult diagnosticResult = getDiagnosticResult(
                "invalid_human_task_name_not_constant");
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_156");
        Assert.assertEquals(diags.size(), 2,
                "Expected 2 WORKFLOW_156 errors for the non-constant names — the agent's computed "
                        + "mapping key and the workflow task's variable name. Errors: "
                        + diagnosticResult.errors());
        Assert.assertEquals(diagnosticResult.errorCount(), 2,
                "Expected the name errors to be the only compiler errors. Errors: "
                        + diagnosticResult.errors());
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentActivityWithConnection() {
        // A parameter the model cannot supply is rejected unless 'bindings' fixes it at
        // registration: the bare reference, the ActivityDecl entry, an empty bindings map, a
        // non-data rest parameter, and bindings that leave that rest parameter unbound are all
        // flagged, while the fully bound entry and the data-only activity pass.
        DiagnosticResult diagnosticResult = getDiagnosticResult(
                "invalid_durable_agent_activity_connection");
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_157");
        Assert.assertEquals(diags.size(), 5,
                "Expected 5 WORKFLOW_157 errors for the unusable activity parameters. Errors: "
                        + diagnosticResult.errors());
        Assert.assertEquals(diagnosticResult.errorCount(), 5,
                "Expected the activity errors to be the only compiler errors. Errors: "
                        + diagnosticResult.errors());

        // The message has to name the parameter and its type, or it does not say what to bind.
        // The type is rendered fully qualified (ballerina/http:<version>:Client), so the
        // assertion pins the name and the type's tail rather than a version-specific string.
        // The tail carries the closing quote so that ':Client'' does not also match ':Client[]''.
        long clientDiags = diags.stream()
                .map(Diagnostic::message)
                .filter(message -> message.contains("parameter 'connection' of type")
                        && message.contains(":Client',"))
                .count();
        Assert.assertEquals(clientDiags, 3,
                "Expected the client-parameter errors to name 'connection' and its type. Errors: "
                        + diagnosticResult.errors());
        long restDiags = diags.stream()
                .map(Diagnostic::message)
                .filter(message -> message.contains("parameter 'targets' of type")
                        && message.contains(":Client[]',"))
                .count();
        Assert.assertEquals(restDiags, 2,
                "Expected the rest-parameter errors to name 'targets' and its type. Errors: "
                        + diagnosticResult.errors());
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentToolAuth() {
        // @ai:AgentTool auth is enforced by the ai:Agent run loop only — a durable agent
        // declaring such a tool (bare or as a ToolDecl) is rejected; un-authed tools pass.
        DiagnosticResult diagnosticResult = getDiagnosticResult(
                "invalid_durable_agent_tool_auth");
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_155");
        Assert.assertEquals(diags.size(), 2,
                "Expected 2 WORKFLOW_155 errors for the auth-annotated tools. Errors: "
                        + diagnosticResult.errors());
        Assert.assertEquals(diagnosticResult.errorCount(), 2,
                "Expected the auth errors to be the only compiler errors. Errors: "
                        + diagnosticResult.errors());
    }

    @Test(groups = "invalid")
    public void testInvalidDurableAgentDuplicateNames() {
        // "approval" is used by an activity, an event, and a human task — one flat namespace,
        // so the second and third uses are each flagged.
        DiagnosticResult diagnosticResult = getDiagnosticResult(
                "invalid_durable_agent_duplicate_names");
        List<Diagnostic> diags = getDiagnosticsWithCode(diagnosticResult, "WORKFLOW_150");
        Assert.assertEquals(diags.size(), 2,
                "Expected 2 WORKFLOW_150 errors for the duplicate capability names. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

// ===== sendData validation test cases =====

    @Test(groups = "valid")
    public void testValidSendEventWithExplicitSignalName() {
        String packagePath = "valid_send_event_with_signal_name";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors when sendData provides all required params. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidSendEventWithDistinctTypes() {
        String packagePath = "valid_send_event_distinct_types";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors when sendData is called with all required params. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidSendEventWithSingleSignal() {
        String packagePath = "valid_send_event_single_signal";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors when sendData is called with all required params. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidSendEventAmbiguousWithDataName() {
        String packagePath = "valid_send_event_with_data_name";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors when sendData provides dataName for ambiguous signals. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidSendEventThreeSignalsWithDataName() {
        String packagePath = "invalid_send_event_ambiguous_three_signals";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors when sendData provides dataName for three signals. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    // ===== sendData with workflowId =====

    @Test(groups = "valid")
    public void testValidSendDataWithWorkflowId() {
        String packagePath = "valid_send_signal_with_workflow_id";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors when sendData uses workflowId. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }

    @Test(groups = "valid")
    public void testValidSendDataNoCorrelation() {
        String packagePath = "invalid_send_signal_no_correlation";
        DiagnosticResult diagnosticResult = getValidationDiagnosticResult(packagePath);
        Assert.assertEquals(diagnosticResult.errorCount(), 0,
                "Expected no errors when sendData is called with all required params. Errors: "
                        + getDiagnosticMessages(diagnosticResult));
    }
}

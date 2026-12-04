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

package io.ballerina.lib.workflow.runtime.nativeimpl;

import io.ballerina.lib.workflow.ModuleUtils;
import io.ballerina.lib.workflow.TaskKeys;
import io.ballerina.lib.workflow.context.InstanceKind;
import io.ballerina.lib.workflow.context.TaskRecord;
import io.ballerina.lib.workflow.observability.ClientSpans;
import io.ballerina.lib.workflow.runtime.InstanceAlreadyExistsException;
import io.ballerina.lib.workflow.runtime.StartOptions;
import io.ballerina.lib.workflow.runtime.StartedInstance;
import io.ballerina.lib.workflow.runtime.WorkflowRuntime;
import io.ballerina.lib.workflow.utils.TypesUtil;
import io.ballerina.lib.workflow.worker.WorkflowWorkerNative;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.creators.ErrorCreator;
import io.ballerina.runtime.api.creators.TypeCreator;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.types.MapType;
import io.ballerina.runtime.api.types.RecordType;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BFunctionPointer;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.api.values.BTypedesc;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.enums.v1.WorkflowExecutionStatus;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.workflow.v1.WorkflowExecutionInfo;
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest;
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionResponse;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryRequest;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryResponse;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowStub;
import io.temporal.workflow.Workflow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Native implementation for workflow module functions.
 * <p>
 * This class provides the native implementations for the external functions defined in the Ballerina workflow module:
 * <ul>
 *   <li>run - Start a new workflow execution</li>
 *   <li>sendData - Send signal data to a running workflow</li>
 *   <li>getRegisteredWorkflows - List all registered workflow functions</li>
 *   <li>getWorkflowResult - Wait for and retrieve a workflow's result</li>
 *   <li>getWorkflowInfo - Get current status/info of a workflow execution</li>
 * </ul>
 *
 * @since 0.1.0
 */
public final class WorkflowNative {

    private static final Logger LOGGER = LoggerFactory.getLogger(WorkflowNative.class);

    // Default timeout for implicit activity execution (run, sendData)
    private static final Duration DEFAULT_IMPLICIT_ACTIVITY_TIMEOUT = Duration.ofMinutes(5);

    // Deadline in seconds for gRPC metadata calls (DescribeWorkflowExecution, GetHistory)
    private static final long GET_INFO_DEADLINE_SECONDS = 5;

    // Error message prefixes
    private static final String ERR_START_PROCESS = "Failed to start process: ";
    private static final String INSTANCE_ALREADY_EXISTS_ERROR = "InstanceAlreadyExistsError";
    private static final String INSTANCE_ALREADY_EXISTS_DETAIL = "InstanceAlreadyExistsDetail";
    private static final String ERR_SEND_DATA = "Failed to send data: ";
    private static final String ERR_GET_RESULT = "Failed to get workflow result: ";
    private static final String ERR_GET_INFO = "Failed to get workflow info: ";
    private static final String ERR_GET_REGISTERED = "Failed to get registered workflows: ";
    private static final String ERR_CLIENT_NOT_INIT = "Workflow client not initialized";
    /** How the built-in result activity reports a wait that ran out before the instance closed. */
    static final String WAIT_TIMED_OUT_PREFIX = "Workflow wait timed out";

    private WorkflowNative() {
        // Private constructor to prevent instantiation
    }

    /**
     * Builds {@link io.temporal.activity.ActivityOptions} for implicit (built-in) activities. Uses the global default
     * activity retry policy from {@link WorkflowWorkerNative} when available, falling back to a single-attempt policy
     * otherwise.
     *
     * @param timeout the start-to-close timeout for the activity
     * @return configured ActivityOptions
     */
    private static io.temporal.activity.ActivityOptions buildImplicitActivityOptions(Duration timeout) {
        io.temporal.common.RetryOptions retryOptions = WorkflowWorkerNative.getDefaultActivityRetryOptions();
        if (retryOptions == null) {
            retryOptions = io.temporal.common.RetryOptions.newBuilder().setMaximumAttempts(1).build();
        }
        return io.temporal.activity.ActivityOptions.newBuilder().setStartToCloseTimeout(timeout).setRetryOptions(
                retryOptions).build();
    }

    /**
     * Handles errors from implicit activity execution, extracting the root cause message from Temporal's
     * {@link io.temporal.failure.ActivityFailure} wrapper.
     *
     * @param e           the caught exception
     * @param errorPrefix a human-readable prefix for the error message
     * @return a Ballerina error with the appropriate message
     */
    private static Object handleImplicitActivityError(Exception e, String errorPrefix) {
        String errorMsg;
        if (e instanceof io.temporal.failure.ActivityFailure activityFailure) {
            Throwable cause = activityFailure.getCause();
            if (cause instanceof io.temporal.failure.ApplicationFailure appFailure) {
                errorMsg = appFailure.getOriginalMessage();
            } else {
                errorMsg = cause != null ? cause.getMessage() : e.getMessage();
            }
        } else {
            errorMsg = e.getMessage();
        }
        return ErrorCreator.createError(StringUtils.fromString(errorPrefix + errorMsg));
    }

    /**
     * Native implementation for run function.
     * <p>
     * Starts a new workflow with the given input. Returns the workflow ID that can be used to track and interact with
     * the workflow.
     * <p>
     * When called from inside a workflow context, the call is automatically routed through an implicit activity so that
     * the operation is deterministic and replay-safe. The function pointer is resolved to its string name for
     * serialization since function pointers are not {@code anydata}.
     * <p>
     * When called from outside a workflow (e.g., HTTP handler, test), the workflow is started directly via the Temporal
     * client.
     *
     * @param env             the Ballerina runtime environment
     * @param processFunction the process function to execute (must be annotated with @Workflow)
     * @param input           the optional input data for the process (nil or any anydata value)
     * @return the workflow ID as a string, or an error
     */
    @SuppressWarnings("unchecked")
    public static Object run(Environment env, BFunctionPointer processFunction, Object input) {
        // Extract the process name and apply the user-workflow prefix so it matches
        // the key stored in PROCESS_REGISTRY by registerWorkflow().
        String processName = WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX + processFunction.getType().getName();

        // Convert input to Java type (handle nil case)
        // In Ballerina Java interop, nil () is passed as null, so a simple null check suffices.
        // Every anydata subtype is a valid workflow input — primitives (boolean, int, string),
        // json, xml, arrays, tables and records all round-trip through
        // convertBallerinaToJavaType the same way sendData payloads do.
        Object javaInput = null;
        if (input != null) {
            javaInput = TypesUtil.convertBallerinaToJavaType(input);
        }

        // Check if we're inside a workflow execution context
        if (isInsideWorkflow()) {
            // Route through an implicit activity so the call is deterministic.
            // The function pointer is replaced with the string process name
            // for Temporal serialization.
            return runAsImplicitActivity(processName, javaInput);
        }

        // Outside a workflow: the one start path, under a generated id
        final Object finalInput = javaInput;
        Map<String, String> starter = starterContext(env, processName);
        return env.yieldAndRun(() -> startWithOptions(processName, finalInput, StartOptions.generated(),
                ERR_START_PROCESS, starter));
    }

    /**
     * Native implementation of {@code workflow:runWithId}: a start under the caller's id, with the caller's
     * policies for an id that is already taken. A client verb — inside a workflow it is refused.
     *
     * @param env             the Ballerina runtime environment
     * @param processFunction the workflow function
     * @param instanceId      the caller-chosen instance id
     * @param input           the optional input
     * @param ifRunning       policy name when the id is held by a running instance
     * @param ifClosed        policy name when the id is held by a closed instance
     * @return the instance id, an {@code InstanceAlreadyExistsError}, or an error
     */
    public static Object runWithId(Environment env, BFunctionPointer processFunction, BString instanceId,
                                   Object input, BString ifRunning, BString ifClosed) {
        String processName = WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX + processFunction.getType().getName();
        Object javaInput = input != null ? TypesUtil.convertBallerinaToJavaType(input) : null;
        if (isInsideWorkflow()) {
            return ErrorCreator.createError(StringUtils.fromString(ERR_START_PROCESS
                    + "runWithId cannot be called inside a workflow; start a child with ctx->runChildWorkflow"));
        }
        StartOptions options = new StartOptions(instanceId.getValue(), ifRunning.getValue(), ifClosed.getValue(),
                null, null);
        Map<String, String> starter = starterContext(env, processName);
        return env.yieldAndRun(() -> startWithOptions(processName, javaInput, options, ERR_START_PROCESS, starter));
    }

    // Only an agent's first turn records under its starter, so a plain workflow start does not read the span.
    private static Map<String, String> starterContext(Environment env, String processName) {
        return WorkflowWorkerNative.isAgentWorkflowType(processName) ? ClientSpans.callerTraceContext(env) : null;
    }

    /**
     * Runs a start on the runtime executor and maps its outcome to Ballerina: the id on success, the typed
     * already-exists error when the policy refused, a plain error otherwise.
     */
    static Object startWithOptions(String processName, Object javaInput, StartOptions options, String errorPrefix,
                                   Map<String, String> starter) {
        CompletableFuture<Object> balFuture = new CompletableFuture<>();
        WorkflowRuntime.getInstance().getExecutor().execute(() -> {
            try {
                StartedInstance started = WorkflowRuntime.getInstance().createInstance(processName, javaInput, options,
                        starter);
                balFuture.complete(StringUtils.fromString(started.workflowId()));
            } catch (InstanceAlreadyExistsException e) {
                balFuture.complete(createInstanceAlreadyExistsError(e));
            } catch (Exception e) {
                balFuture.complete(ErrorCreator.createError(StringUtils.fromString(errorPrefix + e.getMessage())));
            }
        });
        return getResult(balFuture);
    }

    /**
     * Builds a {@code workflow:InstanceAlreadyExistsError} carrying the holder's id and status.
     *
     * @param e the refusal
     * @return the Ballerina error
     */
    public static BError createInstanceAlreadyExistsError(InstanceAlreadyExistsException e) {
        BMap<BString, Object> detail = ValueCreator.createRecordValue(ModuleUtils.getModule(),
                INSTANCE_ALREADY_EXISTS_DETAIL);
        detail.put(StringUtils.fromString("instanceId"), StringUtils.fromString(e.instanceId()));
        detail.put(StringUtils.fromString("status"), StringUtils.fromString(e.status()));
        try {
            return ErrorCreator.createError(ModuleUtils.getModule(), INSTANCE_ALREADY_EXISTS_ERROR,
                    StringUtils.fromString(e.getMessage()), null, detail);
        } catch (Exception ex) {
            return ErrorCreator.createError(StringUtils.fromString(INSTANCE_ALREADY_EXISTS_ERROR + ": "
                    + e.getMessage()), detail);
        }
    }

    /**
     * Routes a {@code workflow:run} call through a built-in implicit activity so that it is deterministic inside a
     * workflow execution.
     *
     * @param processName the workflow type name (extracted from the function pointer)
     * @param javaInput   the input data converted to a Java type (may be null)
     * @return a Ballerina string containing the new workflow ID, or a BError
     */
    private static Object runAsImplicitActivity(String processName, Object javaInput) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            io.temporal.workflow.ActivityStub stub = Workflow.newUntypedActivityStub(
                    buildImplicitActivityOptions(DEFAULT_IMPLICIT_ACTIVITY_TIMEOUT));
            String workflowId = stub.execute(WorkflowWorkerNative.BallerinaActivityAdapter.BUILTIN_RUN, String.class,
                                             processName, javaInput);
            return StringUtils.fromString(workflowId);
        } catch (Exception e) {
            return handleImplicitActivityError(e, ERR_START_PROCESS);
        }
    }

    /**
     * Native implementation for sendData function.
     * <p>
     * Sends data to a running workflow process by workflow ID and data name. All parameters are required.
     * <p>
     * When called from inside a workflow context, the call is automatically routed through an implicit activity for
     * determinism.
     * <p>
     * Note: {@code workflowFunction} is not used at runtime; it exists in the signature so the compiler plugin can
     * validate that the target function carries the {@code @Workflow} annotation and that the data type matches the
     * workflow's events record. Removing it would be a breaking API change.
     *
     * @param env              the Ballerina runtime environment
     * @param workflowFunction the workflow function (unused at runtime; used by the compiler plugin for validation)
     * @param workflowId       the workflow ID to send the data to
     * @param dataName         the name identifying the data (must match an events record field)
     * @param data             the data to send
     * @return null on success, or an error
     */
    public static Object sendData(Environment env, BFunctionPointer workflowFunction, BString workflowId,
                                  BString dataName, Object data) {
        // Convert the data to its Java representation so Temporal's JSON payload converter can persist it.
        // This must handle every anydata value - not just records/maps - because primitives (boolean, int,
        // string), json, xml, arrays and tables are all valid signal payloads. convertBallerinaToJavaType
        // unwraps BString -> String, wraps xml in a round-trip marker, etc., and returns BMap/primitives as-is.
        Object javaData = TypesUtil.convertBallerinaToJavaType(data);

        String workflowIdStr = workflowId.getValue();
        String dataNameStr = dataName.getValue();

        // Check if we're inside a workflow execution context
        if (isInsideWorkflow()) {
            return sendDataAsImplicitActivity(workflowIdStr, dataNameStr, javaData);
        }

        // Outside workflow - use the normal async path. An agent's turn records in the sender's trace.
        String processName = WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX + workflowFunction.getType().getName();
        Map<String, String> sender = WorkflowWorkerNative.isAgentWorkflowType(processName)
                ? ClientSpans.callerTraceContext(env) : null;
        return env.yieldAndRun(() -> {
            CompletableFuture<Object> balFuture = new CompletableFuture<>();

            WorkflowRuntime.getInstance().getExecutor().execute(() -> {
                try {
                    WorkflowRuntime.getInstance().sendSignalToWorkflow(workflowIdStr, dataNameStr, javaData, sender);
                    balFuture.complete(null);
                } catch (Exception e) {
                    balFuture.complete(
                            ErrorCreator.createError(StringUtils.fromString(ERR_SEND_DATA + e.getMessage())));
                }
            });

            return getResult(balFuture);
        });
    }

    /**
     * Backs {@code workflow:getPendingAgentEvents}: queries the agent workflow for the data events it has
     * accepted but not yet answered, so callers can rediscover in-flight event turns after a crash and
     * fetch their answers via {@code DurableAgent.getDataResult}/{@code waitForDataResult}.
     *
     * @param env     the runtime environment
     * @param agentId the agent's workflow ID
     * @return a Ballerina {@code PendingAgentEvent[]}, or a Ballerina error
     */
    public static Object getPendingAgentEvents(Environment env, BString agentId) {
        String agentIdStr = agentId.getValue();
        // Inside a workflow the blocking query RPC must run off the workflow thread and be
        // replay-deterministic, so it is routed through a built-in implicit activity like the
        // other client verbs (run, sendData, getWorkflowResult, getWorkflowInfo).
        if (isInsideWorkflow()) {
            return getPendingAgentEventsAsImplicitActivity(agentIdStr);
        }
        return env.yieldAndRun(() -> {
            CompletableFuture<Object> balFuture = new CompletableFuture<>();

            WorkflowRuntime.getInstance().getExecutor().execute(() -> {
                try {
                    WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
                    if (client == null) {
                        balFuture.complete(ErrorCreator.createError(StringUtils.fromString(
                                "Workflow client not initialized. Ensure worker is initialized.")));
                        return;
                    }
                    WorkflowStub stub = client.newUntypedWorkflowStub(agentIdStr);
                    Object raw = stub.query(WorkflowWorkerNative.PENDING_AGENT_EVENTS_QUERY, Object.class);
                    balFuture.complete(buildPendingAgentEvents(raw));
                } catch (Exception e) {
                    Throwable cause = e.getCause();
                    String message = cause != null && cause.getMessage() != null
                            ? cause.getMessage() : e.getMessage();
                    balFuture.complete(ErrorCreator.createError(StringUtils.fromString(
                            "Failed to list pending events for agent '" + agentIdStr + "': " + message)));
                }
            });

            return getResult(balFuture);
        });
    }

    /**
     * Converts the raw pending-events query payload (a list of {@code {updateId, eventName}} maps — the
     * wire keys keep the historical update terminology for compatibility with running instances) into a
     * Ballerina {@code PendingAgentEvent[]} value.
     */
    private static BArray buildPendingAgentEvents(Object raw) {
        RecordType pendingType = (RecordType) ValueCreator.createRecordValue(
                ModuleUtils.getModule(), "PendingAgentEvent").getType();
        BArray result = ValueCreator.createArrayValue(TypeCreator.createArrayType(pendingType));
        if (raw instanceof List<?> entries) {
            for (Object entry : entries) {
                if (entry instanceof Map<?, ?> pendingEntry) {
                    BMap<BString, Object> record = ValueCreator.createRecordValue(
                            ModuleUtils.getModule(), "PendingAgentEvent");
                    record.put(StringUtils.fromString(WorkflowWorkerNative.EVENT_TOKEN_KEY), StringUtils.fromString(
                            String.valueOf(pendingEntry.get(WorkflowWorkerNative.EVENT_TOKEN_KEY))));
                    record.put(StringUtils.fromString(WorkflowWorkerNative.EVENT_NAME_KEY), StringUtils.fromString(
                            String.valueOf(pendingEntry.get(WorkflowWorkerNative.EVENT_NAME_KEY))));
                    result.append(record);
                }
            }
        }
        return result;
    }

    /**
     * Routes a {@code workflow:getPendingAgentEvents} call through a built-in implicit activity when invoked
     * from inside a workflow, keeping the blocking query RPC off the workflow thread and replay-deterministic.
     */
    private static Object getPendingAgentEventsAsImplicitActivity(String agentId) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            io.temporal.workflow.ActivityStub stub = Workflow.newUntypedActivityStub(
                    buildImplicitActivityOptions(DEFAULT_IMPLICIT_ACTIVITY_TIMEOUT));
            List<?> raw = stub.execute(
                    WorkflowWorkerNative.BallerinaActivityAdapter.BUILTIN_PENDING_AGENT_EVENTS,
                    List.class, agentId);
            return buildPendingAgentEvents(raw);
        } catch (Exception e) {
            return handleImplicitActivityError(e, "Failed to list pending events for agent '" + agentId + "': ");
        }
    }

                /**
     * Routes a {@code workflow:sendData} call through a built-in implicit activity.
     */
    private static Object sendDataAsImplicitActivity(String workflowId, String dataName, Object javaData) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            io.temporal.workflow.ActivityStub stub = Workflow.newUntypedActivityStub(
                    buildImplicitActivityOptions(DEFAULT_IMPLICIT_ACTIVITY_TIMEOUT));
            stub.execute(WorkflowWorkerNative.BallerinaActivityAdapter.BUILTIN_SEND_DATA, Void.class, workflowId,
                         dataName, javaData);
            return null;
        } catch (Exception e) {
            return handleImplicitActivityError(e, ERR_SEND_DATA);
        }
    }

    /**
     * Checks whether the current thread is executing inside a Temporal workflow context. Uses Temporal's thread-local
     * workflow info to detect this.
     *
     * @return {@code true} if inside a workflow execution, {@code false} otherwise
     */
    private static boolean isInsideWorkflow() {
        try {
            Workflow.getInfo();
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * Native implementation for getRegisteredWorkflows function.
     * <p>
     * Returns information about all registered workflow processes and their activities. This is useful for testing and
     * introspection.
     *
     * @return a map of process names to their information including activities and events
     */
    public static Object getRegisteredWorkflows() {
        try {
            // Get registries from WorkflowWorkerNative (the singleton worker)
            Map<String, io.ballerina.lib.workflow.worker.WorkflowFunctionRef> processRegistry =
                    WorkflowWorkerNative.getProcessRegistry();
            Map<String, List<String>> eventRegistry = WorkflowWorkerNative.getEventRegistry();

            // Get the ProcessRegistration record type from the workflow module
            RecordType processRegType = (RecordType) ValueCreator.createRecordValue(ModuleUtils.getModule(),
                                                                                    "ProcessRegistration").getType();

            // Create a typed map for map<ProcessRegistration>
            MapType mapType = TypeCreator.createMapType(processRegType);
            BMap<BString, Object> resultMap = ValueCreator.createMapValue(mapType);

            for (Map.Entry<String, io.ballerina.lib.workflow.worker.WorkflowFunctionRef> entry
                    : processRegistry.entrySet()) {
                String processName = entry.getKey(); // internal prefixed name, e.g. "workflow-test-process"

                // Strip the "workflow-" prefix for user-facing display name
                String displayName = processName.startsWith(WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX) ?
                                     processName.substring(WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX.length()) :
                                     processName;

                // Create a ProcessRegistration record
                BMap<BString, Object> processRecord = ValueCreator.createRecordValue(ModuleUtils.getModule(),
                                                                                     "ProcessRegistration");
                processRecord.put(StringUtils.fromString("name"), StringUtils.fromString(displayName));

                // Which activities this workflow declares. The registry is keyed by the plain
                // activity name, so ownership comes from the ownership map rather than from a
                // prefix match on the key.
                List<String> processActivities = new ArrayList<>();
                for (Map.Entry<String, java.util.Set<String>> owned
                        : WorkflowWorkerNative.getActivityOwners().entrySet()) {
                    if (owned.getValue().contains(processName)) {
                        processActivities.add(owned.getKey());
                    }
                }
                java.util.Collections.sort(processActivities);

                BString[] activityArray = processActivities.stream().map(StringUtils::fromString).toArray(
                        BString[]::new);
                BArray activitiesBalArray = ValueCreator.createArrayValue(activityArray);
                processRecord.put(StringUtils.fromString("activities"), activitiesBalArray);

                // Get events for this process from the event registry
                List<String> processEvents = eventRegistry.getOrDefault(processName, new ArrayList<>());
                BString[] eventArray = processEvents.stream().map(StringUtils::fromString).toArray(BString[]::new);
                BArray eventsBalArray = ValueCreator.createArrayValue(eventArray);
                processRecord.put(StringUtils.fromString("events"), eventsBalArray);

                resultMap.put(StringUtils.fromString(displayName), processRecord);
            }

            return resultMap;

        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(ERR_GET_REGISTERED + e.getMessage()));
        }
    }

    /**
     * Native implementation for getWorkflowResult function.
     * <p>
     * Waits for a workflow to complete and returns its result value directly. Returns the raw workflow return value on
     * success, or an error if the workflow failed, was cancelled, or timed out.
     *
     * @param workflowId     the ID of the workflow to get the result for
     * @param timeoutSeconds maximum time to wait for workflow completion
     * @return the workflow result value as anydata, or an error
     */
    @SuppressWarnings("unchecked")
    public static Object getWorkflowResult(BString workflowId, long timeoutSeconds) {
        // Check if we're inside a workflow execution context
        if (isInsideWorkflow()) {
            return getWorkflowResultAsImplicitActivity(workflowId.getValue(), (int) timeoutSeconds);
        }

        try {
            WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                return ErrorCreator.createError(StringUtils.fromString(ERR_CLIENT_NOT_INIT));
            }

            String wfId = workflowId.getValue();
            WorkflowStub stub = client.newUntypedWorkflowStub(wfId);

            try {
                Object result = stub.getResult(timeoutSeconds, TimeUnit.SECONDS, Object.class);
                return result != null ? TypesUtil.convertJavaToBallerinaType(result) : null;
            } catch (io.temporal.client.WorkflowFailedException e) {
                String errorMsg = e.getCause() != null ? e.getCause().getMessage() : e.getMessage();
                return ErrorCreator.createError(StringUtils.fromString(ERR_GET_RESULT + errorMsg));
            } catch (java.util.concurrent.TimeoutException e) {
                // The instance outlived the wait: the same answer the non-blocking read gives.
                return InstanceReads.inProgress(wfId);
            }

        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(ERR_GET_RESULT + e.getMessage()));
        }
    }

    /**
     * Routes a {@code workflow:getWorkflowResult} call through a built-in implicit activity. Returns the raw workflow
     * result value, or an error if the workflow failed.
     */
    @SuppressWarnings("unchecked")
    private static Object getWorkflowResultAsImplicitActivity(String workflowId, int timeoutSeconds) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            Duration activityTimeout = Duration.ofSeconds(timeoutSeconds + 30);
            io.temporal.workflow.ActivityStub stub = Workflow.newUntypedActivityStub(
                    buildImplicitActivityOptions(activityTimeout));
            Map<String, Object> info = stub.execute(WorkflowWorkerNative.BallerinaActivityAdapter.BUILTIN_GET_RESULT,
                                                    Map.class, workflowId, timeoutSeconds);

            String status = (String) info.get("status");
            Object result = info.get("result");
            String errorMessage = (String) info.get(TaskKeys.ERROR_MESSAGE);

            if (errorMessage != null && errorMessage.startsWith(WAIT_TIMED_OUT_PREFIX)) {
                return InstanceReads.inProgress(workflowId);
            }
            if ("FAILED".equals(status) || "CANCELED".equals(status) || "TIMED_OUT".equals(status)) {
                return ErrorCreator.createError(StringUtils.fromString(ERR_GET_RESULT + errorMessage));
            }

            return result != null ? TypesUtil.convertJavaToBallerinaType(result) : null;
        } catch (Exception e) {
            return handleImplicitActivityError(e, ERR_GET_RESULT);
        }
    }

    /**
     * Native implementation of {@code workflow:getResult}: the instance's result if it has closed, a
     * {@code WorkflowInProgressError} while it runs. A client verb — inside a workflow it is refused.
     *
     * @param env        the Ballerina runtime environment
     * @param instanceId the instance
     * @param typedesc   the caller's expected result type
     * @return the typed result or a read error
     */
    public static Object getResult(Environment env, BString instanceId, BTypedesc typedesc) {
        if (isInsideWorkflow()) {
            return clientVerbInsideWorkflow("getResult", "ctx->getChildWorkflowResult");
        }
        return env.yieldAndRun(() -> {
            WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                return ErrorCreator.createError(StringUtils.fromString(ERR_CLIENT_NOT_INIT));
            }
            return InstanceReads.read(client, instanceId.getValue(), null, false, null, typedesc);
        });
    }

    /**
     * Native implementation of {@code workflow:waitForResult}: waits for the instance to close, up to the
     * given duration, and answers {@code WorkflowInProgressError} when the wait runs out first.
     *
     * @param env        the Ballerina runtime environment
     * @param instanceId the instance
     * @param timeout    a {@code Duration} record, or nil for no bound
     * @param typedesc   the caller's expected result type
     * @return the typed result or a read error
     */
    public static Object waitForResult(Environment env, BString instanceId, BTypedesc typedesc, Object timeout) {
        if (isInsideWorkflow()) {
            return clientVerbInsideWorkflow("waitForResult", "ctx->waitForChildWorkflow");
        }
        Long timeoutMillis;
        try {
            timeoutMillis = InstanceReads.timeoutMillisOf(timeout);
        } catch (IllegalArgumentException e) {
            return ErrorCreator.createError(StringUtils.fromString(e.getMessage()));
        }
        return env.yieldAndRun(() -> {
            WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                return ErrorCreator.createError(StringUtils.fromString(ERR_CLIENT_NOT_INIT));
            }
            return InstanceReads.read(client, instanceId.getValue(), null, true, timeoutMillis, typedesc);
        });
    }

    /**
     * Native implementation of {@code workflow:getStatus}: one describe, no history read.
     *
     * @param env        the Ballerina runtime environment
     * @param instanceId the instance
     * @return the status name, or an {@code InstanceNotFoundError}
     */
    public static Object getStatus(Environment env, BString instanceId) {
        if (isInsideWorkflow()) {
            return clientVerbInsideWorkflow("getStatus", "ctx->getChildWorkflowResult");
        }
        return env.yieldAndRun(() -> {
            WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                return ErrorCreator.createError(StringUtils.fromString(ERR_CLIENT_NOT_INIT));
            }
            Object status = InstanceReads.statusOf(client, instanceId.getValue(), null);
            return status instanceof String s ? StringUtils.fromString(s) : status;
        });
    }

    private static BError clientVerbInsideWorkflow(String verb, String alternative) {
        return ErrorCreator.createError(StringUtils.fromString("workflow:" + verb
                + " cannot be called inside a workflow; use " + alternative + " for a child of this workflow"));
    }

    /**
     * Native implementation for getWorkflowInfo function.
     * <p>
     * Gets information about a workflow execution without waiting for completion. Returns the current state including
     * workflow type and status.
     * <p>
     * When called from inside a workflow context, the blocking gRPC call is routed through an implicit activity to
     * preserve determinism and avoid a PotentialDeadlockException.
     *
     * @param workflowId the ID of the workflow to get info for
     * @return a WorkflowExecutionInfo record or an error
     */
    @SuppressWarnings("unchecked")
    public static Object getWorkflowInfo(BString workflowId) {
        // Check if we're inside a workflow execution context
        if (isInsideWorkflow()) {
            return getWorkflowInfoAsImplicitActivity(workflowId.getValue());
        }

        try {
            WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                return ErrorCreator.createError(StringUtils.fromString(ERR_CLIENT_NOT_INIT));
            }

            String wfId = workflowId.getValue();

            // Describe the workflow execution to get its status
            DescribeWorkflowExecutionRequest request = DescribeWorkflowExecutionRequest.newBuilder().setNamespace(
                    client.getOptions().getNamespace()).setExecution(
                    WorkflowExecution.newBuilder().setWorkflowId(wfId).build()).build();

            DescribeWorkflowExecutionResponse response =
                    client
                            .getWorkflowServiceStubs()
                            .blockingStub()
                            .withDeadlineAfter(GET_INFO_DEADLINE_SECONDS, TimeUnit.SECONDS)
                            .describeWorkflowExecution(request);

            WorkflowExecutionInfo execInfo = response.getWorkflowExecutionInfo();
            String workflowType = execInfo.getType().getName();
            String status = convertStatus(execInfo.getStatus());
            if ("RUNNING".equals(status) && WorkflowWorkerNative.isSuspendedMemo(client, execInfo)) {
                status = "SUSPENDED";
            }

            return buildWorkflowExecutionInfo(wfId, workflowType, status, null, null, client, execInfo);

        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(ERR_GET_INFO + e.getMessage()));
        }
    }

    /**
     * Routes a {@code workflow:getWorkflowInfo} call through a built-in implicit activity when invoked from inside a
     * workflow, ensuring the blocking describeWorkflowExecution RPC is performed off the workflow thread and the result
     * is deterministic on replay.
     */
    @SuppressWarnings("unchecked")
    private static Object getWorkflowInfoAsImplicitActivity(String workflowId) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            io.temporal.workflow.ActivityStub stub = Workflow.newUntypedActivityStub(
                    buildImplicitActivityOptions(DEFAULT_IMPLICIT_ACTIVITY_TIMEOUT));
            Map<String, Object> info = stub.execute(WorkflowWorkerNative.BallerinaActivityAdapter.BUILTIN_GET_INFO,
                                                    Map.class, workflowId);

            String workflowType = (String) info.getOrDefault("workflowType", "");
            String status = (String) info.getOrDefault("status", "UNKNOWN");
            // The builtin activity resolves the kind from the memo off the workflow thread;
            // without it this path would fall back to the id prefix, which bare ids defeat.
            String kind = (String) info.get("kind");

            return buildWorkflowExecutionInfo(workflowId, workflowType, status, null, null, null, null, kind);
        } catch (Exception e) {
            return handleImplicitActivityError(e, ERR_GET_INFO);
        }
    }

    /**
     * Converts Temporal WorkflowExecutionStatus to a string status.
     */
    public static String convertStatus(WorkflowExecutionStatus status) {
        return switch (status) {
            case WORKFLOW_EXECUTION_STATUS_RUNNING -> "RUNNING";
            case WORKFLOW_EXECUTION_STATUS_COMPLETED -> "COMPLETED";
            case WORKFLOW_EXECUTION_STATUS_FAILED -> "FAILED";
            case WORKFLOW_EXECUTION_STATUS_CANCELED -> "CANCELED";
            case WORKFLOW_EXECUTION_STATUS_TERMINATED -> "TERMINATED";
            case WORKFLOW_EXECUTION_STATUS_CONTINUED_AS_NEW -> "CONTINUED_AS_NEW";
            case WORKFLOW_EXECUTION_STATUS_TIMED_OUT -> "TIMED_OUT";
            default -> "UNKNOWN";
        };
    }

    /**
     * Builds a WorkflowExecutionInfo Ballerina record using the management module types. When a {@link WorkflowClient}
     * is provided and the status is terminal (COMPLETED or FAILED), activity invocations are fetched from the
     * workflow's event history.
     */
    public static BMap<BString, Object> buildWorkflowExecutionInfo(String workflowId, String workflowType,
                                                                   String status, Object result, String errorMessage,
                                                                   WorkflowClient client) {
        return buildWorkflowExecutionInfo(workflowId, workflowType, status, result, errorMessage, client, null, null);
    }

    /**
     * As above, reusing a describe response the caller already holds: every client-path caller
     * has just described the execution for its status, so resolving the kind from that same
     * response saves a second describe round trip per info read. The response also pins the run:
     * result, error and activity history are read from the run the caller described, not from
     * whatever run is latest by the time the history fetch lands (they differ after a reset).
     */
    public static BMap<BString, Object> buildWorkflowExecutionInfo(String workflowId, String workflowType,
                                                                   String status, Object result, String errorMessage,
                                                                   WorkflowClient client,
                                                                   WorkflowExecutionInfo describedInfo) {
        return buildWorkflowExecutionInfo(workflowId, workflowType, status, result, errorMessage, client,
                describedInfo, null);
    }

    private static BMap<BString, Object> buildWorkflowExecutionInfo(String workflowId, String workflowType,
                                                                    String status, Object result, String errorMessage,
                                                                    WorkflowClient client,
                                                                    WorkflowExecutionInfo describedInfo,
                                                                    String resolvedKind) {
        String runId = describedInfo != null && !describedInfo.getExecution().getRunId().isEmpty()
                ? describedInfo.getExecution().getRunId() : null;

        BMap<BString, Object> record = ValueCreator.createRecordValue(ModuleUtils.getManagementModule(),
                                                                      "WorkflowExecutionInfo");

        record.put(StringUtils.fromString("workflowId"), StringUtils.fromString(workflowId));
        String displayType = workflowType.startsWith(WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX) ?
                             workflowType.substring(WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX.length()) : workflowType;
        record.put(StringUtils.fromString("workflowType"), StringUtils.fromString(displayType));
        record.put(StringUtils.fromString("status"), StringUtils.fromString(status));
        // What this instance IS, so a consumer can route to the right view by asking rather than
        // by parsing the id. From the memo its starter stamped; instances that predate the stamp
        // fall back to the id prefix, which is all their era ever offered.
        record.put(StringUtils.fromString("kind"), StringUtils.fromString(
                resolvedKind != null ? resolvedKind
                        : describedInfo != null ? resolveKindFromInfo(client, workflowId, describedInfo)
                        : resolveKind(client, workflowId)));

        // No caller can know the result at describe time — it lives in the run's terminal history
        // event — so a closed run without one gets it fetched here. Reporting result: null for a
        // completed run made every consumer re-derive it from raw history, or lie.
        if (result == null && client != null && "COMPLETED".equals(status)) {
            result = fetchRunResult(client, workflowId, runId);
        }
        if (errorMessage == null && client != null && "FAILED".equals(status)) {
            errorMessage = fetchRunFailureMessage(client, workflowId, runId);
        }

        if (result != null) {
            record.put(StringUtils.fromString("result"), TypesUtil.convertJavaToBallerinaType(result));
        } else {
            record.put(StringUtils.fromString("result"), null);
        }

        if (errorMessage != null) {
            record.put(StringUtils.fromString(TaskKeys.ERROR_MESSAGE), StringUtils.fromString(errorMessage));
        } else {
            record.put(StringUtils.fromString(TaskKeys.ERROR_MESSAGE), null);
        }

        BArray activityInvocations;
        if (client != null && ("COMPLETED".equals(status) || "FAILED".equals(status))) {
            activityInvocations = fetchActivityInvocations(client, workflowId, runId);
        } else {
            activityInvocations = createEmptyActivityInvocationsArray();
        }
        record.put(StringUtils.fromString("activityInvocations"), activityInvocations);

        return record;
    }

    /**
     * Resolves what an instance is — WORKFLOW, AGENT, HUMAN_TASK, REVIEW_ACTIVITY or
     * CHILD_WORKFLOW — from the workflowKind memo its starter stamped, falling back to the id
     * prefix for instances started before the stamp existed.
     */
    private static String resolveKind(WorkflowClient client, String workflowId) {
        if (client != null) {
            try {
                DescribeWorkflowExecutionResponse describe = client
                        .getWorkflowServiceStubs()
                        .blockingStub()
                        .withDeadlineAfter(GET_INFO_DEADLINE_SECONDS, TimeUnit.SECONDS)
                        .describeWorkflowExecution(DescribeWorkflowExecutionRequest.newBuilder()
                                .setNamespace(client.getOptions().getNamespace())
                                .setExecution(io.temporal.api.common.v1.WorkflowExecution.newBuilder()
                                        .setWorkflowId(workflowId).build())
                                .build());
                return resolveKindFromInfo(client, workflowId, describe.getWorkflowExecutionInfo());
            } catch (Exception e) {
                // The kind is a routing hint; an info read must not fail over it.
            }
        }
        return kindFromIdPrefix(workflowId);
    }

    /** As {@link #resolveKind}, from a describe response the caller already holds. */
    private static String resolveKindFromInfo(WorkflowClient client, String workflowId,
                                              WorkflowExecutionInfo describedInfo) {
        String memoKind = null;
        try {
            io.temporal.api.common.v1.Payload kindPayload =
                    describedInfo.getMemo().getFieldsMap().get(TaskKeys.KIND);
            if (kindPayload != null && !kindPayload.getData().isEmpty()) {
                memoKind = client.getOptions().getDataConverter()
                        .fromPayload(kindPayload, String.class, String.class);
            }
        } catch (Exception e) {
            // The kind is a routing hint; an info read must not fail over it.
        }
        return InstanceKind.of(memoKind, workflowId, describedInfo.getType().getName());
    }

    private static String kindFromIdPrefix(String workflowId) {
        return InstanceKind.of(null, workflowId, null);
    }

    /**
     * Fetches the close event of a run — one request, filtered server-side to the terminal event.
     */
    private static HistoryEvent fetchCloseEvent(WorkflowClient client, String workflowId, String runId) {
        io.temporal.api.common.v1.WorkflowExecution.Builder execution =
                io.temporal.api.common.v1.WorkflowExecution.newBuilder().setWorkflowId(workflowId);
        if (runId != null) {
            // An empty run id resolves to the latest run — after a reset that is a different
            // run than the one the caller described, and its close event tells another story.
            execution.setRunId(runId);
        }
        GetWorkflowExecutionHistoryRequest request = GetWorkflowExecutionHistoryRequest
                .newBuilder()
                .setNamespace(client.getOptions().getNamespace())
                .setExecution(execution.build())
                .setHistoryEventFilterType(
                        io.temporal.api.enums.v1.HistoryEventFilterType.HISTORY_EVENT_FILTER_TYPE_CLOSE_EVENT)
                .build();
        GetWorkflowExecutionHistoryResponse response = client
                .getWorkflowServiceStubs()
                .blockingStub()
                .withDeadlineAfter(GET_INFO_DEADLINE_SECONDS, TimeUnit.SECONDS)
                .getWorkflowExecutionHistory(request);
        java.util.List<HistoryEvent> events = response.getHistory().getEventsList();
        return events.isEmpty() ? null : events.get(events.size() - 1);
    }

    /**
     * The result a completed run returned, decoded to a plain Java value, or null when the run
     * returned nothing (or the fetch fails — an info read must not fail over a decoration).
     */
    private static Object fetchRunResult(WorkflowClient client, String workflowId, String runId) {
        try {
            HistoryEvent close = fetchCloseEvent(client, workflowId, runId);
            if (close == null || !close.hasWorkflowExecutionCompletedEventAttributes()) {
                return null;
            }
            io.temporal.api.common.v1.Payloads payloads =
                    close.getWorkflowExecutionCompletedEventAttributes().getResult();
            if (payloads.getPayloadsCount() == 0) {
                return null;
            }
            return client.getOptions().getDataConverter().fromPayload(
                    payloads.getPayloads(0), Object.class, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** The failure message of a failed run, or null — same contract as {@link #fetchRunResult}. */
    private static String fetchRunFailureMessage(WorkflowClient client, String workflowId, String runId) {
        try {
            HistoryEvent close = fetchCloseEvent(client, workflowId, runId);
            if (close == null || !close.hasWorkflowExecutionFailedEventAttributes()
                    || !close.getWorkflowExecutionFailedEventAttributes().hasFailure()) {
                return null;
            }
            return close.getWorkflowExecutionFailedEventAttributes().getFailure().getMessage();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Creates an empty typed array for the {@code activityInvocations} field using the management module's
     * ActivityInvocation type.
     */
    public static BArray createEmptyActivityInvocationsArray() {
        RecordType invocationType = (RecordType) ValueCreator.createRecordValue(ModuleUtils.getManagementModule(),
                                                                                "ActivityInvocation").getType();
        return ValueCreator.createArrayValue(TypeCreator.createArrayType(invocationType));
    }

    /**
     * Fetches activity invocation history from the Temporal server.
     * <p>
     * Iterates over the workflow's event history, pairing {@code ACTIVITY_TASK_SCHEDULED} events with their terminal
     * events ({@code COMPLETED}, {@code FAILED}, {@code TIMED_OUT}, {@code CANCELED}). Each
     * {@code ACTIVITY_TASK_STARTED} event carries the attempt number which is recorded in the
     * {@code ActivityInvocation.attempt} field.
     * <p>
     * When an activity is retried, multiple (scheduled → started → failed) cycles appear in the history. Each cycle
     * produces a separate {@code ActivityInvocation} entry so the caller can see every attempt.
     *
     * @param client     the Temporal client for gRPC calls
     * @param workflowId the workflow execution to query
     * @return a Ballerina array of {@code ActivityInvocation} records
     */
    private static BArray fetchActivityInvocations(WorkflowClient client, String workflowId, String runId) {
        RecordType invocationType = (RecordType) ValueCreator.createRecordValue(ModuleUtils.getManagementModule(),
                                                                                "ActivityInvocation").getType();
        BArray invocations = ValueCreator.createArrayValue(TypeCreator.createArrayType(invocationType));

        try {
            // Map: scheduledEventId → activity name (from SCHEDULED events)
            Map<Long, String> scheduledActivities = new HashMap<>();
            // Map: scheduledEventId → attempt number (from STARTED events, last one wins)
            Map<Long, Integer> scheduledAttempts = new HashMap<>();
            // The run's workflow, so an activity's display name is looked up under its owner
            String owner = null;

            com.google.protobuf.ByteString nextPageToken = com.google.protobuf.ByteString.EMPTY;

            do {
                io.temporal.api.common.v1.WorkflowExecution.Builder execution =
                        io.temporal.api.common.v1.WorkflowExecution.newBuilder().setWorkflowId(workflowId);
                if (runId != null) {
                    execution.setRunId(runId);
                }
                GetWorkflowExecutionHistoryRequest.Builder reqBuilder = GetWorkflowExecutionHistoryRequest
                        .newBuilder()
                        .setNamespace(client.getOptions().getNamespace())
                        .setExecution(execution.build());
                if (!nextPageToken.isEmpty()) {
                    reqBuilder.setNextPageToken(nextPageToken);
                }

                GetWorkflowExecutionHistoryResponse response =
                        client
                                .getWorkflowServiceStubs()
                                .blockingStub()
                                .withDeadlineAfter(GET_INFO_DEADLINE_SECONDS, TimeUnit.SECONDS)
                                .getWorkflowExecutionHistory(reqBuilder.build());

                for (HistoryEvent event : response.getHistory().getEventsList()) {
                    EventType eventType = event.getEventType();

                    if (eventType == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED) {
                        owner = WorkflowMetadataNative.stripPrefix(event.getWorkflowExecutionStartedEventAttributes()
                                .getWorkflowType().getName(), WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX);
                    } else if (eventType == EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED) {
                        String activityName =
                                event.getActivityTaskScheduledEventAttributes().getActivityType().getName();
                        scheduledActivities.put(event.getEventId(), activityName);
                    } else if (eventType == EventType.EVENT_TYPE_ACTIVITY_TASK_STARTED) {
                        long scheduledId = event.getActivityTaskStartedEventAttributes().getScheduledEventId();
                        int attempt = event.getActivityTaskStartedEventAttributes().getAttempt();
                        scheduledAttempts.put(scheduledId, attempt);
                    } else if (eventType == EventType.EVENT_TYPE_ACTIVITY_TASK_COMPLETED) {
                        long scheduledId = event.getActivityTaskCompletedEventAttributes().getScheduledEventId();
                        String name = scheduledActivities.getOrDefault(scheduledId, "unknown");
                        int attempt = scheduledAttempts.getOrDefault(scheduledId, 1);
                        invocations.append(createActivityInvocation(owner, name, "COMPLETED", null, attempt));
                    } else if (eventType == EventType.EVENT_TYPE_ACTIVITY_TASK_FAILED) {
                        long scheduledId = event.getActivityTaskFailedEventAttributes().getScheduledEventId();
                        String name = scheduledActivities.getOrDefault(scheduledId, "unknown");
                        int attempt = scheduledAttempts.getOrDefault(scheduledId, 1);
                        String failMsg = "";
                        if (event.getActivityTaskFailedEventAttributes().hasFailure()) {
                            failMsg = event.getActivityTaskFailedEventAttributes().getFailure().getMessage();
                        }
                        invocations.append(createActivityInvocation(owner, name, "FAILED", failMsg, attempt));
                    } else if (eventType == EventType.EVENT_TYPE_ACTIVITY_TASK_TIMED_OUT) {
                        long scheduledId = event.getActivityTaskTimedOutEventAttributes().getScheduledEventId();
                        String name = scheduledActivities.getOrDefault(scheduledId, "unknown");
                        int attempt = scheduledAttempts.getOrDefault(scheduledId, 1);
                        invocations.append(createActivityInvocation(owner, name, "TIMED_OUT", "Activity timed out",
                                attempt));
                    } else if (eventType == EventType.EVENT_TYPE_ACTIVITY_TASK_CANCELED) {
                        long scheduledId = event.getActivityTaskCanceledEventAttributes().getScheduledEventId();
                        String name = scheduledActivities.getOrDefault(scheduledId, "unknown");
                        int attempt = scheduledAttempts.getOrDefault(scheduledId, 1);
                        invocations.append(createActivityInvocation(owner, name, "CANCELED", null, attempt));
                    }
                }

                nextPageToken = response.getNextPageToken();
            } while (!nextPageToken.isEmpty());

        } catch (Exception e) {
            LOGGER.debug("Failed to fetch activity history for workflow '{}': {}", workflowId, e.getMessage());
        }

        return invocations;
    }

    /**
     * Creates a single {@code ActivityInvocation} Ballerina record using management module types.
     */
    private static BMap<BString, Object> createActivityInvocation(String owner, String activityName, String status,
                                                                  String errorMessage, int attempt) {
        BMap<BString, Object> record = ValueCreator.createRecordValue(ModuleUtils.getManagementModule(),
                                                                      "ActivityInvocation");
        record.put(StringUtils.fromString(TaskKeys.ACTIVITY_NAME), StringUtils.fromString(activityName));
        String displayName = DisplayNames.ofActivity(owner == null ? activityName : owner + "." + activityName)
                .label();
        record.put(StringUtils.fromString("displayName"),
                   displayName != null ? StringUtils.fromString(displayName) : null);
        record.put(StringUtils.fromString("input"), ValueCreator.createArrayValue(new BString[0]));
        record.put(StringUtils.fromString("output"), null);
        record.put(StringUtils.fromString("status"), StringUtils.fromString(status));
        record.put(StringUtils.fromString(TaskKeys.ERROR_MESSAGE),
                   errorMessage != null ? StringUtils.fromString(errorMessage) : null);
        record.put(StringUtils.fromString("attempt"), (long) attempt);
        return record;
    }

    /**
     * Gets the result from a CompletableFuture, handling exceptions appropriately.
     *
     * @param balFuture the CompletableFuture to get the result from
     * @return the result or throws an error
     */
    private static Object getResult(CompletableFuture<Object> balFuture) {
        try {
            return balFuture.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ErrorCreator.createError(e);
        } catch (Throwable throwable) {
            throw ErrorCreator.createError(throwable);
        }
    }

    // -------------------------------------------------------------------------
    // completeHumanTask
    // -------------------------------------------------------------------------

    /**
     * Sends a {@code "taskCompletion"} signal to the human task child workflow identified by {@code taskWorkflowId},
     * completing the task with the supplied result.
     *
     * @param taskWorkflowId the Temporal workflow ID of the human task child workflow
     * @param result         the value to return to the waiting {@code awaitHumanTask} call
     * @return the task's receipt — its {@code taskName}, {@code parentWorkflowId} and {@code assignedRoles}, for
     *         the decision's audit entry — on success, or a Ballerina error
     */
    public static Object completeHumanTask(BString taskWorkflowId, Object result, Object callerRoles, Object userId) {
        try {
            WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                return ErrorCreator.createError(StringUtils.fromString("Workflow client not initialized"));
            }

            // Always verify the target is a HUMAN_TASK workflow; also enforce role
            // intersection when callerRoles is provided, and validate the completion
            // payload against the task's expected result type (ballerina-library#8866).
            BArray callerRolesArray = (callerRoles instanceof BArray ba) ? ba : null;
            Object validation = validateHumanTaskAndRoles(client, taskWorkflowId.getValue(), callerRolesArray,
                                                          userId, result, false);
            if (!(validation instanceof TaskMemo memo)) {
                return validation;
            }

            Object javaResult = TypesUtil.convertBallerinaToJavaType(result);
            Map<String, Object> payload = new HashMap<>();
            payload.put("result", javaResult);
            // Embed audit fields so executeBuiltinHumanTask can store them in workflow history
            payload.put(TaskKeys.COMPLETED_BY, userId instanceof BString bs ? bs.getValue() : "unknown");
            payload.put(TaskKeys.COMPLETED_AT, java.time.Instant.now().toString());
            payload.put(TaskKeys.COMPLETED_AS, memo.completedAs());
            payload.put(TaskKeys.CALLER_ROLES, TaskAssignment.roles(callerRolesArray));

            boolean delivered = WorkflowRuntime.getInstance().sendSignalToWorkflow(taskWorkflowId.getValue(),
                    WorkflowWorkerNative.TASK_COMPLETION_SIGNAL_NAME, payload);
            if (!delivered) {
                return memo.refusal("Failed to complete human task: task '" + taskWorkflowId.getValue() +
                                            "' completed or was no longer running when signal was delivered");
            }
            return memo.toReceipt();
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString("Failed to complete human task: " + e.getMessage()));
        }
    }

    /**
     * Fails (rejects) a pending human task. Sends a {@code taskCompletion} signal whose envelope
     * carries a top-level {@code __rejected} marker (plus the reason and optional details), so the
     * built-in human task workflow fails with {@code HUMANTASK_REJECTED} instead of completing
     * (ballerina-library#8892). The rejection metadata lives in the signal envelope — not inside the
     * user-facing {@code result} payload — so a legitimate completion result that happens to contain
     * an {@code __rejected} field is never misread as a rejection.
     *
     * @param taskWorkflowId the Temporal workflow ID of the human task child workflow
     * @param reason         human-readable rejection reason (becomes the task failure message)
     * @param details        optional structured details recorded with the rejection
     * @param callerRoles    optional caller roles for authorization enforcement
     * @param userId         optional user ID stored in the audit trail
     * @return the task's receipt — its {@code taskName}, {@code parentWorkflowId} and {@code assignedRoles}, for
     *         the decision's audit entry — on success, or a Ballerina error
     */
    public static Object failHumanTask(BString taskWorkflowId, BString reason, Object details,
                                       Object callerRoles, Object userId) {
        try {
            WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                return ErrorCreator.createError(StringUtils.fromString("Workflow client not initialized"));
            }

            // Kind/status/role checks only — a rejection carries no result payload to validate.
            BArray callerRolesArray = (callerRoles instanceof BArray ba) ? ba : null;
            Object validation = validateHumanTaskAndRoles(client, taskWorkflowId.getValue(), callerRolesArray,
                                                          userId, null, true);
            if (!(validation instanceof TaskMemo memo)) {
                return validation;
            }

            Map<String, Object> payload = new HashMap<>();
            payload.put("__rejected", true);
            payload.put("reason", reason.getValue());
            if (details != null) {
                payload.put("details", TypesUtil.convertBallerinaToJavaType(details));
            }
            payload.put(TaskKeys.COMPLETED_BY, userId instanceof BString bs ? bs.getValue() : "unknown");
            payload.put(TaskKeys.COMPLETED_AT, java.time.Instant.now().toString());
            payload.put(TaskKeys.COMPLETED_AS, memo.completedAs());
            payload.put(TaskKeys.CALLER_ROLES, TaskAssignment.roles(callerRolesArray));

            boolean delivered = WorkflowRuntime.getInstance().sendSignalToWorkflow(taskWorkflowId.getValue(),
                    WorkflowWorkerNative.TASK_COMPLETION_SIGNAL_NAME, payload);
            if (!delivered) {
                return memo.refusal("Failed to fail human task: task '" + taskWorkflowId.getValue() +
                                            "' completed or was no longer running when signal was delivered");
            }
            return memo.toReceipt();
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString("Failed to fail human task: " + e.getMessage()));
        }
    }

    /**
     * Fetches the Temporal memo for {@code taskWorkflowId} and:
     * <ol>
     *   <li>Always asserts {@code workflowKind == "HUMAN_TASK"} — prevents signalling
     *       non-human workflows via {@code completeHumanTask}.</li>
     *   <li>When {@code callerRolesArray} is non-null, additionally verifies that at least
     *       one caller role is present in the task's {@code userRoles} memo field.</li>
     * </ol>
     *
     * <p>Returns the task's {@link TaskMemo} — its declared name, parent workflow and allowed roles — when
     * all checks pass, or a Ballerina error otherwise.
     *
     * <p>If the {@code userRoles} memo field is absent or cannot be decoded the role
     * intersection is skipped (backward-compatible with tasks started before role metadata
     * was added).  The {@code workflowKind} check is never skipped.
     */
    /**
     * An administrator's act on a live task or review: reassign its audience, move or clear its deadline,
     * or fail it. Only an administrator of the task may ask; the act is signalled to the task child, which
     * applies it and thereby records it in its history.
     *
     * @param taskWorkflowId the task or review child id
     * @param action         reassign | extendDeadline | fail
     * @param payload        the act's fields (audience lists, timeoutMillis, reason/details)
     * @param callerRoles    the caller's roles
     * @param userId         the caller's user id
     * @return the receipt, or an error
     */
    public static Object administerTask(BString taskWorkflowId, BString action, BMap<BString, Object> payload,
                                        Object callerRoles, Object userId) {
        try {
            WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                return ErrorCreator.createError(StringUtils.fromString("Workflow client not initialized"));
            }
            String taskId = taskWorkflowId.getValue();
            io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionResponse response = client
                    .getWorkflowServiceStubs().blockingStub()
                    .withDeadlineAfter(GET_INFO_DEADLINE_SECONDS, TimeUnit.SECONDS)
                    .describeWorkflowExecution(io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
                            .newBuilder().setNamespace(client.getOptions().getNamespace())
                            .setExecution(io.temporal.api.common.v1.WorkflowExecution.newBuilder()
                                    .setWorkflowId(taskId).build()).build());
            io.temporal.api.workflow.v1.WorkflowExecutionInfo execInfo = response.getWorkflowExecutionInfo();
            Map<String, io.temporal.api.common.v1.Payload> memoFields = execInfo.getMemo().getFieldsMap();
            io.temporal.common.converter.DataConverter dc = client.getOptions().getDataConverter();
            // Read before the checks below, so a refused act still joins the owning run's trace.
            String owningRun = decodeMemoText(dc, memoFields, TaskKeys.PARENT_WORKFLOW_ID);
            String owningRoot = decodeMemoText(dc, memoFields, TaskKeys.ROOT_WORKFLOW_ID);
            // Administration, like completion, goes to the integration serving the task's queue.
            String owningQueue = response.getExecutionConfig().getTaskQueue().getName();
            String localQueue = io.ballerina.lib.workflow.worker.WorkflowWorkerNative.getTaskQueue();
            if (localQueue == null || localQueue.isBlank()) {
                return TaskMemo.refusal(owningRun, owningRoot,
                        "Unauthorized: the local task queue is not configured; cannot verify that task '"
                                + taskId + "' belongs to this integration");
            }
            if (!localQueue.equals(owningQueue)) {
                return TaskMemo.refusal(owningRun, owningRoot, "Unauthorized: task '" + taskId
                        + "' belongs to task queue '" + owningQueue + "', which is served by a different integration");
            }
            if (execInfo.getStatus() != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING) {
                return TaskMemo.refusal(owningRun, owningRoot,
                        "Task '" + taskId + "' is not running (status=" + convertStatus(execInfo.getStatus()) + ")");
            }
            String kind = decodeMemoText(dc, memoFields, TaskKeys.KIND);
            if (!TaskRecord.HUMAN_TASK.equals(kind) && !TaskRecord.REVIEW_ACTIVITY.equals(kind)) {
                return TaskMemo.refusal(owningRun, owningRoot,
                        "Invalid task: '" + taskId + "' is not a human task or review (workflowKind=" + kind + ")");
            }
            TaskAssignment assignment = TaskAssignment.fromMemo(dc, memoFields);
            List<String> roles = TaskAssignment.roles(callerRoles instanceof BArray ba ? ba : null);
            String caller = userId instanceof BString bs ? bs.getValue() : null;
            // The act's receipt names the task, its owning run and its audience, as a decision's does.
            TaskMemo memo = new TaskMemo(decodeMemoText(dc, memoFields, TaskKeys.TASK_NAME), owningRun, owningRoot,
                                         assignment.userRoles().stream().sorted().toList(),
                                         decodeMemoValue(dc, memoFields, TaskKeys.TASK_INPUT),
                                         TaskAssignment.Access.ADMINISTRATOR);
            if (!assignment.administers(roles, caller)) {
                return memo.refusal("Unauthorized: only an administrator of task '" + taskId + "' may "
                        + action.getValue() + " it");
            }
            Map<String, Object> act = new HashMap<>();
            act.put(WorkflowWorkerNative.ADMINISTER_ACTION, action.getValue());
            Object fields = TypesUtil.convertBallerinaToJavaType(payload);
            if (fields instanceof Map<?, ?> m) {
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    act.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
            act.put(WorkflowWorkerNative.ADMINISTERED_BY, caller == null ? "unknown" : caller);
            act.put(TaskKeys.COMPLETED_AT, java.time.Instant.now().toString());
            boolean delivered = WorkflowRuntime.getInstance().sendSignalToWorkflow(taskId,
                    WorkflowWorkerNative.TASK_ADMINISTER_SIGNAL_NAME, act);
            if (!delivered) {
                return memo.refusal("Failed to administer task '" + taskId + "': it was no longer running");
            }
            BMap<BString, Object> receipt = memo.toReceipt();
            receipt.put(StringUtils.fromString(WorkflowWorkerNative.ADMINISTER_ACTION), action);
            receipt.put(StringUtils.fromString(WorkflowWorkerNative.ADMINISTERED_BY),
                    StringUtils.fromString(caller == null ? "unknown" : caller));
            receipt.put(StringUtils.fromString(TaskKeys.COMPLETED_AT),
                    StringUtils.fromString(String.valueOf(act.get(TaskKeys.COMPLETED_AT))));
            return receipt;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString("Failed to administer task: " + e.getMessage()));
        }
    }

    private static Object validateHumanTaskAndRoles(WorkflowClient client, String taskWorkflowId,
                                                    BArray callerRolesArray, Object userId, Object result,
                                                    boolean skipPayloadValidation) {
        try {
            DescribeWorkflowExecutionRequest req = DescribeWorkflowExecutionRequest.newBuilder().setNamespace(
                    client.getOptions().getNamespace()).setExecution(
                    WorkflowExecution.newBuilder().setWorkflowId(taskWorkflowId).build()).build();

            DescribeWorkflowExecutionResponse resp = client.getWorkflowServiceStubs().blockingStub().withDeadlineAfter(
                    GET_INFO_DEADLINE_SECONDS, TimeUnit.SECONDS).describeWorkflowExecution(req);

            WorkflowExecutionInfo execInfo = resp.getWorkflowExecutionInfo();
            Map<String, io.temporal.api.common.v1.Payload> memoFields = execInfo.getMemo().getFieldsMap();
            io.temporal.common.converter.DataConverter dc = client.getOptions().getDataConverter();
            // Read before the checks below, so a refused decision still joins the owning run's trace.
            String owningRun = decodeMemoText(dc, memoFields, TaskKeys.PARENT_WORKFLOW_ID);
            String owningRoot = decodeMemoText(dc, memoFields, TaskKeys.ROOT_WORKFLOW_ID);

            // Completions must go to the integration serving the task's queue: the user
            // roles and form schemas are configured there, not here. Reads stay
            // namespace-wide so a shared project console can still list everything.
            String owningQueue = resp.getExecutionConfig().getTaskQueue().getName();
            String localQueue = io.ballerina.lib.workflow.worker.WorkflowWorkerNative.getTaskQueue();
            if (localQueue == null || localQueue.isBlank()) {
                // Fail closed: without a configured local queue, ownership cannot be verified.
                return TaskMemo.refusal(owningRun, owningRoot,
                        "Unauthorized: the local task queue is not configured; cannot verify that human task '"
                                + taskWorkflowId + "' belongs to this integration");
            }
            if (!localQueue.equals(owningQueue)) {
                return TaskMemo.refusal(owningRun, owningRoot,
                        "Unauthorized: human task '" + taskWorkflowId + "' belongs to task queue '"
                                + owningQueue + "', which is served by a different integration");
            }

            // 0. Status check — reject tasks that are no longer running
            WorkflowExecutionStatus execStatus = execInfo.getStatus();
            if (execStatus != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING) {
                return TaskMemo.refusal(owningRun, owningRoot,
                        "Human task '" + taskWorkflowId + "' is not running (status=" + convertStatus(execStatus)
                                + ")");
            }

            // 1. workflowKind check — always enforced
            String workflowKind = null;
            try {
                io.temporal.api.common.v1.Payload kindPl = memoFields.get(TaskKeys.KIND);
                if (kindPl != null) {
                    workflowKind = dc.fromPayload(kindPl, String.class, String.class);
                }
            } catch (Exception e) {
                LOGGER.debug("Could not decode workflowKind from memo for '{}': {}", taskWorkflowId, e.getMessage());
            }
            if (!"HUMAN_TASK".equals(workflowKind)) {
                return TaskMemo.refusal(owningRun, owningRoot,
                        "Invalid task: '" + taskWorkflowId + "' is not a human task workflow (workflowKind="
                                + workflowKind + ")");
            }

            // 2. Payload type check — reject completions whose result does not match the task's expected type.
            // This runs before the signal is sent so an invalid payload never completes the task
            // (ballerina-library#8866). Skipped when the expected type is unknown in this JVM, and for
            // rejections (failHumanTask), which carry no result payload.
            if (!skipPayloadValidation) {
                Object payloadError = validateCompletionPayload(dc, memoFields, result);
                if (payloadError instanceof io.ballerina.runtime.api.values.BError err) {
                    return TaskMemo.refusal(owningRun, owningRoot, err.getMessage());
                }
            }

            // 3. Assignment — enforced for any caller who supplied an identity
            TaskAssignment assignment;
            try {
                assignment = TaskAssignment.fromMemo(dc, memoFields);
            } catch (Exception e) {
                if (callerRolesArray != null || userId instanceof BString) {
                    return TaskMemo.refusal(owningRun, owningRoot,
                            "Failed to decode task roles for '" + taskWorkflowId + "': " + e.getMessage());
                }
                LOGGER.debug("Could not decode assignment from memo for '{}': {}", taskWorkflowId, e.getMessage());
                assignment = TaskAssignment.empty();
            }
            // The decision's audit entry names the task, its parent, who was allowed to decide it, and
            // whether the caller decides as its audience or as an administrator.
            List<String> roles = TaskAssignment.roles(callerRolesArray);
            String caller = userId instanceof BString bs ? bs.getValue() : null;
            TaskAssignment.Access access = assignment.access(roles, caller);
            TaskMemo memo = new TaskMemo(decodeMemoText(dc, memoFields, TaskKeys.TASK_NAME),
                                         owningRun, owningRoot,
                                         assignment.userRoles().stream().sorted().toList(),
                                         decodeMemoValue(dc, memoFields, TaskKeys.TASK_INPUT), access);
            if (access == TaskAssignment.Access.NONE) {
                return memo.refusal(assignment.denial(roles, caller, "task '" + taskWorkflowId + "'"));
            }
            return memo;
        } catch (Exception e) {
            return ErrorCreator.createError(
                    StringUtils.fromString("Failed to validate task '" + taskWorkflowId + "': " + e.getMessage()));
        }
    }

    // One string field of a task's memo, or null when absent or undecodable.
    private static String decodeMemoText(io.temporal.common.converter.DataConverter dc,
                                         Map<String, io.temporal.api.common.v1.Payload> fields, String key) {
        try {
            io.temporal.api.common.v1.Payload payload = fields.get(key);
            return payload == null ? null : dc.fromPayload(payload, String.class, String.class);
        } catch (Exception e) {
            return null;
        }
    }

    // One structured field of a task's memo as decoded Java values, or null when absent or undecodable.
    private static Object decodeMemoValue(io.temporal.common.converter.DataConverter dc,
                                          Map<String, io.temporal.api.common.v1.Payload> fields, String key) {
        try {
            io.temporal.api.common.v1.Payload payload = fields.get(key);
            return payload == null ? null : dc.fromPayload(payload, Object.class, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Validates a completion {@code result} against the human task's expected result type before the task is completed.
     * <p>
     * The expected type is looked up from the in-JVM registry populated by {@code awaitHumanTask}, keyed by the human
     * task workflow type ({@code "humantask-" + qualifiedTaskName}). When the type is unknown in this JVM (e.g. after a
     * worker restart, or when completion is served by a separate process) validation is skipped and the worker-side
     * coercion remains the safety net. A mismatch returns a Ballerina error whose message is prefixed with
     * {@code "Invalid payload"} so the management HTTP layer can map it to 422 (ballerina-library#8866).
     *
     * @return {@code null} when the payload is valid or cannot be validated; a Ballerina error on a type mismatch
     */
    private static Object validateCompletionPayload(io.temporal.common.converter.DataConverter dc,
                                                    Map<String, io.temporal.api.common.v1.Payload> memoFields,
                                                    Object result) {
        String qualifiedTaskName;
        try {
            io.temporal.api.common.v1.Payload namePl = memoFields.get(TaskKeys.TASK_NAME);
            if (namePl == null) {
                return null;
            }
            qualifiedTaskName = dc.fromPayload(namePl, String.class, String.class);
        } catch (Exception e) {
            return null; // taskName unavailable — skip type validation
        }
        if (qualifiedTaskName == null || qualifiedTaskName.isBlank()) {
            return null;
        }

        io.ballerina.runtime.api.types.Type expectedType =
                WorkflowWorkerNative.getHumanTaskResultType("humantask-" + qualifiedTaskName);
        if (expectedType == null) {
            return null; // expected type unknown in this JVM — cannot validate here
        }

        Object converted = TypesUtil.validateAndConvert(result, expectedType);
        if (converted instanceof io.ballerina.runtime.api.values.BError err) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Invalid payload for human task '" + qualifiedTaskName + "': " + err.getMessage()));
        }
        return null;
    }

}

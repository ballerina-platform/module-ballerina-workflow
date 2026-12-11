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

package io.ballerina.lib.workflow.worker;

import io.ballerina.lib.workflow.ModuleUtils;
import io.ballerina.lib.workflow.TaskKeys;
import io.ballerina.lib.workflow.context.AgentContextNative;
import io.ballerina.lib.workflow.context.SignalAwaitWrapper;
import io.ballerina.lib.workflow.context.WorkflowContextNative;
import io.ballerina.lib.workflow.observability.ActivityContentLog;
import io.ballerina.lib.workflow.observability.TraceContextPropagator;
import io.ballerina.lib.workflow.observability.WorkerSpans;
import io.ballerina.lib.workflow.observability.WorkflowMetrics;
import io.ballerina.lib.workflow.observability.WorkflowSampleLog;
import io.ballerina.lib.workflow.registry.EventInfo;
import io.ballerina.lib.workflow.runtime.WorkflowRuntime;
import io.ballerina.lib.workflow.runtime.nativeimpl.TaskAssignment;
import io.ballerina.lib.workflow.utils.BallerinaFailureConverter;
import io.ballerina.lib.workflow.utils.DescriptorFields;
import io.ballerina.lib.workflow.utils.EventExtractor;
import io.ballerina.lib.workflow.utils.EventFutureCreator;
import io.ballerina.lib.workflow.utils.TypesUtil;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.Module;
import io.ballerina.runtime.api.Runtime;
import io.ballerina.runtime.api.concurrent.StrandMetadata;
import io.ballerina.runtime.api.creators.ErrorCreator;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.types.FunctionType;
import io.ballerina.runtime.api.types.Parameter;
import io.ballerina.runtime.api.types.PredefinedTypes;
import io.ballerina.runtime.api.types.RecordType;
import io.ballerina.runtime.api.types.Type;
import io.ballerina.runtime.api.types.TypeTags;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.utils.ValueUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BFunctionPointer;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.opentelemetry.api.trace.Span;
import io.temporal.activity.DynamicActivity;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.workflowservice.v1.CountWorkflowExecutionsRequest;
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest;
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionResponse;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowStub;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.converter.EncodedValues;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import io.temporal.worker.WorkerOptions;
import io.temporal.workflow.DynamicWorkflow;
import io.temporal.workflow.Workflow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

/**
 * Native implementation for workflow worker operations. Implements a singleton worker pattern - only one Temporal SDK
 * instance per JVM.
 *
 * @since 0.1.0
 */
public final class WorkflowWorkerNative {

    /**
     * ApplicationFailure type tag used to propagate a human task timeout through the child workflow boundary.
     */
    public static final String HUMANTASK_TIMEOUT_FAILURE_TYPE = "HUMANTASK_TIMEOUT";
    /**
     * ApplicationFailure type tag used to propagate a human task rejection (the management {@code fail} operation)
     * through the child workflow boundary. Failing the child workflow makes the task's terminal status {@code FAILED}
     * in Temporal visibility, matching the management API's task status model (ballerina-library#8892).
     */
    public static final String HUMANTASK_REJECTED_FAILURE_TYPE = "HUMANTASK_REJECTED";
    /** ApplicationFailure type tag for a review activity whose deadline passed before a human decided. */
    public static final String REVIEW_TIMEOUT_FAILURE_TYPE = "REVIEW_TIMEOUT";
    /**
     * Internal signal that requests a running workflow to suspend. Handled by the dynamic signal handler in
     * {@link BallerinaWorkflowAdapter}: sets the per-execution suspended flag that {@link #awaitWhileSuspended()}
     * blocks on, so the workflow stops making progress at the next durable operation (ballerina-library#8903).
     */
    public static final String SUSPEND_SIGNAL_NAME = "__wf_suspend";

    /**
     * Framework-owned signal that wakes a durable agent out of its built-in sleep tool early
     * (sent by the management API). Harmless when the agent is not sleeping.
     */
    public static final String AGENT_WAKE_SIGNAL_NAME = "__agent_wake";
    /**
     * Internal signal that clears the suspended flag set by {@link #SUSPEND_SIGNAL_NAME} and wakes the workflow.
     */
    public static final String RESUME_SIGNAL_NAME = "__wf_resume";
    /**
     * Memo key upserted by the suspend/resume signal handlers so the management API can report a {@code SUSPENDED}
     * status without querying the workflow (visible via DescribeWorkflowExecution and visibility listings).
     */
    public static final String SUSPENDED_MEMO_KEY = "wfSuspended";
    /** Who completed (or rejected) a human task, so a listing need not read its history. */
    public static final String COMPLETED_BY_MEMO_KEY = "completedBy";
    /** When that decision was recorded, on the workflow's own clock. */
    public static final String COMPLETED_AT_MEMO_KEY = "completedAt";
    /**
     * Prefix applied to all user-defined workflow types registered with Temporal. Allows
     * {@code WorkflowType STARTS_WITH 'workflow-'} queries to exclude internal child workflow types (humantask-*,
     * reviewactivity-*) without needing the NOT operator.
     */
    public static final String WORKFLOW_TYPE_PREFIX = "workflow-";
    /**
     * Temporal update name used by {@code workflow:updateAgent} for request-response interactions with durable
     * agents. Args layout: eventName (String), payload (Object); the update result is the agent's turn response.
     */
    public static final String AGENT_SEND_DATA_UPDATE = "agentSendData";
    /**
     * Internal signal carrying an event turn from a WORKFLOW caller to a durable agent
     * (DurableAgent.sendData inside a workflow). Envelope: {token, eventName, data, replyTo}.
     * The agent answers by signalling {@link #AGENT_EVENT_REPLY_SIGNAL_NAME} back to {@code replyTo}
     * — the reply-signal correlation of the object-model A2A design (updates cannot be issued
     * from inside a workflow; signals in both directions are deterministic and replay-safe).
     */
    public static final String AGENT_EVENT_SIGNAL_NAME = "__agent_event";
    /**
     * Internal signal carrying an agent's answer for one {@link #AGENT_EVENT_SIGNAL_NAME} turn back
     * to the workflow that sent it. Envelope: {token, response} or {token, error}.
     */
    public static final String AGENT_EVENT_REPLY_SIGNAL_NAME = "__agent_event_reply";
    // Keys of the envelope an agent event travels in, and of the pending-event rows a query reports.
    public static final String EVENT_TOKEN_KEY = "token";
    public static final String EVENT_NAME_KEY = "eventName";
    public static final String EVENT_REPLY_TO_KEY = "replyTo";
    // Signals the task decision paths send to a task child; not data events, though the names carry no prefix.
    public static final String TASK_COMPLETION_SIGNAL_NAME = "taskCompletion";
    public static final String TASK_DECISION_SIGNAL_NAME = "taskDecision";
    // An administrator's act on a live task: reassign its audience, move its deadline, or fail it.
    public static final String TASK_ADMINISTER_SIGNAL_NAME = "taskAdminister";
    public static final String ADMINISTER_ACTION = "action";
    public static final String ADMINISTER_REASSIGN = "reassign";
    public static final String ADMINISTER_EXTEND_DEADLINE = "extendDeadline";
    public static final String ADMINISTER_FAIL = "fail";
    public static final String ADMINISTERED_BY = "administeredBy";

    // Whether a signal is framework plumbing (control, agent wiring, task decisions) rather than a user data event.
    public static boolean isFrameworkSignal(String signalName) {
        return signalName.startsWith("__") || TASK_COMPLETION_SIGNAL_NAME.equals(signalName)
                || TASK_DECISION_SIGNAL_NAME.equals(signalName) || TASK_ADMINISTER_SIGNAL_NAME.equals(signalName);
    }

    /**
     * Query returning the agent updates that were accepted but whose turn has not completed yet
     * ({@code [{updateId, eventName}, ...]}). Lets clients rediscover in-flight requests after a crash.
     */
    public static final String PENDING_AGENT_EVENTS_QUERY = "pendingAgentDataEvents";
    /**
     * Temporal workflow type prefix for built-in review-activity child workflows. The full type is the prefix
     * followed by the reviewed activity's qualified name (e.g. {@code reviewactivity-procurement.sendEmail}),
     * mirroring the {@code humantask-} child workflow types, so inboxes and diagrams can identify the reviewed
     * activity from the type alone and internal workflows stay separated from user-defined ones.
     */
    public static final String REVIEW_ACTIVITY_TYPE_PREFIX = "reviewactivity-";
    /**
     * Pre-rename Temporal workflow type shared by all review-activity children ({@code retrytask}). Only used to
     * keep replaying/persisted executions from before the rename dispatchable.
     */
    public static final String LEGACY_RETRYTASK_WORKFLOW_TYPE = "retrytask";
    /**
     * Marker prefix used to ferry module-level client object references through Temporal's serialization plane. A value
     * like {@code "connection:org/pkg.mod:db"} means "resolve to the registered client identified by that
     * module-qualified connection key".
     */
    public static final String CONNECTION_MARKER_PREFIX = "connection:";
    private static final Logger LOGGER = LoggerFactory.getLogger(WorkflowWorkerNative.class);
    // When true, all Temporal SDK log suppression is skipped — useful for debugging
    // Temporal connectivity / worker behaviour.  Enable with the JVM system property:
    //   -Dballerina.workflow.temporal.logs=true
    private static final boolean TEMPORAL_LOGS_ENABLED =
            Boolean.getBoolean("ballerina.workflow.temporal.logs");
    // Strong reference to the Temporal JUL logger — held as a static final field so
    // GC cannot reset the log level (prevents SpotBugs LG_LOST_LOGGER_DUE_TO_WEAK_REFERENCE).
    // Level is set in the static initializer below so suppression is active before any
    // Temporal initialization runs (WorkflowServiceStubs, MultiThreadedPoller, etc.).
    private static final java.util.logging.Logger TEMPORAL_JUL_LOGGER =
            java.util.logging.Logger.getLogger("io.temporal");
    // Ensures the JUL config-reload listener is registered exactly once, preventing
    // the listener list from growing each time applyLoggingStrategy() is called.
    // Must be declared BEFORE the static initializer block so it is non-null when
    // applyLoggingStrategy() first runs at class-load time.
    private static final AtomicBoolean configListenerRegistered = new AtomicBoolean(false);
    // Strong references to this module's own JUL loggers (held for the same
    // LG_LOST_LOGGER_DUE_TO_WEAK_REFERENCE reason as TEMPORAL_JUL_LOGGER above).
    // MODULE_JUL_LOGGER covers everything the native layer logs through SLF4J;
    // FORWARD_JUL_LOGGER is the target TemporalLogHandler forwards Temporal warnings to.
    private static final java.util.logging.Logger MODULE_JUL_LOGGER =
            java.util.logging.Logger.getLogger("io.ballerina.lib.workflow");
    private static final java.util.logging.Logger FORWARD_JUL_LOGGER =
            java.util.logging.Logger.getLogger("ballerina.workflow.temporal");
    // Static registry to store service objects accessible during workflow execution
    private static final Map<String, BObject> SERVICE_REGISTRY = new ConcurrentHashMap<>();
    // Static registry to store activity implementations (activity name to function ref:
    // a captured pointer or a symbol reference from the packed workflow descriptor).
    //
    // Keyed by the plain activity name. Ballerina function names are unique within a package,
    // so the workflow that calls an activity adds nothing to its identity — and the Temporal
    // activity type is what the registry is looked up by, so a shorter key means a shorter type
    // in history and one entry per function instead of one per (workflow, activity) pair. The
    // legacy `<workflowType>.<activity>` key is registered alongside so executions recorded
    // before the change keep dispatching (see LEGACY_ACTIVITY_NAMING_CHANGE_ID).
    private static final Map<String, WorkflowFunctionRef> ACTIVITY_REGISTRY = new ConcurrentHashMap<>();
    // Which workflow types declare each activity. The registry no longer carries that in its
    // key, but the metadata document still reports an activity per workflow.
    private static final Map<String, Set<String>> ACTIVITY_OWNERS = new ConcurrentHashMap<>();
    // Static registry to store process functions (workflow type to function ref)
    private static final Map<String, WorkflowFunctionRef> PROCESS_REGISTRY = new ConcurrentHashMap<>();
    // Static registry to store event names per process (process name to list of event names)
    private static final Map<String, List<String>> EVENT_REGISTRY = new ConcurrentHashMap<>();
    /**
     * Set of taskNames registered as human task workflow types. Each entry equals a Temporal workflow type that should
     * be handled by the built-in human task execution path inside {@link BallerinaWorkflowAdapter}. Populated by
     * {@link #registerHumanTask(BString)} at module init time.
     */
    private static final Set<String> HUMANTASK_REGISTRY = ConcurrentHashMap.newKeySet();
    /**
     * Temporal workflow type prefix for built-in human-task child workflows
     * ({@code humantask-<workflowDefinition.taskName>}).
     */
    public static final String HUMANTASK_TYPE_PREFIX = "humantask-";
    // Instance-id prefixes the runtime issues to the children it starts; a caller-chosen id may not wear one
    public static final String CHILD_WORKFLOW_ID_PREFIX = "childwf-";
    public static final String CHILD_AGENT_ID_PREFIX = "childagent-";
    public static final java.util.List<String> RESERVED_INSTANCE_ID_PREFIXES = java.util.List.of(
            HUMANTASK_TYPE_PREFIX, REVIEW_ACTIVITY_TYPE_PREFIX, CHILD_WORKFLOW_ID_PREFIX, CHILD_AGENT_ID_PREFIX);

    /**
     * Per-workflow-execution suspended flag, set by the {@code __wf_suspend}/{@code __wf_resume} signal handlers.
     * {@link io.temporal.workflow.WorkflowLocal} scopes the value to the workflow execution (including replays,
     * where the signals are re-applied deterministically from history).
     */
    private static final io.temporal.workflow.WorkflowLocal<Boolean> SUSPENDED =
            io.temporal.workflow.WorkflowLocal.withCachedInitial(() -> Boolean.FALSE);

    /**
     * Set by the {@code __agent_wake} signal; the built-in agent sleep awaits on it and clears
     * it, so a wake interrupts exactly one sleep.
     */
    private static final io.temporal.workflow.WorkflowLocal<Boolean> WAKE_REQUESTED =
            io.temporal.workflow.WorkflowLocal.withCachedInitial(() -> Boolean.FALSE);

    /**
     * Whether a wake was requested for the current workflow execution.
     *
     * @return true when a wake signal arrived and has not been consumed yet
     */
    public static boolean isWakeRequested() {
        return WAKE_REQUESTED.get();
    }

    /**
     * Clears the wake request after a sleep consumed (or checked) it.
     */
    public static void clearWakeRequest() {
        WAKE_REQUESTED.set(Boolean.FALSE);
    }

    /**
     * Blocks the calling workflow thread while the execution is suspended via the management API. Called at the
     * start of every durable operation (activities, timers, human tasks, retry tasks, child workflows) so a
     * suspended workflow stops making progress at the next operation boundary and resumes exactly where it left off.
     * Must only be called from a workflow thread.
     */
    public static void awaitWhileSuspended() {
        if (Boolean.TRUE.equals(SUSPENDED.get())) {
            Workflow.await(() -> !Boolean.TRUE.equals(SUSPENDED.get()));
        }
    }

    /**
     * Maps a human task workflow type (e.g. {@code humantask-order.approve}) to the expected result type {@code T} of
     * its {@code awaitHumanTask} call site. Populated by {@code awaitHumanTask} when a task is created, and read by
     * {@code completeHumanTask} to validate the completion payload before the task is completed (see #8866).
     * Best-effort in-JVM cache: when absent (e.g. after a worker restart, or when completion is served by a separate
     * process) payload type-validation is skipped and the worker-side coercion still guards against invalid values.
     */
    private static final Map<String, Type> HUMANTASK_RESULT_TYPES = new ConcurrentHashMap<>();

    /**
     * Tracks whether the built-in retry task workflow type has been registered. Populated lazily on the first
     * {@code ManualRetry} activity call.
     */
    private static final Set<String> REVIEW_ACTIVITY_REGISTRY = ConcurrentHashMap.newKeySet();
    // Module-qualified connection ids registered by the compiler-plugin-emitted
    // `wfInternal:registerConnection("name", name)` calls during module init.
    // The registration routine prefixes the variable name with the caller module
    // identity so names remain globally unique across modules in the same JVM.
    private static final Map<String, BObject> CONNECTION_REGISTRY = new ConcurrentHashMap<>();
    // Maps an agent's workflow type (e.g. {@code workflow-processOrderAgent}) to the
    // ai:ModelProvider client used by its LLM activities. Populated at runtime when the
    // object-model runner builds the agent (AgentContextNative.registerModel).
    private static final Map<String, BObject> AGENT_MODEL_REGISTRY = new ConcurrentHashMap<>();
    private static final java.util.Set<String> AGENT_MCP_TOOLS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    // Maps "<agent workflow type>.<tool name>" to the AI tool function pointer invoked by the
    // built-in executeAgentTool activity wrapper. Populated at module init by the
    // compiler-plugin-emitted `wfInternal:registerDurableAgentTool(...)` calls (so every worker
    // has the pointer) and again at runtime when the runner registers the agent's tools (covers
    // dynamically constructed ai:ToolConfig values on the worker that runs the agent).
    private static final Map<String, BFunctionPointer> AGENT_TOOL_REGISTRY = new ConcurrentHashMap<>();
    // Workflow types registered as durable agent workflows (via registerAgentWorkflow). The
    // adapter injects the native agent context handle as the first argument of these workflows
    // and arms the agent update handler for them.
    private static final Set<String> AGENT_WORKFLOW_TYPES = ConcurrentHashMap.newKeySet();
    // Flags for singleton state
    private static final AtomicBoolean initialized = new AtomicBoolean(false);
    private static final AtomicBoolean started = new AtomicBoolean(false);
    // Deadline for blocking gRPC introspection calls (e.g., describeWorkflowExecution).
    // Increase if the Temporal server is remote and latency is higher than 5 seconds.
    private static final int GET_INFO_DEADLINE_SECONDS = 5;
    // Singleton worker components
    private static volatile WorkflowServiceStubs serviceStubs;
    private static volatile WorkflowClient workflowClient;
    private static volatile WorkerFactory workerFactory;
    private static volatile Worker singletonWorker;
    private static volatile String taskQueue;
    private static volatile String serverUrl;
    private static volatile String serverNamespace;
    private static volatile TestWorkflowEnvironment testEnvironment;
    private static volatile boolean inMemoryMode = false;
    // Global default activity retry policy (set from WorkerConfig.defaultActivityRetryPolicy)
    private static volatile io.temporal.common.RetryOptions defaultActivityRetryOptions;
    // Store workflow module for creating Context objects
    private static Module workflowModule;
    // Store Runtime instance for creating Strands
    private static Runtime ballerinaRuntime;

    static {
        // Install Temporal log suppression at class-load time, before any Temporal
        // initialization runs, unless the user has opted in via -Dballerina.workflow.temporal.logs=true.
        // The Temporal SDK logs through SLF4J → slf4j-jdk14 → JUL. suppressTemporalLogs()
        // installs a TemporalLogHandler on the io.temporal JUL logger that:
        //   - Drops INFO/FINE startup banners ("Created WorkflowServiceStubs", etc.)
        //   - Suppresses known-harmless WARNINGs (UnhandledCommand, HUMANTASK_TIMEOUT)
        //   - Forwards remaining WARNINGs to Ballerina's SLF4J layer in Ballerina log format
        // It also makes this module's own logging independent of the JUL root logger —
        // see ensureModuleLogVisibility() for why that is necessary.
        applyLoggingStrategy();
    }

    private WorkflowWorkerNative() {
        // Utility class, prevent instantiation
    }

    /**
     * Suppresses Temporal SDK INFO/FINE logs by default and converts WARNING-level records into structured Ballerina
     * log output, so that Ballerina programs are not flooded with raw JUL-formatted messages from the Temporal SDK.
     *
     * <p>Two categories of Temporal WARNING records are handled:
     * <ul>
     *   <li><b>Expected internal noise</b> — suppressed completely:
     *     <ul>
     *       <li>"Failure while reporting workflow progress" — transient gRPC UnhandledCommand
     *           that Temporal emits when a workflow task report fails (e.g. because a human
     *           task workflow was already cancelled by an alternative execution path).</li>
     *       <li>Workflow execution failures of type {@code HUMANTASK_TIMEOUT} — the child
     *           human-task workflow deliberately fails with this type when the deadline
     *           expires; Temporal's executor logs it at WARNING, but the parent workflow
     *           already handles it through normal error flow.</li>
     *     </ul>
     *   </li>
     *   <li><b>All other WARNING records</b> — forwarded to Ballerina's SLF4J logger
     *       ({@code ballerina.workflow.temporal}) so they appear in Ballerina log format
     *       (e.g. activity failure after retry exhaustion).</li>
     * </ul>
     *
     * <p>To skip all suppression and see raw Temporal logs, pass:
     * <pre>  -Dballerina.workflow.temporal.logs=true</pre>
     *
     * <p>The strategy is re-applied after any {@link java.util.logging.LogManager#readConfiguration()}
     * call via a configuration listener registered exactly once (see {@link #applyLoggingStrategy()}).
     */
    private static void suppressTemporalLogs() {
        if (TEMPORAL_LOGS_ENABLED) {
            return;
        }

        // Drop INFO/FINE records before they reach any handler.
        TEMPORAL_JUL_LOGGER.setLevel(Level.WARNING);

        // Install the bridging handler exactly once; disable parent propagation so records
        // from io.temporal.* do NOT reach the root JUL ConsoleHandler (which would print
        // them in raw JUL format to stdout).
        boolean alreadyInstalled = false;
        for (java.util.logging.Handler h : TEMPORAL_JUL_LOGGER.getHandlers()) {
            if (h instanceof TemporalLogHandler) {
                alreadyInstalled = true;
                break;
            }
        }
        if (!alreadyInstalled) {
            TEMPORAL_JUL_LOGGER.addHandler(new TemporalLogHandler());
        }
        TEMPORAL_JUL_LOGGER.setUseParentHandlers(false);
    }

    /**
     * Installs this module's complete logging strategy: Temporal SDK suppression
     * ({@link #suppressTemporalLogs()}) plus the module's own log visibility
     * ({@link #ensureModuleLogVisibility()}). Re-applied after any
     * {@link java.util.logging.LogManager#readConfiguration()} call via a configuration
     * listener registered exactly once.
     */
    private static void applyLoggingStrategy() {
        suppressTemporalLogs();
        ensureModuleLogVisibility();

        // Re-apply after any JUL configuration reload (registered exactly once).
        if (configListenerRegistered.compareAndSet(false, true)) {
            java.util.logging.LogManager.getLogManager().addConfigurationListener(
                    WorkflowWorkerNative::applyLoggingStrategy);
        }
    }

    /**
     * Makes this module's logging independent of the JUL root logger.
     *
     * <p>The native layer logs through SLF4J, which the Ballerina runtime routes to
     * {@code java.util.logging} (the runtime bundles the slf4j-jdk14 provider). That path is
     * fragile: any library in the program may reconfigure the shared JUL root — notably
     * {@code ballerina/task} turns the root logger OFF to silence Quartz, which silently
     * swallows every log this module emits in any program that also schedules tasks (the ICP
     * runtime bridge does). Warnings about degraded capabilities — a search attribute that
     * could not be registered, a descriptor entry that resolved to nothing — must not vanish
     * because an unrelated module quieted its own dependency.
     *
     * <p>The cure is the same one {@code ballerina/http} applies to its trace and access logs:
     * give the module's own logger namespaces an explicit level and a dedicated console
     * handler, and detach them from parent handlers, so the root logger's level and handlers
     * are irrelevant. Output is formatted in Ballerina log style ({@code time=... level=...
     * module=ballerina/workflow message="..."}) so it reads consistently beside
     * {@code ballerina/log} output rather than as raw JUL noise.
     */
    private static void ensureModuleLogVisibility() {
        for (java.util.logging.Logger logger : List.of(MODULE_JUL_LOGGER, FORWARD_JUL_LOGGER)) {
            logger.setLevel(Level.INFO);
            boolean alreadyInstalled = false;
            for (java.util.logging.Handler h : logger.getHandlers()) {
                if (h instanceof ModuleLogHandler) {
                    alreadyInstalled = true;
                    break;
                }
            }
            if (!alreadyInstalled) {
                logger.addHandler(new ModuleLogHandler());
            }
            logger.setUseParentHandlers(false);
        }
    }

    /**
     * Captures the Ballerina runtime and the workflow module reference at worker
     * initialization — the workflow module's own {@code init()} runs this through
     * {@code initSingletonWorker}/{@code initInMemoryWorker}, so both are available before
     * any workflow registration or invocation. (Historically these were captured in
     * {@code registerWorkflow}; descriptor-registered programs never call it.)
     *
     * @param env the Ballerina runtime environment
     */
    private static void captureRuntime(Environment env) {
        synchronized (WorkflowWorkerNative.class) {
            if (ballerinaRuntime == null) {
                ballerinaRuntime = env.getRuntime();
            }
            if (workflowModule == null) {
                workflowModule = ModuleUtils.getModule();
            }
        }
    }

    /**
     * Initialize the singleton workflow worker. This is called during Ballerina module initialization with
     * configuration from configurable variables.
     *
     * @param url                     Workflow server URL
     * @param namespace               Workflow namespace
     * @param workerTaskQueue         Task queue for the worker
     * @param maxConcurrentWorkflows  Maximum concurrent workflow executions
     * @param maxConcurrentActivities Maximum concurrent activity executions
     * @param apiKey                  API key for authentication (empty string if not used)
     * @param mtlsCert                Path to mTLS client certificate file (empty string if not used)
     * @param mtlsKey                 Path to mTLS client private key file (empty string if not used)
     * @param caCert                  Path to CA certificate for server trust (empty string to use JVM default trust
     *                                store)
     * @param defaultRetryPolicy      Default activity retry policy from WorkerConfig
     * @return null on success, error on failure
     */
    @SuppressWarnings("unchecked")
    public static Object initSingletonWorker(
            Environment env,
            BString url,
            BString namespace,
            BString workerTaskQueue,
            long maxConcurrentWorkflows,
            long maxConcurrentActivities,
            BString apiKey,
            BString mtlsCert,
            BString mtlsKey,
            BString caCert,
            BMap<BString, Object> defaultRetryPolicy) {

        captureRuntime(env);
        suppressTemporalLogs();

        // What the previous connection could serve says nothing about this one: one JVM can hold an
        // in-memory runtime and later a real server.
        io.ballerina.lib.workflow.runtime.nativeimpl.VisibilityCompat.reset();

        if (!initialized.compareAndSet(false, true)) {
            LOGGER.debug("Singleton worker already initialized");
            return null;
        }

        try {
            serverUrl = url.getValue();
            String ns = namespace.getValue();
            serverNamespace = ns;
            taskQueue = workerTaskQueue.getValue();
            String apiKeyValue = apiKey.getValue();
            String mtlsCertPath = mtlsCert.getValue();
            String mtlsKeyPath = mtlsKey.getValue();
            String caCertPath = caCert.getValue();

            LOGGER.debug("Initializing singleton workflow worker - URL: {}, Namespace: {}, TaskQueue: {}",
                         serverUrl, ns, taskQueue);

            // Create service stubs (connection to workflow server)
            WorkflowServiceStubsOptions.Builder stubsBuilder = WorkflowServiceStubsOptions.newBuilder()
                                                                                          .setTarget(serverUrl);

            boolean hasMtls = !mtlsCertPath.isEmpty() && !mtlsKeyPath.isEmpty();
            boolean hasCaCert = !caCertPath.isEmpty();
            boolean hasApiKey = !apiKeyValue.isEmpty();

            // Configure TLS/mTLS when needed (client cert and/or custom server CA)
            if (hasMtls || hasCaCert) {
                try {
                    io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder sslBuilder =
                            io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder.forClient();
                    if (hasMtls) {
                        try (InputStream certStream = new FileInputStream(mtlsCertPath);
                             InputStream keyStream = new FileInputStream(mtlsKeyPath)) {
                            sslBuilder.keyManager(certStream, keyStream);
                        }
                        LOGGER.debug("mTLS client certificate configured: {}", mtlsCertPath);
                    }
                    if (hasCaCert) {
                        try (InputStream caStream = new FileInputStream(caCertPath)) {
                            sslBuilder.trustManager(caStream);
                        }
                        LOGGER.debug("Custom CA certificate configured: {}", caCertPath);
                    }
                    // Configure ALPN for gRPC/HTTP2 support
                    io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts.configure(sslBuilder);
                    stubsBuilder.setSslContext(sslBuilder.build());
                    stubsBuilder.setEnableHttps(true);
                } catch (IOException e) {
                    initialized.set(false);
                    return ErrorCreator.createError(
                            StringUtils.fromString("Failed to configure TLS/mTLS: " + e.getMessage()));
                }
            }

            // Configure API key authentication if provided
            if (hasApiKey) {
                stubsBuilder.addApiKey(() -> apiKeyValue);
                if (!hasMtls && !hasCaCert) {
                    // API key over default JVM TLS (public CA trust store)
                    stubsBuilder.setEnableHttps(true);
                }
                LOGGER.debug("API key authentication configured");
            }

            WorkflowServiceStubsOptions stubsOptions = stubsBuilder.build();
            serviceStubs = WorkflowServiceStubs.newServiceStubs(stubsOptions);

            // Create a DataConverter with a custom FailureConverter that replaces
            // "JavaSDK" source with "BallerinaSDK" in failure protos
            DataConverter dataConverter =
                    DefaultDataConverter.newDefaultInstance()
                            .withFailureConverter(new BallerinaFailureConverter());

            // Create workflow client
            io.temporal.client.WorkflowClientOptions clientOptions =
                    io.temporal.client.WorkflowClientOptions.newBuilder()
                                                            .setNamespace(ns)
                                                            .setDataConverter(dataConverter)
                                                            .setContextPropagators(
                                                                    List.of(new TraceContextPropagator()))
                                                            .build();
            workflowClient = WorkflowClient.newInstance(serviceStubs, clientOptions);

            // Create worker factory
            workerFactory = WorkerFactory.newInstance(workflowClient);

            // Create worker with options
            WorkerOptions workerOptions = WorkerOptions.newBuilder()
                                                       .setMaxConcurrentWorkflowTaskExecutionSize(
                                                               (int) maxConcurrentWorkflows)
                                                       .setMaxConcurrentActivityExecutionSize(
                                                               (int) maxConcurrentActivities)
                                                       .build();

            singletonWorker = workerFactory.newWorker(taskQueue, workerOptions);

            // WorkflowKind only tags instances for Temporal's own UI and CLI; listings match kinds on the memo.
            initWorkflowKindSearchAttribute(ns);

            // Parse and store global default activity retry policy
            defaultActivityRetryOptions = parseRetryPolicy(defaultRetryPolicy);
            LOGGER.debug("Default activity retry policy: maxAttempts={}",
                         defaultActivityRetryOptions.getMaximumAttempts());

            // Register dynamic workflow and activity adapters eagerly.
            // This must happen before workerFactory.start() is called.
            // The adapters route all workflow/activity invocations through PROCESS_REGISTRY
            // and ACTIVITY_REGISTRY, so processes can be registered at any time.
            singletonWorker.registerWorkflowImplementationTypes(BallerinaWorkflowAdapter.class);
            singletonWorker.registerActivitiesImplementations(new BallerinaActivityAdapter());
            LOGGER.debug("Registered dynamic workflow and activity adapters");

            LOGGER.debug("Singleton worker initialized successfully");
            return null;

        } catch (Exception e) {
            initialized.set(false);
            LOGGER.error("Failed to initialize singleton worker: {}", e.getMessage(), e);
            return ErrorCreator.createError(
                    StringUtils.fromString("Failed to initialize workflow worker: " + e.getMessage()));
        }
    }

    /**
     * Initialize an in-memory workflow worker using Temporal's TestWorkflowEnvironment. This mode does not require an
     * external server. Workflows are not persisted and will be lost on restart.
     *
     * @return null on success, error on failure
     */
    public static Object initInMemoryWorker(Environment env) {
        captureRuntime(env);
        suppressTemporalLogs();

        // What the previous connection could serve says nothing about this one: one JVM can hold an
        // in-memory runtime and later a real server.
        io.ballerina.lib.workflow.runtime.nativeimpl.VisibilityCompat.reset();

        if (!initialized.compareAndSet(false, true)) {
            LOGGER.debug("Singleton worker already initialized");
            return null;
        }

        try {
            inMemoryMode = true;
            taskQueue = "BALLERINA_WORKFLOW_TASK_QUEUE";
            serverUrl = "in-memory";
            serverNamespace = "default";

            LOGGER.debug("Initializing in-memory workflow worker with TestWorkflowEnvironment");

            // Create a DataConverter with a custom FailureConverter that replaces
            // "JavaSDK" source with "BallerinaSDK" in failure protos
            DataConverter dataConverter =
                    DefaultDataConverter.newDefaultInstance()
                            .withFailureConverter(new BallerinaFailureConverter());

            // Create the in-memory test environment with custom data converter
            // Time skipping off: the embedded engine differs from a real server in where the state
            // lives, not in how time passes. Left on (the SDK default) it jumps its clock to the
            // next timer deadline whenever every workflow is waiting, so `Context.currentTime`
            // reads into the future and a sleep finishes before anyone can see it happen.
            io.temporal.testing.TestEnvironmentOptions testOptions =
                    io.temporal.testing.TestEnvironmentOptions.newBuilder()
                                                              .setWorkflowClientOptions(
                                                                      io.temporal.client.WorkflowClientOptions
                                                                              .newBuilder()
                                                                              .setDataConverter(dataConverter)
                                                                              .setContextPropagators(List.of(
                                                                                      new TraceContextPropagator()))
                                                                              .build())
                                                              .setUseTimeskipping(false)
                                                              .build();
            testEnvironment = TestWorkflowEnvironment.newInstance(testOptions);

            // Extract components from the test environment
            workflowClient = testEnvironment.getWorkflowClient();
            workerFactory = testEnvironment.getWorkerFactory();
            serviceStubs = testEnvironment.getWorkflowServiceStubs();

            // Create worker with default options
            WorkerOptions workerOptions = WorkerOptions.newBuilder()
                                                       .setMaxConcurrentWorkflowTaskExecutionSize(100)
                                                       .setMaxConcurrentActivityExecutionSize(100)
                                                       .build();
            singletonWorker = testEnvironment.newWorker(taskQueue, workerOptions);

            // Set default activity retry options for in-memory mode (matches Ballerina defaults)
            defaultActivityRetryOptions = io.temporal.common.RetryOptions.newBuilder()
                                                                         .setInitialInterval(
                                                                                 java.time.Duration.ofSeconds(1))
                                                                         .setBackoffCoefficient(2.0)
                                                                         .setMaximumAttempts(1)
                                                                         .build();

            // Register dynamic workflow and activity adapters
            singletonWorker.registerWorkflowImplementationTypes(BallerinaWorkflowAdapter.class);
            singletonWorker.registerActivitiesImplementations(new BallerinaActivityAdapter());

            LOGGER.debug("In-memory workflow worker initialized successfully");
            return null;

        } catch (Exception e) {
            initialized.set(false);
            inMemoryMode = false;
            LOGGER.error("Failed to initialize in-memory worker: {}", e.getMessage(), e);
            return ErrorCreator.createError(
                    StringUtils.fromString("Failed to initialize in-memory workflow worker: " + e.getMessage()));
        }
    }

    /**
     * Register a workflow with the singleton program. Called from Ballerina code for each workflow.
     *
     * @param env              Environment for capturing runtime
     * @param workflowFunction The Ballerina workflow function pointer
     * @param workflowName     The name of the workflow (workflow type)
     * @param activities       Optional map of activity functions
     * @return true on success, error on failure
     */
    public static Object registerWorkflow(
            Environment env,
            BFunctionPointer workflowFunction,
            BString workflowName,
            Object activities) {

        // Use ModuleUtils to get the workflow module (set during initModule() in module.bal)
        // env.getCurrentModule() returns the caller's module, not ballerina/workflow
        synchronized (WorkflowWorkerNative.class) {
            if (ballerinaRuntime == null) {
                ballerinaRuntime = env.getRuntime();
            }
            if (workflowModule == null) {
                workflowModule = ModuleUtils.getModule();
            }
        }

        if (!initialized.get()) {
            return ErrorCreator.createError(
                    StringUtils.fromString("Workflow program not initialized. Module initialization may have failed."));
        }

        if (singletonWorker == null) {
            return ErrorCreator.createError(
                    StringUtils.fromString("Workflow program is null. Initialization may have failed."));
        }

        try {
            String workflowType = WORKFLOW_TYPE_PREFIX + workflowName.getValue();
            LOGGER.debug("Registering workflow: {}", workflowType);

            // Atomically register — putIfAbsent returns the existing value (non-null) if
            // a workflow with this name is already registered, null if insertion succeeded.
            WorkflowFunctionRef existing = PROCESS_REGISTRY.putIfAbsent(workflowType,
                    WorkflowFunctionRef.of(workflowFunction));
            if (existing != null) {
                return ErrorCreator.createError(
                        StringUtils.fromString("Workflow with name '" + workflowType + "' is already registered"));
            }

            // Register activities if provided
            if (activities != null) {
                @SuppressWarnings("unchecked")
                BMap<BString, BFunctionPointer> activityMap = (BMap<BString, BFunctionPointer>) activities;
                for (BString activityName : activityMap.getKeys()) {
                    BFunctionPointer activityFunc = activityMap.get(activityName);
                    registerActivity(workflowType, activityName.getValue(),
                            WorkflowFunctionRef.of(activityFunc), true);
                }
            }

            // Extract and register events from the workflow function signature
            List<EventInfo> events = EventExtractor.extractEvents(workflowFunction, workflowType);
            if (!events.isEmpty()) {
                List<String> eventNames = new ArrayList<>();
                for (EventInfo event : events) {
                    eventNames.add(event.fieldName());
                }
                EVENT_REGISTRY.put(workflowType, eventNames);
                LOGGER.debug("Registered {} events for process: {}", eventNames.size(), workflowType);
            }

            return true;

        } catch (Exception e) {
            LOGGER.error("Failed to register workflow {}: {}", workflowName.getValue(), e.getMessage(), e);
            return ErrorCreator.createError(
                    StringUtils.fromString("Failed to register workflow: " + e.getMessage()));
        }
    }

    /**
     * Registers a durable agent's runner workflow: a regular workflow registration whose type is
     * additionally marked as an agent workflow, so the adapter injects the native agent context
     * handle as the first argument and arms the agent update handler. Called by
     * {@code DurableAgentNative.registerDurableAgentRunner} for object-model agents and directly
     * by the module's unit tests (the compiler plugin does not run on the workflow package
     * itself).
     *
     * @param env              the Ballerina runtime environment
     * @param workflowFunction the agent workflow function (first parameter is the context handle)
     * @param workflowName     the unprefixed workflow name
     * @param activities       optional activity function pointers used by the agent
     * @return {@code true} on success, or a BError
     */
    public static Object registerAgentWorkflow(
            Environment env,
            BFunctionPointer workflowFunction,
            BString workflowName,
            Object activities) {
        Object result = registerWorkflow(env, workflowFunction, workflowName, activities);
        if (result instanceof Boolean registered && registered) {
            AGENT_WORKFLOW_TYPES.add(WORKFLOW_TYPE_PREFIX + workflowName.getValue());
        }
        return result;
    }

    /**
     * Registers the workflows, activities, and human tasks described by the packed workflow
     * descriptor ({@code workflow.def.json}, generated by the compiler plugin) as symbol
     * references. Idempotent: names already registered directly keep their registration.
     */
    private static void registerFromDescriptor() {
        Object descriptorDoc =
                io.ballerina.lib.workflow.runtime.nativeimpl.WorkflowDescriptorNative.readPackedDescriptor();
        if (!(descriptorDoc instanceof BMap<?, ?> document)) {
            return;
        }
        Object workflows = document.get(DescriptorFields.WORKFLOWS);
        if (!(workflows instanceof BArray workflowArray)) {
            return;
        }
        for (long i = 0; i < workflowArray.getLength(); i++) {
            if (workflowArray.get(i) instanceof BMap<?, ?> workflow) {
                registerDescriptorWorkflow(workflow);
            }
        }
    }

    private static void registerDescriptorWorkflow(BMap<?, ?> workflow) {
        String name = stringField(workflow, DescriptorFields.NAME);
        if (name == null) {
            return;
        }
        String workflowType = WORKFLOW_TYPE_PREFIX + name;
        WorkflowFunctionRef ref = symbolRefOf(workflow.get(DescriptorFields.FUNCTION));
        if (ref == null) {
            LOGGER.warn("Descriptor workflow '{}' could not be resolved to a function symbol; skipping", name);
        } else if (PROCESS_REGISTRY.putIfAbsent(workflowType, ref) == null) {
            LOGGER.debug("Registered workflow from descriptor: {}", workflowType);
            List<EventInfo> events = EventExtractor.extractEvents(ref.getType(), workflowType);
            if (!events.isEmpty()) {
                List<String> eventNames = new ArrayList<>();
                for (EventInfo event : events) {
                    eventNames.add(event.fieldName());
                }
                EVENT_REGISTRY.put(workflowType, eventNames);
            }
        }

        Object activities = workflow.get(DescriptorFields.ACTIVITIES);
        if (activities instanceof BArray activityArray) {
            for (long i = 0; i < activityArray.getLength(); i++) {
                if (!(activityArray.get(i) instanceof BMap<?, ?> activity)) {
                    continue;
                }
                String activityName = stringField(activity, DescriptorFields.NAME);
                if (activityName == null) {
                    continue;
                }
                WorkflowFunctionRef activityRef =
                        symbolRefOf(activity.get(DescriptorFields.FUNCTION));
                if (activityRef == null) {
                    LOGGER.warn("Descriptor activity '{}.{}' could not be resolved to a function symbol; skipping",
                            name, activityName);
                    continue;
                }
                registerActivity(workflowType, activityName, activityRef, false);
            }
        }

        Object humanTasks = workflow.get(DescriptorFields.HUMAN_TASKS);
        if (humanTasks instanceof BArray taskArray) {
            for (long i = 0; i < taskArray.getLength(); i++) {
                if (taskArray.get(i) instanceof BMap<?, ?> task) {
                    String taskName = stringField(task, DescriptorFields.NAME);
                    if (taskName != null) {
                        // Store the prefixed Temporal workflow type — the form awaitHumanTask
                        // registers and the adapter's routing check reads.
                        HUMANTASK_REGISTRY.add(HUMANTASK_TYPE_PREFIX + name + "." + taskName);
                    }
                }
            }
        }
    }

    /**
     * Builds a symbol reference from a descriptor {@code function} binding
     * ({@code {module: "org/mod", version: "<major>", name: "fn"}}), resolving the function's
     * type through the module's value creator — the same lookup {@code Runtime.callFunction}
     * uses to invoke it later.
     */
    private static WorkflowFunctionRef symbolRefOf(Object functionField) {
        if (!(functionField instanceof BMap<?, ?> fn)) {
            return null;
        }
        String moduleQName = stringField(fn, DescriptorFields.MODULE);
        String version = stringField(fn, DescriptorFields.VERSION);
        String functionName = stringField(fn, DescriptorFields.NAME);
        if (moduleQName == null || version == null || functionName == null) {
            return null;
        }
        int slash = moduleQName.indexOf('/');
        if (slash <= 0 || slash == moduleQName.length() - 1) {
            return null;
        }
        Module module = new Module(moduleQName.substring(0, slash), moduleQName.substring(slash + 1), version);
        FunctionType functionType = lookupFunctionType(module, functionName);
        if (functionType == null) {
            return null;
        }
        return WorkflowFunctionRef.symbolic(module, functionName, functionType);
    }

    /**
     * Resolves a module-level function's type through the module's generated value creator —
     * mirroring {@code BalRuntime.callFunction}'s lookup, including the testable-module
     * fallback that {@code bal test} runs need.
     */
    private static FunctionType lookupFunctionType(Module module, String functionName) {
        try {
            return io.ballerina.runtime.internal.values.ValueCreator.getValueCreator(
                    io.ballerina.runtime.internal.values.ValueCreator.getLookupKey(
                            module.getOrg(), module.getName(), module.getMajorVersion(), false))
                    .getFunctionType(functionName);
        } catch (RuntimeException e) {
            try {
                return io.ballerina.runtime.internal.values.ValueCreator.getValueCreator(
                        io.ballerina.runtime.internal.values.ValueCreator.getLookupKey(
                                module.getOrg(), module.getName(), module.getMajorVersion(), true))
                        .getFunctionType(functionName);
            } catch (RuntimeException inner) {
                LOGGER.warn("Function '{}' not found in module {} ({}): {}", functionName, module,
                        inner.getClass().getSimpleName(), inner.getMessage());
                return null;
            }
        }
    }

    private static String stringField(BMap<?, ?> map, BString field) {
        Object value = map.get(field);
        return value instanceof BString bString ? bString.getValue() : null;
    }

    /**
     * Returns whether the given (already {@code workflow-}-prefixed) type is registered on this
     * worker as a durable agent workflow.
     *
     * @param workflowType the full workflow type
     * @return {@code true} when the type was registered via {@link #registerAgentWorkflow}
     */
    public static boolean isAgentWorkflowType(String workflowType) {
        return AGENT_WORKFLOW_TYPES.contains(workflowType);
    }

    /**
     * Returns whether the given (already {@code workflow-}-prefixed) type is registered on this
     * worker at all.
     *
     * @param workflowType the full workflow type
     * @return {@code true} when a process function is registered under the type
     */
    public static boolean isRegisteredWorkflowType(String workflowType) {
        return PROCESS_REGISTRY.containsKey(workflowType);
    }

    /**
     * Creates a wrapper BObject for a process function. This allows the process function to be treated like a service
     * object. /** Start the singleton worker. This begins polling for workflow and activity tasks.
     *
     * @return null on success, error on failure
     */
    public static Object startSingletonWorker() {
        if (!initialized.get()) {
            return ErrorCreator.createError(
                    StringUtils.fromString("Worker not initialized. Call initSingletonWorker first."));
        }

        if (!started.compareAndSet(false, true)) {
            LOGGER.debug("Singleton worker already started");
            return null;
        }

        // Register everything the packed workflow descriptor (workflow.def.json) describes —
        // workflows, their activities, and human tasks — as symbol references resolved from
        // the descriptor's coordinates. Runs before the worker starts polling so every
        // described type is routable; direct registrations (module tests, agent runners)
        // already in the registries take precedence.
        registerFromDescriptor();

        try {
            LOGGER.debug("Starting singleton worker for task queue: {}", taskQueue);

            if (inMemoryMode && testEnvironment != null) {
                // In-memory mode: use TestWorkflowEnvironment.start()
                testEnvironment.start();
                LOGGER.debug("In-memory worker started successfully");
            } else {
                // Normal mode: start synchronously so initialization failures
                // are propagated to the caller.
                workerFactory.start();
            }

            LOGGER.debug("Singleton worker started successfully");
            return null;

        } catch (Exception e) {
            started.set(false);
            String context = "url=" + serverUrl + ", namespace=" + serverNamespace + ", taskQueue=" + taskQueue;
            if (e instanceof io.grpc.StatusRuntimeException) {
                io.grpc.Status status = ((io.grpc.StatusRuntimeException) e).getStatus();
                LOGGER.error("Failed to start worker [{}]: gRPC {} - {} ({})",
                             context, status.getCode(), status.getDescription(), e.getMessage(), e);
                if (status.getCode() == io.grpc.Status.Code.UNAVAILABLE) {
                    LOGGER.error("Hint: UNAVAILABLE usually means the Temporal server at '{}' is not running "
                                         + "or is unreachable. Verify the server is up and the URL/port are correct.",
                                 serverUrl);
                }
            } else {
                LOGGER.error("Failed to start worker [{}]: {}", context, e.getMessage(), e);
            }
            return ErrorCreator.createError(
                    StringUtils.fromString("Failed to start worker: " + e.getMessage()));
        }
    }

    /**
     * Stop the singleton worker gracefully.
     *
     * @return null on success, error on failure
     */
    public static Object stopSingletonWorker() {
        if (!started.get()) {
            return null;
        }

        try {
            // At info: a drain can take up to the timeout below, so an operator watching a
            // shutdown should see why the process is not gone yet.
            LOGGER.info("Stopping the workflow worker, draining work in progress");

            if (inMemoryMode && testEnvironment != null) {
                // In-memory mode: use TestWorkflowEnvironment.close()
                testEnvironment.close();
                testEnvironment = null;
                LOGGER.debug("In-memory worker closed");
            } else {
                if (workerFactory != null) {
                    workerFactory.shutdown();
                    workerFactory.awaitTermination(30, TimeUnit.SECONDS);
                    LOGGER.info("Workflow worker stopped; work in progress was drained");
                }

                if (serviceStubs != null) {
                    serviceStubs.shutdown();
                }
            }

            started.set(false);
            LOGGER.debug("Singleton worker stopped");
            return null;

        } catch (Exception e) {
            LOGGER.error("Error stopping worker: {}", e.getMessage(), e);
            return ErrorCreator.createError(
                    StringUtils.fromString("Failed to stop worker: " + e.getMessage()));
        }
    }

    /**
     * Forcefully stops the singleton workflow worker by interrupting in-flight tasks. Uses
     * {@code WorkerFactory.shutdownNow()} instead of the graceful {@code shutdown()}, then awaits termination to ensure
     * all JVM threads exit before returning. In-memory mode falls back to {@link #stopSingletonWorker()}
     * (TestWorkflowEnvironment does not distinguish between graceful and immediate shutdown).
     *
     * @return null on success, error on failure
     */
    public static Object stopSingletonWorkerNow() {
        if (!started.get()) {
            return null;
        }

        try {
            LOGGER.debug("Force-stopping singleton worker (shutdownNow)...");

            if (inMemoryMode && testEnvironment != null) {
                // In-memory mode: TestWorkflowEnvironment has no shutdownNow API; close() is sufficient.
                testEnvironment.close();
                testEnvironment = null;
                LOGGER.debug("In-memory worker closed (immediate)");
            } else {
                if (workerFactory != null) {
                    workerFactory.shutdownNow();
                    workerFactory.awaitTermination(10, TimeUnit.SECONDS);
                }

                if (serviceStubs != null) {
                    serviceStubs.shutdown();
                }
            }

            started.set(false);
            LOGGER.debug("Singleton worker force-stopped");
            return null;

        } catch (Exception e) {
            LOGGER.error("Error force-stopping worker: {}", e.getMessage(), e);
            return ErrorCreator.createError(
                    StringUtils.fromString("Failed to force-stop worker: " + e.getMessage()));
        }
    }

    /**
     * Get the singleton WorkflowClient for starting workflows.
     *
     * @return the WorkflowClient or null if not initialized
     */
    public static WorkflowClient getWorkflowClient() {
        return workflowClient;
    }

    /**
     * The worker this process polls with, or null before it is initialized. Tests replay histories against it.
     *
     * @return the worker
     */
    public static Worker getWorker() {
        return singletonWorker;
    }

    /** Set only when the WorkflowKind search attribute is confirmed on the cluster. */
    private static volatile boolean kindSearchAttributeReady = false;

    public static final String WORKFLOW_KIND_ATTRIBUTE = "WorkflowKind";

    /** The search-attribute key every start stamps when the cluster is known to accept it. */
    public static final io.temporal.common.SearchAttributeKey<String> WORKFLOW_KIND_KEY =
            io.temporal.common.SearchAttributeKey.forKeyword(WORKFLOW_KIND_ATTRIBUTE);

    /**
     * Whether starts may stamp the WorkflowKind search attribute: true only on a real server that
     * accepted (or already had) the attribute. The memo kind is always written regardless — this
     * gates the *indexed* copy that visibility queries can filter on.
     */
    public static boolean isKindSearchAttributeReady() {
        return kindSearchAttributeReady;
    }

    // Tags are cosmetic, so this runs off the startup path: check first, register only when the attribute is missing.
    private static void initWorkflowKindSearchAttribute(String namespace) {
        kindSearchAttributeReady = false;
        Thread.ofVirtual().name("workflow-kind-attribute").start(() -> {
            if (isKindSearchAttributeKeyword(namespace)) {
                kindSearchAttributeReady = true;
                LOGGER.debug("Using the existing WorkflowKind search attribute");
                return;
            }
            String failure = registerKindSearchAttribute(namespace);
            if (failure == null) {
                kindSearchAttributeReady = true;
                LOGGER.info("Registered the WorkflowKind search attribute");
            } else {
                LOGGER.info("The WorkflowKind search attribute is not available ({}); instances are not tagged with it",
                        failure);
            }
        });
    }

    // STARTS_WITH is accepted only on a Keyword attribute, so a WorkflowKind of another type does not count.
    private static boolean isKindSearchAttributeKeyword(String namespace) {
        try {
            serviceStubs.blockingStub()
                    .withDeadlineAfter(GET_INFO_DEADLINE_SECONDS, TimeUnit.SECONDS)
                    .countWorkflowExecutions(CountWorkflowExecutionsRequest.newBuilder()
                            .setNamespace(namespace)
                            .setQuery(WORKFLOW_KIND_ATTRIBUTE + " STARTS_WITH 'W'")
                            .build());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // Null when registered; otherwise why not. An admin call, which Temporal Cloud refuses to integration credentials.
    private static String registerKindSearchAttribute(String namespace) {
        io.temporal.serviceclient.OperatorServiceStubs operator = null;
        try {
            // The worker's own options, so the call carries its API key and TLS; the raw channel carries neither.
            operator = io.temporal.serviceclient.OperatorServiceStubs.newServiceStubs(
                    io.temporal.serviceclient.OperatorServiceStubsOptions.newBuilder(serviceStubs.getOptions())
                            .validateAndBuildWithDefaults());
            operator.blockingStub()
                    .withDeadlineAfter(GET_INFO_DEADLINE_SECONDS, TimeUnit.SECONDS)
                    .addSearchAttributes(io.temporal.api.operatorservice.v1.AddSearchAttributesRequest.newBuilder()
                            .setNamespace(namespace)
                            .putSearchAttributes(WORKFLOW_KIND_ATTRIBUTE,
                                    io.temporal.api.enums.v1.IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD)
                            .build());
            return null;
        } catch (io.grpc.StatusRuntimeException e) {
            // The check above found no Keyword attribute, so an existing one has another type.
            return e.getStatus().getCode() == io.grpc.Status.Code.ALREADY_EXISTS
                    ? "WorkflowKind exists with a type other than Keyword" : e.getStatus().getCode().name();
        } catch (Exception e) {
            return e.getMessage();
        } finally {
            if (operator != null) {
                operator.shutdown();
            }
        }
    }

    /**
     * Get the task queue name.
     *
     * @return the task queue name
     */
    public static String getTaskQueue() {
        return taskQueue;
    }

    // The engine endpoint this runtime is connected to, or in-memory for the embedded engine.
    public static String getServerUrl() {
        return serverUrl;
    }

    /**
     * Check if the worker is running in in-memory mode.
     *
     * @return true if in-memory mode is active
     */
    public static boolean isInMemoryMode() {
        return inMemoryMode;
    }

    /**
     * Gets the service registry for testing purposes.
     *
     * @return the service registry map
     */
    public static Map<String, BObject> getServiceRegistry() {
        return Collections.unmodifiableMap(SERVICE_REGISTRY);
    }

    /**
     * Registers {@code taskName} as a human task workflow type.
     *
     * <p>After registration, any Temporal child workflow started with
     * {@code workflowType == taskName} is routed to the built-in human task execution path inside
     * {@link BallerinaWorkflowAdapter}.
     *
     * <p>Registration is idempotent: re-registering the same name is a no-op
     * and returns {@code true}.
     *
     * @param taskName the task name (also the Temporal workflow type)
     * @return {@code true} on success
     */
    public static Object registerHumanTask(BString taskName) {
        HUMANTASK_REGISTRY.add(taskName.getValue());
        LOGGER.debug("[WorkflowWorkerNative] Registered human task type: {}", taskName.getValue());
        return true;
    }

    /**
     * Returns an unmodifiable view of the registered human task names. Exposed for testing and introspection.
     */
    public static Set<String> getHumanTaskRegistry() {
        return Collections.unmodifiableSet(HUMANTASK_REGISTRY);
    }

    /**
     * Records the expected result type of a human task workflow type so {@code completeHumanTask} can validate
     * completion payloads. Called by {@code awaitHumanTask} when a task is created.
     *
     * @param humanTaskType the human task workflow type (e.g. {@code humantask-order.approve})
     * @param resultType    the expected result type {@code T} of the {@code awaitHumanTask} call site
     */
    public static void registerHumanTaskResultType(String humanTaskType, Type resultType) {
        if (humanTaskType != null && resultType != null) {
            HUMANTASK_RESULT_TYPES.put(humanTaskType, resultType);
        }
    }

    /**
     * Returns the expected result type for a human task workflow type, or {@code null} if it is not known in this JVM.
     *
     * @param humanTaskType the human task workflow type (e.g. {@code humantask-order.approve})
     * @return the expected result type, or {@code null}
     */
    /**
     * Returns the expected result type registered for a human task type, or {@code null} when unknown.
     * The type is registered lazily by the worker that executed {@code awaitHumanTask}, so in a
     * multi-worker deployment another worker may not have it — callers treat a {@code null} as
     * "skip the pre-validation"; the authoritative type check still happens when the completion
     * payload crosses into the waiting workflow (ballerina-library#8866).
     */
    public static Type getHumanTaskResultType(String humanTaskType) {
        return humanTaskType == null ? null : HUMANTASK_RESULT_TYPES.get(humanTaskType);
    }

    /**
     * Registers a review-activity child workflow type (the {@code reviewactivity-} prefix followed by the
     * reviewed activity's qualified name). Called lazily from
     * {@link io.ballerina.lib.workflow.context.WorkflowContextNative} when a review is started for an activity.
     * Idempotent — safe to call on every review creation. Dispatch also accepts unseen {@code reviewactivity-*}
     * types by prefix, so a review child landing on a worker that never started one still executes.
     */
    public static void ensureReviewActivityRegistered(String reviewTypeName) {
        REVIEW_ACTIVITY_REGISTRY.add(reviewTypeName);
    }

    /**
     * Returns an unmodifiable view of the review-activity workflow types registry. Exposed for testing and
     * introspection.
     */
    public static Set<String> getReviewActivityRegistry() {
        return Collections.unmodifiableSet(REVIEW_ACTIVITY_REGISTRY);
    }

    /**
     * Registers one activity under the name the Temporal activity type uses — its plain name —
     * and under the legacy {@code <workflowType>.<activity>} name, so an execution recorded
     * before the rename still resolves. Also records the calling workflow, which the metadata
     * document reports per workflow.
     *
     * @param workflowType the calling workflow's Temporal type
     * @param activityName the activity's plain name
     * @param activityRef  the resolved implementation
     * @param replace      whether an existing registration should be overwritten
     */
    private static void registerActivity(String workflowType, String activityName,
                                         WorkflowFunctionRef activityRef, boolean replace) {
        WorkflowFunctionRef existing = ACTIVITY_REGISTRY.get(activityName);
        if (existing != null && !existing.refersToSameFunctionAs(activityRef)) {
            // Two different functions claiming one plain name — possible when packages that
            // define the same activity name share a task queue. One of them will serve every
            // call, so say which: during an incident this warning is what explains why the
            // wrong code ran, and it must not claim the opposite of what the registry did.
            // Registering the same activity from a second workflow of the same package is
            // not a collision.
            if (replace) {
                LOGGER.warn("Activity '{}' was registered as {}; the registration from workflow "
                        + "'{}' ({}) replaces it, and now serves every call scheduled under this "
                        + "name — including calls from workflows registered earlier. Activity "
                        + "names must be unique across the packages sharing a task queue.",
                        activityName, existing, workflowType, activityRef);
            } else {
                LOGGER.warn("Activity '{}' is already registered as {}; the registration from "
                        + "workflow '{}' ({}) does not replace it. Activity names must be unique "
                        + "across the packages sharing a task queue.",
                        activityName, existing, workflowType, activityRef);
            }
        }
        String legacyName = workflowType + "." + activityName;
        if (replace) {
            ACTIVITY_REGISTRY.put(activityName, activityRef);
            ACTIVITY_REGISTRY.put(legacyName, activityRef);
        } else {
            ACTIVITY_REGISTRY.putIfAbsent(activityName, activityRef);
            ACTIVITY_REGISTRY.putIfAbsent(legacyName, activityRef);
        }
        ACTIVITY_OWNERS.computeIfAbsent(activityName, name -> ConcurrentHashMap.newKeySet()).add(workflowType);
        LOGGER.debug("Registered activity: {} (also as {})", activityName, legacyName);
    }

    /**
     * Gets the activity registry for testing purposes.
     *
     * @return the activity registry map
     */
    public static Map<String, WorkflowFunctionRef> getActivityRegistry() {
        return Collections.unmodifiableMap(ACTIVITY_REGISTRY);
    }

    /**
     * The workflow types that declare each activity, by plain activity name.
     *
     * @return the activity ownership map
     */
    public static Map<String, Set<String>> getActivityOwners() {
        return Collections.unmodifiableMap(ACTIVITY_OWNERS);
    }

    /**
     * Gets the process registry for testing purposes.
     *
     * @return the process registry map
     */
    public static Map<String, WorkflowFunctionRef> getProcessRegistry() {
        return Collections.unmodifiableMap(PROCESS_REGISTRY);
    }

    /**
     * Gets the event registry for testing purposes.
     *
     * @return the event registry map (process name to list of event names)
     */
    public static Map<String, List<String>> getEventRegistry() {
        return Collections.unmodifiableMap(EVENT_REGISTRY);
    }

    /**
     * Convert Ballerina types to Java types for Temporal serialization.
     *
     * @param ballerinaValue the Ballerina value to convert
     * @return the Java equivalent
     */
    static Object convertBallerinaToJavaType(Object ballerinaValue) {
        return TypesUtil.convertBallerinaToJavaType(ballerinaValue);
    }

    /**
     * Gets the global default activity retry options configured via WorkerConfig.
     *
     * @return the default retry options, or null if not configured
     */
    public static io.temporal.common.RetryOptions getDefaultActivityRetryOptions() {
        return defaultActivityRetryOptions;
    }

    /**
     * Parses a Ballerina ActivityRetryPolicy BMap into Temporal RetryOptions.
     *
     * @param retryMap the Ballerina retry policy record
     * @return the parsed RetryOptions
     */
    @SuppressWarnings("unchecked")
    public static io.temporal.common.RetryOptions parseRetryPolicy(BMap<BString, Object> retryMap) {
        io.temporal.common.RetryOptions.Builder retryBuilder = io.temporal.common.RetryOptions.newBuilder();

        Object initialInterval = retryMap.get(StringUtils.fromString("initialIntervalInSeconds"));
        if (initialInterval instanceof Long intervalVal) {
            if (intervalVal <= 0) {
                throw new IllegalArgumentException(
                        "initialIntervalInSeconds must be a positive integer, got " + intervalVal);
            }
            retryBuilder.setInitialInterval(java.time.Duration.ofSeconds(intervalVal));
        }

        Object backoff = retryMap.get(StringUtils.fromString("backoffCoefficient"));
        if (backoff instanceof io.ballerina.runtime.api.values.BDecimal) {
            double backoffVal = ((io.ballerina.runtime.api.values.BDecimal) backoff).floatValue();
            if (backoffVal < 1.0) {
                throw new IllegalArgumentException(
                        "backoffCoefficient must be >= 1.0, got " + backoffVal);
            }
            retryBuilder.setBackoffCoefficient(backoffVal);
        }

        Object maxInterval = retryMap.get(StringUtils.fromString("maximumIntervalInSeconds"));
        if (maxInterval instanceof Long maxIntervalVal) {
            if (maxIntervalVal <= 0) {
                throw new IllegalArgumentException(
                        "maximumIntervalInSeconds must be a positive integer, got " + maxIntervalVal);
            }
            retryBuilder.setMaximumInterval(java.time.Duration.ofSeconds(maxIntervalVal));
        }

        Object maxAttempts = retryMap.get(StringUtils.fromString("maximumAttempts"));
        if (maxAttempts instanceof Long maxAttemptsLong) {
            if (maxAttemptsLong < 0) {
                throw new IllegalArgumentException(
                        "maximumAttempts must be a non-negative integer, got " + maxAttemptsLong);
            }
            retryBuilder.setMaximumAttempts(Math.toIntExact(maxAttemptsLong));
        }

        return retryBuilder.build();
    }

    /**
     * Convert Java types to Ballerina types.
     *
     * @param javaValue the Java value to convert
     * @return the Ballerina equivalent
     */
    static Object convertJavaToBallerinaType(Object javaValue) {
        return TypesUtil.convertJavaToBallerinaType(javaValue);
    }

    /**
     * Returns {@code true} when the given activity parameter's declared type is an object type (e.g. a
     * {@code client object}). Used to disambiguate {@code "connection:<name>"} marker strings from genuine string
     * arguments that happen to begin with the same prefix: only object-typed parameters trigger registry lookup.
     *
     * <p>Type references (named types, intersections introduced by client
     * declarations, etc.) are dereferenced with bounded depth before checking the tag.
     */
    public static boolean isObjectParam(Parameter param) {
        return isObjectType(param.type, 0);
    }

    /**
     * Returns {@code true} if the type, after dereferencing references and descending into union members (bounded depth
     * to defeat pathological cycles), contains an object/service type. Used to detect client-object parameters
     * including unions like {@code soap11:Client|soap12:Client}.
     */
    private static boolean isObjectType(io.ballerina.runtime.api.types.Type t, int depth) {
        if (t == null || depth > 16) {
            return false;
        }
        if (t instanceof io.ballerina.runtime.api.types.ReferenceType ref) {
            io.ballerina.runtime.api.types.Type next = ref.getReferredType();
            if (next != t) {
                return isObjectType(next, depth + 1);
            }
        }
        int tag = t.getTag();
        if (tag == TypeTags.OBJECT_TYPE_TAG || tag == TypeTags.SERVICE_TAG) {
            return true;
        }
        if (tag == TypeTags.UNION_TAG && t instanceof io.ballerina.runtime.api.types.UnionType ut) {
            for (io.ballerina.runtime.api.types.Type member : ut.getMemberTypes()) {
                if (isObjectType(member, depth + 1)) {
                    return true;
                }
            }
        }
        if (tag == TypeTags.INTERSECTION_TAG
                && t instanceof io.ballerina.runtime.api.types.IntersectionType it) {
            for (io.ballerina.runtime.api.types.Type member : it.getConstituentTypes()) {
                if (isObjectType(member, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns {@code true} when the given runtime type can include {@code nil}.
     */
    private static boolean isNilableType(io.ballerina.runtime.api.types.Type t, int depth) {
        if (t == null || depth > 16) {
            return false;
        }
        if (t instanceof io.ballerina.runtime.api.types.ReferenceType ref) {
            io.ballerina.runtime.api.types.Type next = ref.getReferredType();
            if (next != t) {
                return isNilableType(next, depth + 1);
            }
        }
        int tag = t.getTag();
        if (tag == TypeTags.NULL_TAG) {
            return true;
        }
        if (tag == TypeTags.UNION_TAG && t instanceof io.ballerina.runtime.api.types.UnionType ut) {
            for (io.ballerina.runtime.api.types.Type member : ut.getMemberTypes()) {
                if (isNilableType(member, depth + 1)) {
                    return true;
                }
            }
        }
        if (tag == TypeTags.INTERSECTION_TAG
                && t instanceof io.ballerina.runtime.api.types.IntersectionType it) {
            for (io.ballerina.runtime.api.types.Type member : it.getConstituentTypes()) {
                if (isNilableType(member, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Registers a module-level {@code final} {@code client object} variable so it can be referenced from inside
     * activities via the {@code "connection:<name>"} wire marker. Called from generated module-init code emitted by the
     * workflow compiler plugin (see {@code wfInternal:registerConnection}).
     *
     * <p>Idempotent for an exact (name, object) pair; returns a Ballerina error if a
     * <em>different</em> object is already registered under the same name (which would
     * indicate an internal compiler-plugin bug, since module-level identifiers are unique by language rule).
     *
     * @param env        the caller environment, used to qualify the module-level name
     * @param name       the Ballerina variable name (qualified with caller module for storage)
     * @param connection the client object reference
     * @return {@code true} on success, or a {@code BError} on a duplicate-name collision
     */
    public static Object registerConnection(Environment env, BString name, BObject connection) {
        String key = buildConnectionKey(env.getCurrentModule(), name.getValue());
        BObject existing = CONNECTION_REGISTRY.putIfAbsent(key, connection);
        if (existing != null && existing != connection) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "A different client is already registered under name '" + key + "'."));
        }
        return true;
    }

    /**
     * Returns the registered name of the given client by identity, or {@code null} if the client has not been
     * registered. Performs a linear identity scan of the connection map; this is fine because the number of
     * module-level clients is small and the lookup runs at most once per activity argument.
     */
    public static String getConnectionName(BObject connection) {
        for (Map.Entry<String, BObject> e : CONNECTION_REGISTRY.entrySet()) {
            if (e.getValue() == connection) {
                return e.getKey();
            }
        }
        return null;
    }

    private static String buildConnectionKey(Module module, String name) {
        if (module == null) {
            return name;
        }
        return module.getOrg() + "/" + module.getName() + ":" + name;
    }

    /**
     * Registers the {@code ai:ModelProvider} client used by an agent workflow's built-in LLM activities. Called at
     * runtime when the object-model runner builds the agent (via {@code AgentContextNative.registerModel}) with the
     * agent's full workflow type as the key.
     *
     * @param workflowType the agent's full workflow type (already {@code workflow-}-prefixed)
     * @param model        the model provider client object
     */
    public static void putAgentModel(String workflowType, BObject model) {
        AGENT_MODEL_REGISTRY.put(workflowType, model);
        LOGGER.debug("Registered agent model provider for: {}", workflowType);
    }

    /**
     * Stores an AI tool function pointer under the agent's full workflow type. Called at module init for declared
     * tools and at runtime when the object-model runner registers the agent's tools.
     *
     * @param workflowType the agent's full workflow type (already {@code workflow-}-prefixed)
     * @param toolName     the tool's advertised name
     * @param tool         the tool function pointer
     */
    public static void putAgentTool(String workflowType, String toolName, BFunctionPointer tool) {
        putAgentTool(workflowType, toolName, tool, false);
    }

    /**
     * Registers an AI tool, recording whether it is an MCP tool: MCP callers take a single
     * {@code mcp:CallToolParams} argument, so {@code executeAgentTool} must wrap the model's
     * arguments accordingly before delegating to {@code ai:executeTool}.
     *
     * @param workflowType the agent workflow type
     * @param toolName     the tool name advertised to the model
     * @param tool         the tool function pointer
     * @param mcpTool      whether the tool comes from an MCP toolkit
     */
    public static void putAgentTool(String workflowType, String toolName, BFunctionPointer tool, boolean mcpTool) {
        String key = workflowType + "." + toolName;
        AGENT_TOOL_REGISTRY.put(key, tool);
        if (mcpTool) {
            AGENT_MCP_TOOLS.add(key);
        } else {
            AGENT_MCP_TOOLS.remove(key);
        }
    }

    /**
     * Whether the registered tool is an MCP tool (its caller takes {@code mcp:CallToolParams}).
     *
     * @param agentName the agent workflow type
     * @param toolName  the tool name
     * @return true when the tool was registered from an MCP toolkit
     */
    public static boolean isAgentMcpTool(BString agentName, BString toolName) {
        return AGENT_MCP_TOOLS.contains(agentName.getValue() + "." + toolName.getValue());
    }

    /**
     * Resolves the registered AI tool function pointer for the built-in {@code executeAgentTool} activity, whose
     * Ballerina body delegates execution to {@code ai:executeTool} (typed argument conversion and {@code ai:Context}
     * injection are handled by the ai module).
     *
     * @param agentName the agent's full workflow type
     * @param toolName  the tool's advertised name
     * @return the tool function pointer, or a {@code BError} when not registered
     */
    public static Object getAgentToolFunction(BString agentName, BString toolName) {
        String key = agentName.getValue() + "." + toolName.getValue();
        BFunctionPointer tool = AGENT_TOOL_REGISTRY.get(key);
        if (tool == null) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Agent tool '" + toolName.getValue() + "' is not registered on this worker for '"
                            + agentName.getValue() + "'."));
        }
        return tool;
    }

    /**
     * Returns the model provider registered for the given agent workflow type. Called from the built-in
     * {@code llmChat} activity, which receives the full workflow type (already {@code workflow-}-prefixed).
     *
     * @param agentWorkflowType the agent's full workflow type
     * @return the registered model provider, or a {@code BError} when none is registered
     */
    public static Object getAgentModel(BString agentWorkflowType) {
        BObject model = AGENT_MODEL_REGISTRY.get(agentWorkflowType.getValue());
        if (model == null) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "No model provider is registered for agent '" + agentWorkflowType.getValue()
                            + "'. Define a module-level final ai:ModelProvider variable in the agent's module."));
        }
        return model;
    }

    /**
     * Gets error details from a Ballerina error as a serializable map.
     *
     * @param error the Ballerina error
     * @return a map representation of the error
     */
    static Map<String, Object> getErrorMap(BError error) {
        Map<String, Object> errorMap = new HashMap<>();
        errorMap.put(TypesUtil.ERROR_MARKER, true);
        errorMap.put(TypesUtil.ERROR_MESSAGE, error.getMessage());
        Object details = error.getDetails();
        if (details != null) {
            errorMap.put("details", convertBallerinaToJavaType(details));
        }
        return errorMap;
    }

    /**
     * Create a new instance of a service object based on a template service object. This creates a
     * per-workflow-instance copy to avoid state sharing. Used for backward compatibility with service-based workflows.
     *
     * @param templateService The template service object to clone
     * @return A new instance of the same service type
     */
    private static BObject createServiceInstance(BObject templateService) {
        if (templateService == null) {
            return null;
        }

        try {
            // Get the type of the service object
            io.ballerina.runtime.api.types.ObjectType serviceType = templateService.getType();

            // Create a new instance of the same type
            // ValueCreator.createObjectValue() creates a fresh instance

            return ValueCreator.createObjectValue(
                    serviceType.getPackage(),
                    serviceType.getName()
                                                 );
        } catch (Exception e) {
            // If we can't create a new instance, fall back to template
            // This maintains backwards compatibility but may cause state sharing issues
            return templateService;
        }
    }

    /**
     * Converts a Ballerina {@link BError} (with optional cause chain) into an
     * {@link io.temporal.failure.ApplicationFailure} chain suitable for the Temporal Failure proto.
     * <p>
     * Each BError produces an {@code ApplicationFailure} with:
     * <ul>
     *   <li>{@code message} – the BError message</li>
     *   <li>{@code type} – the supplied {@code typeName}</li>
     *   <li>{@code details} – the BError detail record (omitted when empty)</li>
     *   <li>{@code cause} – iteratively converted from
     *       {@link BError#getCause()}</li>
     * </ul>
     * Stack traces are suppressed so the Temporal UI stays Ballerina-centric.
     * <p>
     * Uses an iterative approach to avoid stack overflow on deeply nested
     * BError cause chains.
     *
     * @param err      the Ballerina error to convert
     * @param typeName the {@code type} string for the ApplicationFailure
     */
    @SuppressWarnings("unchecked")
    static io.temporal.failure.ApplicationFailure berrorToApplicationFailure(BError err,
                                                                             String typeName) {
        // Hard limit to prevent unbounded traversal of cause chains.
        final int maxDepth = 64;

        // 1. Walk the BError cause chain and collect each node's data.
        List<BError> chain = new ArrayList<>();
        BError current = err;
        while (current != null && chain.size() < maxDepth) {
            chain.add(current);
            Throwable cause = current.getCause();
            current = (cause instanceof BError) ? (BError) cause : null;
        }

        // 2. Build ApplicationFailure instances bottom-up (innermost cause first).
        io.temporal.failure.ApplicationFailure inner = null;
        for (int i = chain.size() - 1; i >= 0; i--) {
            BError node = chain.get(i);

            // Convert detail record – only include when non-empty so the Temporal
            // UI does not show a hollow {"payloads":[{}]} entry.
            BMap<?, ?> detailMap = (BMap<?, ?>) node.getDetails();
            boolean hasDetails = detailMap != null && !detailMap.isEmpty();
            Object details = hasDetails ? TypesUtil.convertBallerinaToJavaType(detailMap) : null;

            io.temporal.failure.ApplicationFailure failure;
            if (inner != null) {
                failure = hasDetails
                          ? io.temporal.failure.ApplicationFailure.newFailureWithCause(
                        node.getMessage(), typeName, inner, details)
                          : io.temporal.failure.ApplicationFailure.newFailureWithCause(
                        node.getMessage(), typeName, inner);
            } else {
                failure = hasDetails
                          ? io.temporal.failure.ApplicationFailure.newFailure(
                        node.getMessage(), typeName, details)
                          : io.temporal.failure.ApplicationFailure.newFailure(
                        node.getMessage(), typeName);
            }
            failure.setStackTrace(new StackTraceElement[0]);
            inner = failure;
        }

        return inner;
    }

    /**
     * Convenience overload that uses an empty type string.
     */
    static io.temporal.failure.ApplicationFailure berrorToApplicationFailure(BError err) {
        return berrorToApplicationFailure(err, "");
    }

    /**
     * JUL Handler installed on the {@code io.temporal} logger.
     *
     * <p>Suppresses known-expected WARNING patterns that occur during normal workflow
     * execution (e.g. human task timeouts, task reporting after cancellation) and forwards all other WARNING-level
     * records to Ballerina's SLF4J layer at WARN level, producing output in Ballerina log format rather than raw JUL
     * format.
     *
     * <p>Uses a dedicated SLF4J logger ({@code ballerina.workflow.temporal}) to avoid
     * routing back through the {@code io.temporal} JUL hierarchy, which would cause infinite recursion via the
     * slf4j-jdk14 bridge.
     */
    private static final class TemporalLogHandler extends java.util.logging.Handler {

        // Dedicated SLF4J logger — its JUL name (ballerina.workflow.temporal) is NOT under
        // io.temporal, so forwarded records do not re-enter this handler.
        private static final Logger FORWARD_LOGGER =
                LoggerFactory.getLogger("ballerina.workflow.temporal");

        TemporalLogHandler() {
            setLevel(Level.WARNING);
        }

        @Override
        public void publish(java.util.logging.LogRecord record) {
            if (record == null || !isLoggable(record)) {
                return;
            }

            String raw = record.getMessage();
            if (raw == null) {
                raw = "";
            }

            // Format JUL parameterized messages (e.g. "foo {0}" with parameters).
            String message = raw;
            Object[] params = record.getParameters();
            if (params != null && params.length > 0) {
                try {
                    message = MessageFormat.format(raw, params);
                } catch (IllegalArgumentException ignored) {
                    // If the format string is invalid, fall back to the raw message string.
                }
            }

            Throwable thrown = record.getThrown();

            // Suppress transient gRPC error logged when Temporal tries to report a workflow
            // task result after the server has already moved on (e.g. human task cancelled).
            if (message.contains("Failure while reporting workflow progress")) {
                return;
            }

            // Suppress expected ApplicationFailure logged when a human-task child workflow
            // deliberately times out. The parent workflow handles this via normal error flow.
            if (message.contains("Workflow execution failure")
                    && thrown != null
                    && thrown.getMessage() != null
                    && thrown.getMessage().contains("HUMANTASK_TIMEOUT")) {
                return;
            }

            // Forward all other WARNING records to Ballerina's log layer.
            if (thrown != null) {
                FORWARD_LOGGER.warn(message, thrown);
            } else {
                FORWARD_LOGGER.warn(message);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    /**
     * Console handler for this module's own JUL loggers (see
     * {@link #ensureModuleLogVisibility()}): a plain {@link java.util.logging.ConsoleHandler}
     * with a Ballerina-log-style formatter, so module output reads consistently beside
     * {@code ballerina/log} output.
     */
    private static final class ModuleLogHandler extends java.util.logging.ConsoleHandler {

        ModuleLogHandler() {
            setLevel(Level.INFO);
            setFormatter(new BallerinaLogFormatter());
        }
    }

    // Formats a JUL record in Ballerina's structured log style; a record whose single parameter is a Map (the
    // workflow samples) renders each entry as a top-level key=value pair, as ballerina/log does.
    private static final class BallerinaLogFormatter extends java.util.logging.Formatter {

        @Override
        public String format(java.util.logging.LogRecord record) {
            StringBuilder line = new StringBuilder("time=")
                    .append(record.getInstant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS))
                    .append(" level=").append(ballerinaLevel(record.getLevel()))
                    .append(" module=ballerina/workflow")
                    .append(" message=\"").append(escape(formatMessage(record))).append('"');
            Object[] params = record.getParameters();
            if (params != null && params.length == 1 && params[0] instanceof Map<?, ?> fields) {
                for (Map.Entry<?, ?> entry : fields.entrySet()) {
                    Object value = entry.getValue();
                    if (value == null) {
                        continue;
                    }
                    line.append(' ').append(entry.getKey()).append('=');
                    if (value instanceof Number || value instanceof Boolean) {
                        line.append(value);
                    } else {
                        line.append('"').append(escape(String.valueOf(value))).append('"');
                    }
                }
            }
            Throwable thrown = record.getThrown();
            if (thrown != null) {
                line.append(" error=\"").append(escape(String.valueOf(thrown))).append('"');
            }
            return line.append(System.lineSeparator()).toString();
        }

        private static String ballerinaLevel(Level level) {
            int value = level.intValue();
            if (value >= Level.SEVERE.intValue()) {
                return "ERROR";
            }
            if (value >= Level.WARNING.intValue()) {
                return "WARN";
            }
            if (value >= Level.INFO.intValue()) {
                return "INFO";
            }
            return "DEBUG";
        }

        private static String escape(String text) {
            // Line breaks too: these values include exception messages, and a message carrying a
            // newline could otherwise close its line and write further fields of its own —
            // forging entries in a log an operator is reading as fact.
            return text.replace("\\", "\\\\")
                    .replace("\r", "\\r")
                    .replace("\n", "\\n")
                    .replace("\"", "\\\"");
        }
    }

    /**
     * Dynamic workflow implementation that routes to Ballerina service. This is used as a template for creating
     * workflow implementations.
     */
    public static class BallerinaWorkflowAdapter implements DynamicWorkflow {

        // Workflow logger for deterministic logging
        private static final Logger LOGGER = Workflow.getLogger(BallerinaWorkflowAdapter.class);
        // Per-workflow signal wrapper for managing signal futures
        // This handles signal recording and replay scenarios
        private final SignalAwaitWrapper signalWrapper = new SignalAwaitWrapper();
        // Set on the workflow thread by execute() when the registered function is a durable
        // agent; read by the dynamic update handler (also on the workflow thread) to reject
        // The agent's native context state; set when the agent context handle is created. Used by the
        // update handler's closing fast-path and the failure backstop that settles updates.
        private AgentContextNative.AgentContextInfo agentContextInfo = null;
        // Accepted-but-unanswered agent data-event turns (Temporal update id -> eventName). Workflow code is
        // single-threaded, so no synchronization is needed; insertion order is preserved for
        // stable client-side listings.
        private final Map<String, String> pendingAgentDataEvents = new java.util.LinkedHashMap<>();
        // Per-workflow-instance service object (created fresh for each workflow execution including replays)
        // This ensures isolation between workflow instances and proper state management
        private BObject serviceObject;
        private String workflowType;
        private Span runSpan;
        private Map<String, String> runTraceContext;
        // The span that started this run, when an agent's start header carried one: its first turn records there.
        private Map<String, String> starterTraceContext;

        /**
         * No-arg constructor required by Temporal for dynamic workflows.
         */
        public BallerinaWorkflowAdapter() {
            // A signal delivered in the first workflow task is handled before execute() runs, and a signal
            // handler's thread carries the start header's context, not the run span's: keep the run's here.
            runTraceContext = WorkerSpans.withoutSender(TraceContextPropagator.current());
            // Register a dynamic signal handler that handles all signals
            Workflow.registerListener(
                    (io.temporal.workflow.DynamicSignalHandler) (signalName, encodedArgs) -> {
                        LOGGER.debug("[JWorkflowAdapter] Signal received: {}", signalName);
                        if (!Workflow.isReplaying() && !isFrameworkSignal(signalName)) {
                            Map<String, String> tags = WorkerSpans.runTags(Workflow.getInfo());
                            // Signal names are caller-supplied and unvalidated: bound them as the metrics
                            // path does, so an operation name per name cannot flood the tracing backend.
                            String dataName = WorkerSpans.dataName(signalName);
                            tags.put("workflow.data.name", dataName);
                            // Signal handlers run on their own workflow thread, which the engine does not
                            // hand the propagated context to; the run's context was kept at first execution.
                            WorkerSpans.point("workflow.data_received " + dataName, tags, null,
                                    runTraceContext != null ? runTraceContext : TraceContextPropagator.current());
                        }

                        // Framework-owned lifecycle signals: suspend/resume (ballerina-library#8903).
                        // These set the per-execution suspended flag that awaitWhileSuspended() gates
                        // durable operations on, and mirror the state into the workflow memo so the
                        // management API can report a SUSPENDED status without querying the workflow.
                        // They are not routed to user signal handlers or recorded as user signals.
                        if (SUSPEND_SIGNAL_NAME.equals(signalName) || RESUME_SIGNAL_NAME.equals(signalName)) {
                            boolean suspend = SUSPEND_SIGNAL_NAME.equals(signalName);
                            SUSPENDED.set(suspend);
                            try {
                                Workflow.upsertMemo(Map.of(SUSPENDED_MEMO_KEY, suspend));
                            } catch (Exception e) {
                                // Memo upsert is best-effort visibility metadata; suspension itself
                                // is enforced by the flag even when the server rejects the upsert.
                                LOGGER.warn("[JWorkflowAdapter] Could not upsert {} memo: {}",
                                            SUSPENDED_MEMO_KEY, e.getMessage());
                            }
                            return;
                        }

                        // Framework-owned wake signal: interrupts the built-in agent sleep tool.
                        if (AGENT_WAKE_SIGNAL_NAME.equals(signalName)) {
                            WAKE_REQUESTED.set(Boolean.TRUE);
                            return;
                        }

                        // Framework-owned A2A signals (object-model durable agents).
                        // A reply for an event turn this workflow sent to an agent: record it in the
                        // per-execution correlation store keyed by token; DurableAgent.getDataResult /
                        // waitForDataResult read it from there.
                        if (AGENT_EVENT_REPLY_SIGNAL_NAME.equals(signalName)) {
                            try {
                                Object envelope = encodedArgs.get(0, Object.class);
                                if (envelope instanceof Map<?, ?> replyMap) {
                                    Object token = replyMap.get(EVENT_TOKEN_KEY);
                                    if (token != null) {
                                        io.ballerina.lib.workflow.runtime.nativeimpl.DurableAgentNative
                                                .recordAgentEventReply(String.valueOf(token), replyMap);
                                    }
                                }
                            } catch (Exception e) {
                                LOGGER.warn("[JWorkflowAdapter] Could not record agent event reply: {}",
                                            e.getMessage());
                            }
                            return;
                        }

                        // An event turn sent by a WORKFLOW caller to this durable agent: enqueue it
                        // exactly like an updateAgent turn, and when the turn is answered signal the
                        // reply back to the caller. The wait+reply runs as a detached workflow task so
                        // signal delivery is never blocked.
                        if (AGENT_EVENT_SIGNAL_NAME.equals(signalName)) {
                            // NOTE: do not gate on the agent-workflow registry here — the signal can arrive
                            // in the first workflow task, before execute() has inspected the
                            // function and set the flag. Enqueueing is safe regardless: the signal
                            // wrapper exists from construction, and only an agent loop consumes
                            // these turns.
                            Object envelope;
                            try {
                                envelope = encodedArgs.get(0, Object.class);
                            } catch (Exception e) {
                                LOGGER.warn("[JWorkflowAdapter] Could not extract agent event envelope: {}",
                                            e.getMessage());
                                return;
                            }
                            if (!(envelope instanceof Map<?, ?> eventMap)) {
                                return;
                            }
                            String token = String.valueOf(eventMap.get(EVENT_TOKEN_KEY));
                            String eventName = String.valueOf(eventMap.get(EVENT_NAME_KEY));
                            String replyTo = String.valueOf(eventMap.get(EVENT_REPLY_TO_KEY));
                            Object payload = eventMap.get("data");
                            signalWrapper.trackEventReply(io.temporal.workflow.Async.procedure(() -> {
                                Map<String, Object> reply = new HashMap<>();
                                reply.put(EVENT_TOKEN_KEY, token);
                                AgentContextNative.AgentContextInfo info = this.agentContextInfo;
                                if (info != null && info.isClosing()) {
                                    String failure = info.closingFailure();
                                    if (failure != null) {
                                        reply.put("error", "The agent finished without consuming this event: "
                                                + failure);
                                    } else {
                                        reply.put("response", info.finalResponse());
                                    }
                                } else {
                                    io.temporal.workflow.CompletablePromise<Object> responder =
                                            Workflow.newPromise();
                                    signalWrapper.recordUpdate(eventName, payload, responder);
                                    // Track the in-flight turn under its envelope token, exactly like
                                    // update-backed turns, so the pending-events query reports it.
                                    this.pendingAgentDataEvents.put(token, eventName);
                                    try {
                                        Workflow.await(responder::isCompleted);
                                        try {
                                            reply.put("response", responder.get());
                                        } catch (Exception e) {
                                            reply.put("error", io.ballerina.lib.workflow.runtime.nativeimpl
                                                    .DurableAgentNative.updateFailureMessage(e));
                                        }
                                    } finally {
                                        this.pendingAgentDataEvents.remove(token);
                                    }
                                }
                                Workflow.newUntypedExternalWorkflowStub(replyTo)
                                        .signal(AGENT_EVENT_REPLY_SIGNAL_NAME, reply);
                            }));
                            return;
                        }

                        // Extract the signal payload from encodedArgs. The payload can be any anydata-compatible
                        // value - not only a record/map, but also a primitive (boolean, int, string), json, an
                        // xml round-trip wrapper, or an array. Deserialize it as a generic Object so Temporal's
                        // JSON converter reconstructs the natural Java type; forcing Map.class here silently
                        // dropped non-map payloads and produced an empty map (causing later conversion errors).
                        Object signalData = null;
                        try {
                            signalData = encodedArgs.get(0, Object.class);
                        } catch (Exception e) {
                            LOGGER.warn("[JWorkflowAdapter] Could not extract signal data: {}", e.getMessage());
                        }

                        // Try to invoke remote method handler for this signal
                        Object signalResult = null;
                        boolean remoteMethodInvoked = false;

                        if (this.serviceObject != null) {
                            try {
                                LOGGER.debug("[JWorkflowAdapter] Attempting to invoke remote method: {}", signalName);

                                // Convert signal data to Ballerina map
                                Object ballerinaSignalData = convertJavaToBallerinaType(signalData);
                                Object[] methodArgs = new Object[]{ballerinaSignalData};

                                // Invoke the remote method (if it exists)
                                signalResult = ballerinaRuntime.callMethod(
                                        this.serviceObject,
                                        signalName,
                                        new StrandMetadata(true, Collections.emptyMap()),
                                        methodArgs
                                                                          );

                                // Check if method returned an error - log but don't fail
                                if (signalResult instanceof BError err) {
                                    LOGGER.warn("[JWorkflowAdapter] Signal handler method '{}' returned error: {}",
                                                signalName, err.getMessage());
                                    // Still use the error as the signal result
                                }

                                remoteMethodInvoked = true;
                                LOGGER.debug("[JWorkflowAdapter] Remote method '{}' invoked successfully", signalName);

                            } catch (Exception e) {
                                // Method might not exist - that's okay, just log at debug level
                                LOGGER.debug("[JWorkflowAdapter] No remote method '{}' found or invocation failed: {}",
                                             signalName, e.getMessage());
                                // Fall back to default behavior - record signal data only
                            }
                        }

                        // Record the signal in the wrapper so futures can be completed
                        // If remote method was invoked, record its result; otherwise record the signal data
                        Object resultToRecord = remoteMethodInvoked ? signalResult : signalData;
                        // A client sendData to an agent carries its sender's trace context as a second argument.
                        signalWrapper.recordSignal(signalName, resultToRecord,
                                WorkerSpans.senderContextOf(encodedArgs, 1));
                        LOGGER.debug("[JWorkflowAdapter] Signal {} recorded in wrapper", signalName);
                    }
                                     );
            LOGGER.debug("[JWorkflowAdapter] Dynamic signal handler registered");

            // Register a dynamic update handler backing `workflow:updateAgent` — the
            // request-response counterpart of sendData for durable agents. The payload is
            // enqueued into the agent's event channel carrying a responder promise; the
            // agent loop completes the responder when the turn that consumed the message
            // ends (with the text of its closing reply), which becomes the update result. Only meaningful for durable
            // agents: normal workflows bind incoming data imperatively, so there is no
            // framework-owned response to correlate.
            Workflow.registerListener(
                    new io.temporal.workflow.DynamicUpdateHandler() {
                        @Override
                        public void handleValidate(String updateName,
                                io.temporal.common.converter.EncodedValues encodedArgs) {
                            // Rejecting in the validator fails the update at the ACCEPTED stage,
                            // so the sender's sendData call errors immediately with this message
                            // instead of a failed result read later.
                            if (!AGENT_SEND_DATA_UPDATE.equals(updateName)) {
                                throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                                        "Unknown update '" + updateName + "'", "error");
                            }
                            // Derived from the static registration registry rather than the
                            // adapter's agentWorkflow field, which execute() assigns only after
                            // argument extraction — an update racing the first workflow task
                            // would otherwise see it unset and wrongly reject a legitimate
                            // agent turn.
                            if (!AGENT_WORKFLOW_TYPES.contains(Workflow.getInfo().getWorkflowType())) {
                                throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                                        "sendData turns are only supported for workflow:DurableAgent instances; "
                                                + "use workflow:sendData for regular workflows",
                                        "error");
                            }
                        }

                        @Override
                        public Object handleExecute(String updateName,
                                io.temporal.common.converter.EncodedValues encodedArgs) {
                        String eventName = encodedArgs.get(0, String.class);
                        Object payload = encodedArgs.get(1, Object.class);
                        // The sender's trace context, when its sendData sent one; telemetry only, never fails.
                        Map<String, String> senderContext = WorkerSpans.senderContextOf(encodedArgs, 2);
                        LOGGER.debug("[JWorkflowAdapter] Agent update received for event '{}'", eventName);

                        // Closing fast-path: the agent is finishing, so nobody would consume
                        // an enqueued message — answer immediately from the final state.
                        AgentContextNative.AgentContextInfo info = BallerinaWorkflowAdapter.this.agentContextInfo;
                        if (info != null && info.isClosing()) {
                            String failure = info.closingFailure();
                            if (failure != null) {
                                throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                                        "The agent finished without consuming this update: " + failure, "error");
                            }
                            return info.finalResponse();
                        }

                        // A chat message while the loop is durably parked elsewhere (a gate, a
                        // human task, another channel's event, a sleep) is answered by a SIDE
                        // TURN — a bounded, tool-less model call over the conversation plus the
                        // park state — instead of queueing mutely behind the park. This keeps a
                        // parked agent conversational and breaks the mutual wait where the agent
                        // holds for an event the user won't send until they get an answer.
                        if (info != null && info.sideTurnEligible(eventName)) {
                            // One side turn at a time; re-check the park after any wait — it may
                            // have resolved, in which case the message is the next turn.
                            Workflow.await(() -> !info.sideTurnActive());
                            if (info.sideTurnEligible(eventName)) {
                                info.setSideTurnActive(true);
                                try {
                                    return AgentContextNative.sideTurnAnswer(info, payload, senderContext);
                                } finally {
                                    info.setSideTurnActive(false);
                                }
                            }
                        }

                        String updateId = Workflow.getCurrentUpdateInfo()
                                .map(io.temporal.workflow.UpdateInfo::getUpdateId).orElse("");
                        if (!updateId.isEmpty()) {
                            BallerinaWorkflowAdapter.this.pendingAgentDataEvents.put(updateId, eventName);
                        }
                        try {
                            io.temporal.workflow.CompletablePromise<Object> responder = Workflow.newPromise();
                            signalWrapper.recordUpdate(eventName, payload, responder, senderContext);
                            Workflow.await(responder::isCompleted);
                            return responder.get();
                        } finally {
                            if (!updateId.isEmpty()) {
                                BallerinaWorkflowAdapter.this.pendingAgentDataEvents.remove(updateId);
                            }
                        }
                        }
                    });
            LOGGER.debug("[JWorkflowAdapter] Dynamic update handler registered");

            // Register a dynamic query handler that routes to service methods
            Workflow.registerListener(
                    (io.temporal.workflow.DynamicQueryHandler) (queryName, encodedArgs) -> {
                        LOGGER.debug("[JWorkflowAdapter] Query received: {}", queryName);

                        // Framework-owned query: in-flight agent updates for crash-recovery check-back.
                        if (PENDING_AGENT_EVENTS_QUERY.equals(queryName)) {
                            List<Map<String, String>> pending = new ArrayList<>();
                            this.pendingAgentDataEvents.forEach((id, event) ->
                                    pending.add(Map.of(EVENT_TOKEN_KEY, id, EVENT_NAME_KEY, event)));
                            return pending;
                        }

                        try {
                            // Use the workflow's current ServiceObject instance
                            // Don't create a new instance - queries read from the active workflow state
                            if (this.serviceObject == null) {
                                String errorMsg = "Query called before workflow execution started";
                                LOGGER.error("[JWorkflowAdapter] {}", errorMsg);
                                throw new IllegalStateException(errorMsg);
                            }

                            // For now, we support only no-argument queries
                            Object[] queryArgs = new Object[0];

                            LOGGER.debug("[JWorkflowAdapter] Invoking query method '{}' on existing service instance",
                                         queryName);

                            // Invoke the query method on the EXISTING service object
                            Object result = ballerinaRuntime.callMethod(
                                    this.serviceObject,
                                    queryName,
                                    new StrandMetadata(true, Collections.emptyMap()),
                                    queryArgs
                                                                       );

                            // Check if query returned an error - this should fail the query
                            if (result instanceof BError err) {
                                String errorMsg = err.getMessage();
                                LOGGER.error("[JWorkflowAdapter] Query method returned error: {}", errorMsg);
                                throw new IllegalStateException("Query failed: " + errorMsg);
                            }

                            // Convert Ballerina result to Java type for Temporal
                            Object javaResult = convertBallerinaToJavaType(result);

                            LOGGER.debug("[JWorkflowAdapter] Query {} completed successfully, result type: {}",
                                         queryName,
                                         (javaResult != null ? javaResult.getClass().getSimpleName() : "null"));

                            return javaResult;

                        } catch (Exception e) {
                            LOGGER.error("[JWorkflowAdapter] Query {} failed with exception: {}",
                                         queryName, e.getMessage());
                            throw new IllegalStateException("Query execution failed: " + e.getMessage(), e);
                        }
                    }
                                     );
            LOGGER.debug("[JWorkflowAdapter] Dynamic query handler registered");
        }

        /**
         * Gets the signal wrapper for this workflow instance. Used to get signal futures that can be passed to workflow
         * functions.
         *
         * @return the SignalAwaitWrapper for this workflow
         */
        public SignalAwaitWrapper getSignalWrapper() {
            return signalWrapper;
        }

        @Override
        public Object execute(EncodedValues args) {
            io.temporal.workflow.WorkflowInfo workflowInfo = Workflow.getInfo();
            String executingType = workflowInfo.getWorkflowType();
            Map<String, String> header = TraceContextPropagator.current();
            starterTraceContext = WorkerSpans.senderOfStart(header);
            // The starter's span is for this run's first turn only: what the run propagates must not carry it.
            Map<String, String> ownContext = WorkerSpans.withoutSender(header);
            if (ownContext != header) {
                TraceContextPropagator.setCurrent(ownContext);
            }
            if (runTraceContext == null) {
                runTraceContext = ownContext;
            }
            if (runTraceContext == null) {
                // No header reached this run: what it schedules still joins the root's derived trace.
                runTraceContext = WorkerSpans.fallbackContext(workflowInfo);
                TraceContextPropagator.setCurrent(runTraceContext);
            }
            // The run's first execution is where every start path converges; on replay the body
            // runs again but nothing new started.
            if (!Workflow.isReplaying()) {
                WorkflowMetrics.recordWorkflowStarted(executingType);
                WorkflowSampleLog.workflowStarted(executingType, workflowInfo.getWorkflowId(), workflowInfo.getRunId());
                runSpan = WorkerSpans.begin("workflow " + executingType, WorkerSpans.runTags(workflowInfo));
                // What the run does from here — activities, agent steps, child tasks, data events — nests
                // under the run span, and the engine carries that context to them.
                Map<String, String> runContext = WorkerSpans.runContext(runSpan, workflowInfo);
                if (runContext != null) {
                    runTraceContext = runContext;
                    TraceContextPropagator.setCurrent(runContext);
                }
            }
            try {
                Object result = executeInternal(args);
                // Only fresh progress counts: a replay re-executes the body without a new completion.
                if (!Workflow.isReplaying()) {
                    long elapsed = Workflow.currentTimeMillis() - workflowInfo.getRunStartedTimestampMillis();
                    WorkflowMetrics.recordWorkflowClosed(executingType, elapsed, null);
                    WorkflowSampleLog.workflowClosed(executingType, workflowInfo.getWorkflowId(),
                            workflowInfo.getRunId(), elapsed, false);
                    closeRunSpan(workflowInfo, elapsed, null);
                }
                return result;
            } catch (io.temporal.worker.NonDeterministicException e) {
                throw e;
            } catch (Exception e) {
                if (!Workflow.isReplaying() && !isDestroyWorkflowThreadError(e)) {
                    long elapsed = Workflow.currentTimeMillis() - workflowInfo.getRunStartedTimestampMillis();
                    WorkflowMetrics.recordWorkflowClosed(executingType, elapsed, e);
                    WorkflowSampleLog.workflowClosed(executingType, workflowInfo.getWorkflowId(),
                            workflowInfo.getRunId(), elapsed, true);
                    closeRunSpan(workflowInfo, elapsed, e);
                }
                throw e;
            }
        }

        // The run span is open only while this worker saw the run from its start; after a restart the
        // close is recorded as a span of its own, carrying the run's duration.
        private void closeRunSpan(io.temporal.workflow.WorkflowInfo info, long elapsedMillis, Throwable failure) {
            Map<String, String> tags = WorkerSpans.runTags(info);
            tags.put("workflow.duration.seconds", String.valueOf(elapsedMillis / 1000.0));
            if (runSpan != null) {
                WorkerSpans.tag(runSpan, tags);
                WorkerSpans.end(runSpan, failure);
                runSpan = null;
                return;
            }
            WorkerSpans.point("workflow.closed " + info.getWorkflowType(), tags, failure);
        }

        private Object executeInternal(EncodedValues args) {
            try {
                // Get workflow type from Temporal's Workflow.getInfo()
                io.temporal.workflow.WorkflowInfo info = Workflow.getInfo();
                this.workflowType = info.getWorkflowType();

                boolean isReplaying = Workflow.isReplaying();

                if (!isReplaying) {
                    LOGGER.debug("[JWorkflowAdapter] Executing workflow: {}", workflowType);
                }

                // First check for a registered process function
                WorkflowFunctionRef processFunction = PROCESS_REGISTRY.get(workflowType);

                // Fall back to service registry for backward compatibility
                BObject templateService = SERVICE_REGISTRY.get(workflowType);

                if (processFunction == null && templateService == null) {
                    // Route human task workflow types before reporting "not registered". Declared
                    // tasks are registered at module init on every worker; the prefix check covers
                    // dynamically named tasks whose lazy registration happened on another worker.
                    if (HUMANTASK_REGISTRY.contains(workflowType)
                            || workflowType.startsWith(HUMANTASK_TYPE_PREFIX)) {
                        return executeBuiltinHumanTask(args);
                    }

                    // Route built-in review-activity workflow types. The prefix check covers review
                    // children dispatched to a worker that has not itself started a review, and the
                    // legacy shared type keeps pre-rename persisted executions replayable.
                    if (REVIEW_ACTIVITY_REGISTRY.contains(workflowType)
                            || workflowType.startsWith(REVIEW_ACTIVITY_TYPE_PREFIX)
                            || LEGACY_RETRYTASK_WORKFLOW_TYPE.equals(workflowType)) {
                        return executeBuiltinReviewActivity(args);
                    }

                    String errorMsg = String.format("Workflow '%s' is not registered. " +
                                                            "Please call registerWorkflow() for this workflow.",
                                                    workflowType);
                    LOGGER.error("[JWorkflowAdapter] {}", errorMsg);

                    io.temporal.failure.ApplicationFailure failure =
                            io.temporal.failure.ApplicationFailure.newFailure(
                                    errorMsg,
                                    "error"
                                                                             );
                    failure.setNonRetryable(true);
                    failure.setStackTrace(new StackTraceElement[0]);
                    throw failure;
                }

                if (!isReplaying) {
                    LOGGER.debug("[JWorkflowAdapter] Found registered workflow: {}", workflowType);
                }

                // Extract workflow arguments from EncodedValues
                Object[] workflowArgs = extractWorkflowArguments(args);

                // Agent workflows are flagged at registration time (registerAgentWorkflow) and
                // take the native agent context handle as their first argument; regular workflows
                // may declare a leading workflow:Context parameter.
                boolean hasAgentContext = AGENT_WORKFLOW_TYPES.contains(workflowType);
                boolean hasContext = !hasAgentContext && processFunction != null
                        && EventExtractor.hasContextParameter(processFunction.getType());
                boolean hasFirstCtxParam = hasContext || hasAgentContext;

                // Convert workflow arguments to match expected parameter types.
                // After Temporal JSON round-trip, record inputs arrive as map<anydata>
                // but the workflow function expects specific record types (e.g. OrderRequest).
                if (processFunction != null && workflowArgs.length > 0) {
                    FunctionType funcType = (FunctionType) processFunction.getType();
                    // (ref.getType() is the declared function type on both registration paths)
                    Parameter[] params = funcType.getParameters();
                    int startIdx = hasFirstCtxParam ? 1 : 0;
                    for (int i = 0; i < workflowArgs.length; i++) {
                        int paramIdx = startIdx + i;
                        if (paramIdx < params.length && workflowArgs[i] != null) {
                            try {
                                workflowArgs[i] = ValueUtils.convert(
                                        workflowArgs[i], params[paramIdx].type);
                            } catch (Exception e) {
                                LOGGER.debug(
                                        "[JWorkflowAdapter] Type conversion for param {} failed: {}",
                                        params[paramIdx].name, e.getMessage());
                            }
                        }
                    }
                }

                // Check if the process function expects an events record parameter
                RecordType eventsRecordType = processFunction != null ?
                                              EventExtractor.getEventsRecordType(processFunction.getType()) : null;
                boolean hasEvents = eventsRecordType != null;

                // Build arguments array with Context and Events as needed
                List<Object> argsList = new ArrayList<>();

                // Add the context (agent handle / workflow:Context) as first argument if needed
                if (hasAgentContext) {
                    argsList.add(createAgentContextHandle());
                } else if (hasContext) {
                    BObject contextObj = createWorkflowContext();
                    argsList.add(contextObj);
                }

                // Add workflow input arguments (from createInstance call)
                Collections.addAll(argsList, workflowArgs);

                // Add events record as last argument if needed
                if (hasEvents) {
                    // Create events record with TemporalFutureValue for each signal
                    // Get scheduler from runtime if available (for proper Strand creation)
                    io.ballerina.runtime.internal.scheduling.Scheduler scheduler = null;
                    if (ballerinaRuntime instanceof io.ballerina.runtime.internal.BalRuntime balRuntime) {
                        scheduler = balRuntime.scheduler;
                    }
                    BMap<BString, Object> eventsRecord = EventFutureCreator.createEventsRecord(
                            eventsRecordType, signalWrapper, scheduler);
                    argsList.add(eventsRecord);

                    if (!isReplaying) {
                        LOGGER.debug("[JWorkflowAdapter] Injected events record with {} signals for workflow {}",
                                     eventsRecordType.getFields().size(), workflowType);
                    }
                }

                Object[] ballerinaArgs = argsList.toArray();

                if (!isReplaying) {
                    LOGGER.debug("[JWorkflowAdapter] Invoking workflow {} with {} args (hasContext={}, hasEvents={})",
                                 workflowType, ballerinaArgs.length, hasContext, hasEvents);
                }

                Object result;

                // Use process function if available (new singleton pattern)
                if (processFunction != null) {
                    // Invoke via the ref: a captured pointer, or a descriptor symbol reference
                    // resolved through Runtime.callFunction — both with a concurrent-safe strand.
                    result = processFunction.call(ballerinaRuntime, ballerinaArgs);
                } else {
                    // Fall back to service object (backward compatibility)
                    this.serviceObject = createServiceInstance(templateService);
                    // Call the execute method on the service object
                    result = ballerinaRuntime.callMethod(
                            serviceObject,
                            "execute",
                            new StrandMetadata(true, Collections.emptyMap()),
                            ballerinaArgs
                                                        );
                }

                if (!isReplaying) {
                    LOGGER.debug("[JWorkflowAdapter] Workflow {} completed with result type: {}",
                                 workflowType, (result != null ? result.getClass().getSimpleName() : "null"));
                }

                // Check if workflow returned an error - this should fail the workflow execution
                if (result instanceof BError err) {
                    if (!isReplaying) {
                        LOGGER.error("[JWorkflowAdapter] Workflow {} returned error: {}", workflowType,
                                     err.getMessage());
                    }

                    // Backstop for durable agents: settle outstanding updateAgent requests
                    // (and yield until their handlers finish) before failing the workflow, so
                    // accepted updates fail with the agent's error instead of
                    // "workflow completed before the update completed". Covers agent-body
                    // failures outside runDurableAgent's own settle path.
                    if (this.agentContextInfo != null) {
                        AgentContextNative.settleUpdates(this.agentContextInfo, err.getMessage());
                    }

                    // Convert the full BError chain into an ApplicationFailure chain
                    // so the Temporal UI shows a structured cause/details hierarchy.
                    io.temporal.failure.ApplicationFailure failure = berrorToApplicationFailure(err);
                    failure.setNonRetryable(true);

                    throw failure;
                }

                // Backstop for durable agents completing normally outside the loop's settle path.
                if (this.agentContextInfo != null) {
                    AgentContextNative.settleUpdates(this.agentContextInfo, null);
                }

                // Convert Ballerina result to Java type for Temporal serialization
                Object javaResult = convertBallerinaToJavaType(result);

                if (!isReplaying) {
                    LOGGER.debug("[JWorkflowAdapter] Workflow completed successfully, result: {}", javaResult);
                }

                return javaResult;

            } catch (io.temporal.failure.TemporalFailure e) {
                // Re-throw Temporal failures as-is (ApplicationFailure, etc.)
                throw e;
            } catch (io.temporal.worker.NonDeterministicException e) {
                // Re-throw non-determinism exceptions so Temporal's replay engine handles them.
                // Wrapping in ApplicationFailure would produce FAIL_WORKFLOW_EXECUTION instead of
                // the expected next command, causing a cascade of SEVERE log entries.
                throw e;
            } catch (Exception e) {
                // Check if this is a DestroyWorkflowThreadError (expected during shutdown)
                boolean isDestroyError = isDestroyWorkflowThreadError(e);

                if (isDestroyError) {
                    // This is expected during service shutdown - workflow thread is being destroyed
                    // Just log at debug level and re-throw to let Temporal handle cleanup
                    LOGGER.debug("[JWorkflowAdapter] Workflow {} thread destroyed during shutdown (expected)",
                                 workflowType);
                    throw e;
                }

                // Wrap unexpected exceptions in ApplicationFailure to avoid workflow task retry loop
                LOGGER.error("[JWorkflowAdapter] Workflow {} encountered an unexpected error",
                             workflowType, e);

                String errorMsg = String.format("Workflow '%s' encountered an unexpected error: %s",
                                                workflowType, e.getMessage());

                io.temporal.failure.ApplicationFailure failure =
                        io.temporal.failure.ApplicationFailure.newFailure(
                                errorMsg,
                                "error"
                                                                         );
                failure.setNonRetryable(true);
                failure.setStackTrace(new StackTraceElement[0]);

                throw failure;
            }
        }

        /**
         * Checks if an exception is caused by DestroyWorkflowThreadError.
         *
         * @param e the exception to check
         * @return true if it's a destroy workflow thread error
         */
        private boolean isDestroyWorkflowThreadError(Exception e) {
            // Check the exception message first (most reliable for wrapped errors)
            String message = e.getMessage();
            if (message != null && message.contains("io.temporal.internal.sync.DestroyWorkflowThreadError")) {
                return true;
            }

            // Check exception class name
            String className = e.getClass().getName();
            if (className.contains("DestroyWorkflowThreadError")) {
                return true;
            }

            // Check cause chain
            Throwable cause = e.getCause();
            while (cause != null) {
                String causeName = cause.getClass().getName();
                if (causeName.contains("DestroyWorkflowThreadError")) {
                    return true;
                }
                String causeMsg = cause.getMessage();
                if (causeMsg != null && causeMsg.contains("DestroyWorkflowThreadError")) {
                    return true;
                }
                cause = cause.getCause();
            }

            return false;
        }

        /**
         * Extract workflow arguments from EncodedValues.
         *
         * @param args the encoded values from Temporal
         * @return array of workflow arguments
         */
        private Object[] extractWorkflowArguments(EncodedValues args) {
            List<Object> argsList = new ArrayList<>();
            // EncodedValues doesn't have a size() method, so try to get up to 10 args
            for (int i = 0; i < 10; i++) {
                try {
                    Object arg = args.get(i, Object.class);
                    if (arg != null) {
                        // Convert Java types to Ballerina types
                        argsList.add(convertJavaToBallerinaType(arg));
                    } else {
                        break;
                    }
                } catch (Exception e) {
                    // No more arguments
                    break;
                }
            }

            return argsList.toArray();
        }

        /**
         * Create a Ballerina Context object for the workflow.
         *
         * @return the Context BObject
         */
        private BObject createWorkflowContext() {
            // Ensure workflow module is initialized
            if (workflowModule == null) {
                String errorMsg = "Ballerina workflow module is not properly initialized. " +
                        "This is an internal configuration error.";
                LOGGER.error("[JWorkflowAdapter] {}", errorMsg);

                io.temporal.failure.ApplicationFailure failure =
                        io.temporal.failure.ApplicationFailure.newFailure(
                                errorMsg,
                                "error"
                                                                         );
                failure.setNonRetryable(true);
                failure.setStackTrace(new StackTraceElement[0]);
                throw failure;
            }

            // Create a proper ContextInfo object from WorkflowContextNative
            // This is what the native methods expect as the context handle
            io.temporal.workflow.WorkflowInfo temporalInfo = Workflow.getInfo();
            Object contextInfo = WorkflowContextNative.createContext(
                    temporalInfo.getWorkflowId(),
                    temporalInfo.getWorkflowType()
                                                                    );

            // Wrap in HandleValue for Ballerina
            Object nativeContextHandle = ValueCreator.createHandleValue(contextInfo);

            // Create the Context object using ValueCreator with the proper module
            // Context has init(handle nativeContext) constructor

            return ValueCreator.createObjectValue(
                    workflowModule,
                    "Context",
                    nativeContextHandle
                                                 );
        }

        /**
         * Creates the native agent context handle for a durable agent workflow. The handle carries
         * the workflow identity, this instance's signal wrapper, and the registered event channels
         * so the agent runner can register capabilities, wait for events, and run durably. It is
         * injected as the first argument of the runner workflow.
         *
         * @return the agent context as a Ballerina handle value
         */
        private Object createAgentContextHandle() {
            io.temporal.workflow.WorkflowInfo temporalInfo = Workflow.getInfo();
            // Event channels are registered by the runner from the agent's declaration;
            // the set starts empty and fills as the runner registers channels.
            AgentContextNative.AgentContextInfo agentInfo =
                    new AgentContextNative.AgentContextInfo(
                            temporalInfo.getWorkflowId(), temporalInfo.getWorkflowType(),
                            signalWrapper, new HashSet<>());
            this.agentContextInfo = agentInfo;
            agentInfo.beginFirstTurn(starterTraceContext);
            return ValueCreator.createHandleValue(agentInfo);
        }

        /**
         * How a task child's wait ended.
         *
         * @param arrived       the decision arrived — an administrator's fail counts
         * @param timeoutMillis the deadline as last set, for the timeout message
         * @param adminFailure  an administrator's fail, carried as the payload the fail operation would have sent
         * @param decision      the accepted decision payload, when one arrived
         */
        private record TaskWait(boolean arrived, Long timeoutMillis, Map<String, Object> adminFailure,
                                Object decision) { }

        // The task's live audience: what it was created with, then what each reassignment made it.
        private TaskAssignment audience = TaskAssignment.empty();

        @SuppressWarnings("unchecked")
        private static List<String> namesIn(Map<String, Object> source, String key) {
            return source.get(key) instanceof List<?> l ? (List<String>) l : List.of();
        }

        private static TaskAssignment assignmentOf(Map<String, Object> source) {
            return new TaskAssignment(namesIn(source, TaskKeys.USER_ROLES), namesIn(source, TaskKeys.USERS),
                    namesIn(source, TaskKeys.EXCLUDED_USERS), namesIn(source, TaskKeys.EXCLUDED_ROLES),
                    namesIn(source, TaskKeys.ADMINISTRATOR_ROLES), namesIn(source, TaskKeys.ADMINISTRATOR_USERS));
        }

        // A decision is honoured only if its decider may still act: the completion was authorised against
        // the memo as it stood when sent, and a reassignment may have landed first. Payloads from callers
        // that carry no roles are accepted as before.
        @SuppressWarnings("unchecked")
        private boolean deciderStillEligible(Object data) {
            if (!(data instanceof Map<?, ?> raw) || !(raw.get(TaskKeys.CALLER_ROLES) instanceof List<?> roles)) {
                return true;
            }
            Object by = raw.get(TaskKeys.COMPLETED_BY) != null ? raw.get(TaskKeys.COMPLETED_BY)
                    : raw.get(TaskKeys.DECIDED_BY);
            String userId = by instanceof String s && !"unknown".equals(s) ? s : null;
            return audience.access((List<String>) roles, userId) != TaskAssignment.Access.NONE;
        }

        // Waits for the decision or the deadline, applying administrators' acts as they arrive: a reassignment
        // rewrites the memo audience, a deadline change re-arms the timer, a fail ends the wait.
        private TaskWait awaitDecisionOrAdministration(String decisionSignalName, Long timeoutMillis) {
            Long deadlineAt = timeoutMillis == null ? null : Workflow.currentTimeMillis() + timeoutMillis;
            io.temporal.workflow.CompletablePromise<SignalAwaitWrapper.SignalData> decision =
                    signalWrapper.takeSignalFuture(decisionSignalName);
            while (true) {
                io.temporal.workflow.CompletablePromise<SignalAwaitWrapper.SignalData> admin =
                        signalWrapper.takeSignalFuture(TASK_ADMINISTER_SIGNAL_NAME);
                final io.temporal.workflow.CompletablePromise<SignalAwaitWrapper.SignalData> pending = decision;
                boolean fired;
                if (deadlineAt == null) {
                    Workflow.await(() -> pending.isCompleted() || admin.isCompleted());
                    fired = true;
                } else {
                    long remaining = deadlineAt - Workflow.currentTimeMillis();
                    fired = remaining > 0 && Workflow.await(java.time.Duration.ofMillis(remaining),
                            () -> pending.isCompleted() || admin.isCompleted());
                }
                // Both may be complete in one workflow task; an administrator's act is applied before any
                // decision is honoured, so a revocation that arrived first cannot be overtaken.
                if (!admin.isCompleted() && decision.isCompleted()) {
                    signalWrapper.cancelWaiter(TASK_ADMINISTER_SIGNAL_NAME, admin);
                    Object data = decision.get().data();
                    if (deciderStillEligible(data)) {
                        return new TaskWait(true, timeoutMillis, null, data);
                    }
                    LOGGER.warn("Ignoring a decision on '{}' from a caller no longer in its audience",
                            Workflow.getInfo().getWorkflowId());
                    decision = signalWrapper.takeSignalFuture(decisionSignalName);
                    continue;
                }
                if (!fired) {
                    signalWrapper.cancelWaiter(TASK_ADMINISTER_SIGNAL_NAME, admin);
                    signalWrapper.cancelWaiter(decisionSignalName, decision);
                    return new TaskWait(false, timeoutMillis, null, null);
                }
                if (!(admin.get().data() instanceof Map<?, ?> raw)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> act = (Map<String, Object>) raw;
                String action = String.valueOf(act.get(ADMINISTER_ACTION));
                switch (action) {
                    case ADMINISTER_REASSIGN -> {
                        Map<String, Object> audience = new HashMap<>();
                        for (String key : List.of(TaskKeys.USER_ROLES, TaskKeys.USERS, TaskKeys.EXCLUDED_USERS,
                                TaskKeys.EXCLUDED_ROLES)) {
                            if (act.containsKey(key)) {
                                audience.put(key, act.get(key));
                            }
                        }
                        Map<String, Object> reassigned = new HashMap<>(Map.of(
                                TaskKeys.USER_ROLES, this.audience.userRoles(), TaskKeys.USERS, this.audience.users(),
                                TaskKeys.EXCLUDED_USERS, this.audience.excludedUsers(),
                                TaskKeys.EXCLUDED_ROLES, this.audience.excludedRoles(),
                                TaskKeys.ADMINISTRATOR_ROLES, this.audience.administratorRoles(),
                                TaskKeys.ADMINISTRATOR_USERS, this.audience.administratorUsers()));
                        reassigned.putAll(audience);
                        this.audience = assignmentOf(reassigned);
                        try {
                            Workflow.upsertMemo(audience);
                        } catch (Exception e) {
                            LOGGER.warn("Could not reassign the task on its memo: {}", e.getMessage());
                        }
                    }
                    case ADMINISTER_EXTEND_DEADLINE -> {
                        Object millis = act.get(TaskKeys.TIMEOUT_MILLIS);
                        timeoutMillis = millis instanceof Number n ? n.longValue() : null;
                        deadlineAt = timeoutMillis == null ? null : Workflow.currentTimeMillis() + timeoutMillis;
                        Map<String, Object> memo = new HashMap<>();
                        // A null value removes the key: absent means "wait indefinitely", as at creation.
                        memo.put(TaskKeys.TIMEOUT_MILLIS, timeoutMillis);
                        try {
                            Workflow.upsertMemo(memo);
                        } catch (Exception e) {
                            LOGGER.warn("Could not record the new deadline on the task memo: {}", e.getMessage());
                        }
                    }
                    case ADMINISTER_FAIL -> {
                        Map<String, Object> failure = new HashMap<>();
                        failure.put("__rejected", true);
                        failure.put(TaskKeys.ACTION, TaskKeys.ACTION_REJECT);
                        failure.put("reason", act.get("reason"));
                        failure.put("details", act.get("details"));
                        failure.put(TaskKeys.FEEDBACK, act.get("reason"));
                        failure.put(TaskKeys.COMPLETED_BY, act.get(ADMINISTERED_BY));
                        failure.put(TaskKeys.DECIDED_BY, act.get(ADMINISTERED_BY));
                        failure.put(TaskKeys.COMPLETED_AS, TaskKeys.COMPLETED_AS_ADMINISTRATOR);
                        signalWrapper.cancelWaiter(decisionSignalName, decision);
                        return new TaskWait(true, timeoutMillis, failure, null);
                    }
                    default -> LOGGER.warn("Ignoring unknown administer action '{}'", action);
                }
            }
        }

        /**
         * Executes the built-in human task child workflow.
         *
         * <p>Waits for a {@code "taskCompletion"} signal or a durable timer (if a timeout is
         * configured).  On signal, returns the {@code result} payload from the signal data. On timeout, throws a
         * non-retryable {@link io.temporal.failure.ApplicationFailure} with type
         * {@link WorkflowWorkerNative#HUMANTASK_TIMEOUT_FAILURE_TYPE} whose message encodes four pipe-separated fields
         * unpacked by {@code WorkflowContextNative.awaitHumanTask}:
         * {@code taskName|taskWorkflowId|timedOutAfter|timedOutAt}.
         *
         * @param args Temporal-encoded input; index 0 is the input map set by awaitHumanTask
         * @return the signal result map on success; throws ApplicationFailure on timeout
         */
        @SuppressWarnings("unchecked")
        private Object executeBuiltinHumanTask(EncodedValues args) {
            Map<String, Object> input;
            try {
                input = args.get(0, Map.class);
            } catch (Exception e) {
                throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                        "Invalid humantask input: " + e.getMessage(), "HUMANTASK_INPUT_ERROR");
            }

            String taskName = String.valueOf(input.getOrDefault(TaskKeys.TASK_NAME, "unknown"));
            // timeoutMillis: null or absent → wait indefinitely
            Object timeoutRaw = input.get(TaskKeys.TIMEOUT_MILLIS);
            Long timeoutMillis = (timeoutRaw instanceof Number n) ? n.longValue() : null;
            String thisWorkflowId = Workflow.getInfo().getWorkflowId();

            // Block until the "taskCompletion" signal arrives or the optional timeout fires.
            // The DynamicSignalHandler registered in the constructor records all signals
            // in signalWrapper, so getSignalFuture("taskCompletion") is already
            // replay-safe — it returns a completed promise during history replay.
            audience = assignmentOf(input);
            TaskWait wait = awaitDecisionOrAdministration(TASK_COMPLETION_SIGNAL_NAME, timeoutMillis);
            timeoutMillis = wait.timeoutMillis();
            if (wait.arrived()) {
                // An administrator's fail arrives as the payload the fail operation would have sent.
                Object data = wait.adminFailure() != null ? wait.adminFailure() : wait.decision();
                SignalAwaitWrapper.SignalData signalData =
                        new SignalAwaitWrapper.SignalData(TASK_COMPLETION_SIGNAL_NAME, null, data);
                // A rejection (management `fail` operation) carries a top-level `__rejected` marker in
                // the signal envelope — deliberately outside the user-facing `result` payload, so a
                // legitimate completion result containing an `__rejected` field is never misread as a
                // rejection. Fail the task workflow instead of completing it so its terminal status is
                // FAILED — matching the task status model (ballerina-library#8892). The reason is
                // propagated to the parent's awaitHumanTask through the failure message.
                // Who acted, recorded where a LISTING can see it. `completedBy` otherwise lives
                // only in the taskCompletion signal, so reading it back means one history read
                // per task — fine for a detail view, N reads for a page, which is the same
                // reason `kind` and `userRoles` ride the memo. Written before the rejection
                // check so a rejected task also says who rejected it.
                if (signalData.data() instanceof Map<?, ?> actorMap
                        && actorMap.get(TaskKeys.COMPLETED_BY) instanceof String actor && !actor.isBlank()) {
                    Map<String, Object> completion = new HashMap<>();
                    completion.put(COMPLETED_BY_MEMO_KEY, actor);
                    completion.put(COMPLETED_AT_MEMO_KEY, java.time.Instant
                            .ofEpochMilli(Workflow.currentTimeMillis()).toString());
                    if (actorMap.get(TaskKeys.COMPLETED_AS) instanceof String as) {
                        completion.put(TaskKeys.COMPLETED_AS, as);
                    }
                    try {
                        Workflow.upsertMemo(completion);
                    } catch (Exception e) {
                        // Best-effort listing metadata: a rejected upsert must not fail a task a
                        // human already completed — the completion result is what matters.
                        LOGGER.warn("Could not record the completer on the task memo: {}", e.getMessage());
                    }
                }
                if (signalData.data() instanceof Map<?, ?> payloadMap
                        && Boolean.TRUE.equals(payloadMap.get("__rejected"))) {
                    Object reason = payloadMap.get("reason");
                    String reasonText = reason instanceof String str && !str.isBlank()
                            ? str : "The human task was rejected";
                    // The reason is the failure message, and the structured details and the
                    // rejecting user travel as failure details: the parent's awaitHumanTask
                    // rebuilds them into a HumanTaskRejectedError, so a workflow can compensate
                    // on what was submitted rather than on message text.
                    Map<String, Object> rejection = new HashMap<>();
                    rejection.put("reason", reasonText);
                    rejection.put("details", payloadMap.get("details"));
                    rejection.put("rejectedBy", payloadMap.get(TaskKeys.COMPLETED_BY));
                    throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                            reasonText, HUMANTASK_REJECTED_FAILURE_TYPE, rejection);
                }
                // Return the raw signal data — awaitHumanTask extracts the "result" field
                // and coerces it to the caller's typedesc T.
                return signalData.data();
            } else {
                // Timer fired — no human acted within the deadline
                String timedOutAt = java.time.Instant
                        .ofEpochMilli(Workflow.currentTimeMillis()).toString();
                // timeoutMillis is non-null here (we only enter else when timeout was set)
                String timedOutAfter = java.time.Duration.ofMillis(timeoutMillis).toString();
                // Pipe-delimited message unpacked by awaitHumanTask to build HumanTaskTimeoutDetail
                String msg = taskName + "|" + thisWorkflowId + "|" + timedOutAfter + "|" + timedOutAt;
                throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                        msg, HUMANTASK_TIMEOUT_FAILURE_TYPE);
            }
        }

        /**
         * Executes the built-in review activity child workflow.
         *
         * <p>Waits for a {@code "taskDecision"} signal ({@code action}, optional {@code input} and
         * {@code feedback}) or for the deadline in {@code timeoutMillis}. The decision map is returned to the
         * parent as the child result; a timeout fails the child with
         * {@link WorkflowWorkerNative#REVIEW_TIMEOUT_FAILURE_TYPE} and the same pipe-delimited detail a human
         * task uses.
         *
         * @param args Temporal-encoded input; index 0 is the input map set by startReviewActivity
         * @return the decision map
         */
        @SuppressWarnings("unchecked")
        private Object executeBuiltinReviewActivity(EncodedValues args) {
            Map<String, Object> input;
            try {
                input = args.get(0, Map.class);
            } catch (Exception e) {
                throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                        "Invalid review activity input: " + e.getMessage(), "REVIEW_ACTIVITY_INPUT_ERROR");
            }
            String taskName = String.valueOf(input.getOrDefault(TaskKeys.TASK_NAME, "unknown"));
            Object timeoutRaw = input.get(TaskKeys.TIMEOUT_MILLIS);
            Long timeoutMillis = (timeoutRaw instanceof Number n) ? n.longValue() : null;
            String thisWorkflowId = Workflow.getInfo().getWorkflowId();

            audience = assignmentOf(input);
            TaskWait wait = awaitDecisionOrAdministration(TASK_DECISION_SIGNAL_NAME, timeoutMillis);
            timeoutMillis = wait.timeoutMillis();
            if (!wait.arrived()) {
                String timedOutAt = java.time.Instant.ofEpochMilli(Workflow.currentTimeMillis()).toString();
                String timedOutAfter = java.time.Duration.ofMillis(timeoutMillis).toString();
                throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                        taskName + "|" + thisWorkflowId + "|" + timedOutAfter + "|" + timedOutAt,
                        REVIEW_TIMEOUT_FAILURE_TYPE);
            }

            Object decision = wait.adminFailure() != null ? wait.adminFailure() : wait.decision();
            if (!(decision instanceof Map<?, ?> decisionMap)) {
                Map<String, Object> failDecision = new HashMap<>();
                failDecision.put(TaskKeys.ACTION, TaskKeys.ACTION_REJECT);
                return failDecision;
            }
            // Who decided, on the memo, so a listing does not read history for it — as human tasks do.
            if (decisionMap.get(TaskKeys.DECIDED_BY) instanceof String actor && !actor.isBlank()) {
                Map<String, Object> completion = new HashMap<>();
                completion.put(COMPLETED_BY_MEMO_KEY, actor);
                completion.put(COMPLETED_AT_MEMO_KEY,
                        java.time.Instant.ofEpochMilli(Workflow.currentTimeMillis()).toString());
                if (decisionMap.get(TaskKeys.COMPLETED_AS) instanceof String as) {
                    completion.put(TaskKeys.COMPLETED_AS, as);
                }
                try {
                    Workflow.upsertMemo(completion);
                } catch (Exception e) {
                    LOGGER.warn("Could not record the decider on the review memo: {}", e.getMessage());
                }
            }
            return decision;
        }
    }

    /**
     * Dynamic activity implementation that routes activity calls to registered Ballerina functions. Uses Temporal's
     * DynamicActivity interface for true dynamic routing without predefined method signatures.
     * <p>
     * Supports a call configuration map appended as the last argument by {@code callActivity}. The config map contains
     * a {@code __callConfig__} marker and a {@code retryOnError} flag. A BError result from the activity function is
     * <b>always</b> converted to an {@link io.temporal.failure.ApplicationFailure} and thrown so that Temporal marks
     * the activity as {@code ActivityFailure} in the UI and history.  When {@code retryOnError} is {@code false} the
     * failure is also marked non-retryable (combined with {@code maxAttempts=1} set on the
     * {@link io.temporal.activity.ActivityOptions}). When {@code retryOnError} is {@code true} the failure is retryable
     * and Temporal will apply the configured retry policy. When {@code false} (default), the error is serialized and
     * returned as a normal completion value.
     */
    public static class BallerinaActivityAdapter implements DynamicActivity {

        // Built-in implicit activity names
        public static final String BUILTIN_RUN = "workflow:run";
        public static final String BUILTIN_SEND_DATA = "workflow:sendData";
        public static final String BUILTIN_GET_RESULT = "workflow:getResult";
        public static final String BUILTIN_GET_INFO = "workflow:getInfo";
        public static final String BUILTIN_PENDING_AGENT_EVENTS = "workflow:pendingAgentDataEvents";
        private static final String BUILTIN_PREFIX = "workflow:";
        private static final String CALL_CONFIG_MARKER = "__callConfig__";
        private static final String RETRY_ON_ERROR_KEY = "retryOnError";

        @Override
        public Object execute(EncodedValues args) {
            io.temporal.activity.ActivityInfo info =
                    io.temporal.activity.Activity.getExecutionContext().getInfo();
            String executingActivityType = info.getActivityType();
            // The built-in implicit activities are engine plumbing, not user activities: no telemetry for them.
            boolean observed = !executingActivityType.startsWith(BUILTIN_PREFIX);
            Span span = observed ? WorkerSpans.begin("activity " + executingActivityType, activityTags(info)) : null;
            long startNanos = System.nanoTime();
            Object result = null;
            Exception failure = null;
            try {
                result = executeInternal(args, span);
                return result;
            } catch (Exception e) {
                failure = e;
                throw e;
            } finally {
                if (observed) {
                    long durationMillis = (System.nanoTime() - startNanos) / 1_000_000;
                    WorkflowMetrics.recordActivityExecution(executingActivityType, info.getWorkflowType(),
                            durationMillis, failure);
                    WorkflowSampleLog.activityExecuted(info, durationMillis, failure != null);
                    ActivityContentLog.record(info, args, durationMillis, result, failure);
                    WorkerSpans.end(span, failure);
                }
            }
        }

        private static Map<String, String> activityTags(io.temporal.activity.ActivityInfo info) {
            Map<String, String> tags = new java.util.LinkedHashMap<>();
            tags.put("workflow.instance.id", info.getWorkflowId());
            // An activity is told which workflow scheduled it — the child's id under a task or child
            // workflow — so the tree's root comes from the run's context, which travels with the task.
            String root = WorkerSpans.rootOf(TraceContextPropagator.current());
            if (root != null && !root.equals(info.getWorkflowId())) {
                tags.put("workflow.root.instance.id", root);
            }
            tags.put("workflow.run.id", info.getRunId());
            tags.put("workflow.type", info.getWorkflowType());
            // An agent's activities (its model and tool calls) belong to the conversation the agent instance is.
            WorkerSpans.putConversationId(tags, info.getWorkflowType(), info.getWorkflowId());
            tags.put("workflow.activity.type", info.getActivityType());
            tags.put("workflow.activity.attempt", String.valueOf(info.getAttempt()));
            return tags;
        }

        @SuppressWarnings("unchecked")
        private Object executeInternal(EncodedValues args, Span span) {
            // Get activity name from Temporal's Activity.getExecutionContext()
            io.temporal.activity.ActivityExecutionContext activityContext =
                    io.temporal.activity.Activity.getExecutionContext();
            String activityName = activityContext.getInfo().getActivityType();

            // Handle built-in implicit activities
            if (BUILTIN_RUN.equals(activityName)) {
                return executeBuiltInRun(args);
            }
            if (BUILTIN_SEND_DATA.equals(activityName)) {
                return executeBuiltInSendData(args);
            }
            if (BUILTIN_GET_RESULT.equals(activityName)) {
                return executeBuiltInGetResult(args);
            }
            if (BUILTIN_GET_INFO.equals(activityName)) {
                return executeBuiltInGetInfo(args);
            }
            if (BUILTIN_PENDING_AGENT_EVENTS.equals(activityName)) {
                return executeBuiltInPendingAgentUpdates(args);
            }

            // Look up the registered Ballerina function for this activity
            WorkflowFunctionRef activityFunction = ACTIVITY_REGISTRY.get(activityName);
            if (activityFunction == null) {
                String errorMsg = "Activity not registered: " + activityName +
                        ". Available activities: " + ACTIVITY_REGISTRY.keySet();
                throw new IllegalArgumentException(errorMsg);
            }

            // Decode arguments from Temporal.
            // callActivity sends [namedArgsMap, callConfigMap].
            // The first argument is a Map<String,Object> of named activity args,
            // the second is the call configuration map.
            @SuppressWarnings("unchecked")
            Map<String, Object> namedArgs = args.get(0, Map.class);
            if (namedArgs == null) {
                throw new IllegalArgumentException(
                        "Malformed activity invocation for '" + activityName +
                                "': the named-argument map (args[0]) is null. " +
                                "Ensure callActivity passes a valid map<anydata> as the first argument.");
            }

            // Extract call configuration from the second argument
            boolean retryOnError = false; // default: errors are returned as values
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> callConfigMap = args.get(1, Map.class);
                if (callConfigMap != null
                        && Boolean.TRUE.equals(callConfigMap.get(CALL_CONFIG_MARKER))) {
                    Object retryOnErrorVal = callConfigMap.get(RETRY_ON_ERROR_KEY);
                    if (retryOnErrorVal instanceof Boolean) {
                        retryOnError = (Boolean) retryOnErrorVal;
                    }
                }
            } catch (Exception e) {
                // No call config available
            }

            // Reconstruct positional args by matching named map keys to the
            // function's parameter names. This ensures that omitted optional
            // parameters don't cause misalignment (e.g. when only url and auth
            // are provided but method/headers/payload are skipped).
            FunctionType funcType = (FunctionType) activityFunction.getType();
            Parameter[] allParams = funcType.getParameters();

            // Filter out typedesc parameters — they are not serialized in Temporal
            // workflow history. Capture the param so we can inject a BTypedesc<anydata>
            // as the last positional argument when calling the activity function.
            List<Parameter> dataParams = new ArrayList<>();
            Parameter typedescParam = null;
            for (Parameter p : allParams) {
                if (p.type.getTag() == TypeTags.TYPEDESC_TAG) {
                    typedescParam = p; // capture for later injection
                } else {
                    dataParams.add(p);
                }
            }

            // Find the last parameter that is present in the map so we can
            // omit trailing absent params (the invocation fills defaults for those).
            // Exception: if a typedesc parameter is present, we must pass *all*
            // data params positionally, otherwise the appended typedesc value
            // would land in the slot of an omitted trailing data param.
            int lastProvidedIndex = -1;
            for (int i = 0; i < dataParams.size(); i++) {
                if (namedArgs.containsKey(dataParams.get(i).name)) {
                    lastProvidedIndex = i;
                }
            }
            int lastIndexToBuild = (typedescParam != null)
                                   ? dataParams.size() - 1
                                   : lastProvidedIndex;

            // Build positional Ballerina args up to the last provided param
            List<Object> orderedArgs = new ArrayList<>();
            for (int i = 0; i <= lastIndexToBuild; i++) {
                Parameter param = dataParams.get(i);
                String paramName = param.name;
                if (namedArgs.containsKey(paramName)) {
                    Object raw = namedArgs.get(paramName);
                    // If the param type is an object (e.g. a client) and the
                    // wire value is a "connection:<name>" marker string,
                    // resolve it from the connection registry rather than
                    // converting to a BString. The compiler plugin guarantees
                    // every such marker has a matching registered client.
                    if (isObjectParam(param)
                            && raw instanceof String s
                            && s.startsWith(CONNECTION_MARKER_PREFIX)) {
                        String connName = s.substring(CONNECTION_MARKER_PREFIX.length());
                        BObject resolved = CONNECTION_REGISTRY.get(connName);
                        if (resolved == null) {
                            throw new IllegalStateException(
                                    "Connection '" + connName + "' is not registered "
                                            + "on this worker. The activity '"
                                            + activityName
                                            + "' expected a client object for "
                                            + "parameter '" + paramName + "'.");
                        }
                        orderedArgs.add(resolved);
                    } else {
                        orderedArgs.add(toDeclaredType(activityName, param, convertJavaToBallerinaType(raw)));
                    }
                } else {
                    // Intermediate parameter missing from the named args map.
                    // Only optional/defaultable parameters may be absent; required parameters
                    // must always be supplied by the caller.
                    if (!param.isDefault) {
                        throw new IllegalArgumentException(
                                "Required activity parameter '" + paramName
                                        + "' is missing from the activity arguments map");
                    }
                    // For typedesc-dependent activities we inject a synthetic
                    // typedesc at the end and therefore materialize omitted
                    // parameters as null in the positional arg array. This is
                    // only safe for nilable parameter types.
                    if (typedescParam != null && !isNilableType(param.type, 0)) {
                        throw new IllegalArgumentException(
                                "Activity '" + activityName + "' omits defaultable parameter '"
                                        + paramName + "' with non-nilable type in a "
                                        + "typedesc-dependent signature. Pass this argument "
                                        + "explicitly to preserve default semantics.");
                    }
                    orderedArgs.add(null); // optional/defaultable param absent → Ballerina default
                }
            }

            Object[] ballerinaArgs = orderedArgs.toArray();

            // If the activity declares a typedesc parameter, inject BTypedesc<anydata>
            // as the last positional arg. WorkflowContextNative.callActivity() applies
            // cloneWithType on the result to produce the actual target type requested
            // by the workflow caller.
            if (typedescParam != null) {
                Object[] argsWithTypedesc = new Object[ballerinaArgs.length + 1];
                System.arraycopy(ballerinaArgs, 0, argsWithTypedesc, 0, ballerinaArgs.length);
                argsWithTypedesc[ballerinaArgs.length] =
                        ValueCreator.createTypedescValue(PredefinedTypes.TYPE_ANYDATA);
                ballerinaArgs = argsWithTypedesc;
            }

            // Execute the Ballerina activity function (pointer or descriptor symbol reference). The activity
            // span is handed to the strand, so what the function observes — a model provider's chat, an HTTP
            // call, a tool's own spans — nests under the activity in the run's trace instead of starting its own.
            Object result = activityFunction.call(ballerinaRuntime,
                    WorkerSpans.strandProperties(span, activityFunction.moduleName(), activityName), ballerinaArgs);

            // Always throw ApplicationFailure when the activity returns a BError so that
            // Temporal marks the activity as ActivityFailure in the UI and history, rather
            // than as a completed activity with an error payload.
            //
            // When retryOnError=false the failure is marked non-retryable (belt-and-suspenders
            // alongside the maxAttempts=1 already set on the ActivityOptions).  The catch block
            // in WorkflowContextNative.callActivity() handles ActivityFailure in both cases and
            // converts it back to a Ballerina error for the workflow function, so the visible
            // behaviour of the workflow is unchanged.
            if (result instanceof BError bError) {
                io.temporal.failure.ApplicationFailure failure =
                        berrorToApplicationFailure(bError, "ActivityFailed");
                if (!retryOnError) {
                    failure.setNonRetryable(true);
                }
                throw failure;
            }

            // Convert result back to Java types for Temporal
            return convertBallerinaToJavaType(result);
        }

        // A wire value's inherent type is the broad one (anydata[], map<anydata>) while the activity
        // declares the narrow one; without this the first inherent-type check inside the activity panics
        // (ballerina-library#9320). A value that does not fit fails the call with the parameter named.
        private static Object toDeclaredType(String activityName, Parameter param, Object value) {
            Object converted = TypesUtil.validateAndConvertStrict(value, param.type);
            if (converted instanceof BError error) {
                throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                        "Activity '" + activityName + "' parameter '" + param.name + "' expects a value of type '"
                                + param.type + "': " + TypesUtil.errorDetail(error), "ActivityArgumentMismatch");
            }
            return converted;
        }

        /**
         * Built-in implicit activity: starts a new workflow instance.
         * <p>
         * Args layout: processName (String), input (Object, may be null).
         */
        private Object executeBuiltInRun(EncodedValues args) {
            String processName = args.get(0, String.class);
            Object input = args.get(1, Object.class);
            return WorkflowRuntime.getInstance().createInstance(processName, input);
        }

        /**
         * Built-in implicit activity: sends data (signal) to a running workflow.
         * <p>
         * Args layout: workflowId (String), dataName (String), data (Object).
         */
        private Object executeBuiltInSendData(EncodedValues args) {
            String workflowId = args.get(0, String.class);
            String dataName = args.get(1, String.class);
            Object data = args.get(2, Object.class);
            WorkflowRuntime.getInstance().sendSignalToWorkflow(workflowId, dataName, data);
            return null;
        }

        /**
         * Built-in implicit activity: gets a workflow execution result.
         * <p>
         * Args layout: workflowId (String), timeoutSeconds (int). Returns a Map with workflowId, status, result,
         * errorMessage.
         */
        @SuppressWarnings("unchecked")
        private Object executeBuiltInGetResult(EncodedValues args) {
            String workflowId = args.get(0, String.class);
            int timeoutSeconds = args.get(1, Integer.class);

            io.temporal.client.WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                throw new IllegalStateException("Workflow client not initialized");
            }

            // Fetch workflowType via DescribeWorkflowExecution (best-effort; non-fatal).
            String workflowType = "";
            try {
                DescribeWorkflowExecutionRequest describeRequest = DescribeWorkflowExecutionRequest.newBuilder()
                        .setNamespace(client.getOptions().getNamespace())
                        .setExecution(WorkflowExecution.newBuilder().setWorkflowId(workflowId).build())
                        .build();
                DescribeWorkflowExecutionResponse describeResponse = client.getWorkflowServiceStubs().blockingStub()
                        .withDeadlineAfter(GET_INFO_DEADLINE_SECONDS, TimeUnit.SECONDS)
                        .describeWorkflowExecution(describeRequest);
                workflowType = describeResponse.getWorkflowExecutionInfo().getType().getName();
            } catch (Exception e) {
                LOGGER.debug("Failed to retrieve workflowType via DescribeWorkflowExecution: {}", e.getMessage());
            }

            WorkflowStub stub = client.newUntypedWorkflowStub(workflowId);

            Object result = null;
            String status;
            String errorMessage = null;

            try {
                result = stub.getResult(timeoutSeconds, TimeUnit.SECONDS, Object.class);
                status = "COMPLETED";
            } catch (WorkflowFailedException e) {
                status = "FAILED";
                errorMessage = e.getCause() != null ? e.getCause().getMessage() : e.getMessage();
            } catch (TimeoutException e) {
                status = "FAILED";
                errorMessage = "Workflow wait timed out: " + e.getMessage();
            } catch (Exception e) {
                status = "FAILED";
                errorMessage = e.getMessage();
            }

            Map<String, Object> info = new HashMap<>();
            info.put("workflowId", workflowId);
            info.put("workflowType", workflowType);
            info.put("status", status);
            info.put("result", result);
            info.put(TaskKeys.ERROR_MESSAGE, errorMessage);
            return info;
        }

        /**
         * Executes the built-in pending-agent-updates query off the workflow thread: returns the agent's
         * accepted-but-unanswered update turns as a list of {@code {updateId, eventName}} maps.
         */
        private Object executeBuiltInPendingAgentUpdates(EncodedValues args) {
            String agentId = args.get(0, String.class);
            WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                throw new IllegalStateException("Workflow client not initialized");
            }
            return client.newUntypedWorkflowStub(agentId)
                    .query(WorkflowWorkerNative.PENDING_AGENT_EVENTS_QUERY, Object.class);
        }

        private Object executeBuiltInGetInfo(EncodedValues args) {
            String workflowId = args.get(0, String.class);

            WorkflowClient client = WorkflowWorkerNative.getWorkflowClient();
            if (client == null) {
                throw new IllegalStateException("Workflow client not initialized");
            }

            DescribeWorkflowExecutionRequest request = DescribeWorkflowExecutionRequest.newBuilder()
                    .setNamespace(client.getOptions().getNamespace())
                    .setExecution(WorkflowExecution.newBuilder().setWorkflowId(workflowId).build())
                    .build();

            DescribeWorkflowExecutionResponse response;
            try {
                response = client.getWorkflowServiceStubs().blockingStub()
                                 .withDeadlineAfter(GET_INFO_DEADLINE_SECONDS, TimeUnit.SECONDS)
                                 .describeWorkflowExecution(request);
            } catch (io.grpc.StatusRuntimeException e) {
                throw new IllegalStateException(
                        "gRPC error describing workflow '" + workflowId +
                                "' in namespace '" + client.getOptions().getNamespace() +
                                "': [" + e.getStatus().getCode() + "] " + e.getStatus().getDescription(), e);
            } catch (Exception e) {
                throw new IllegalStateException(
                        "Failed to describe workflow '" + workflowId +
                                "' in namespace '" + client.getOptions().getNamespace() + "'", e);
            }

            io.temporal.api.workflow.v1.WorkflowExecutionInfo execInfo =
                    response.getWorkflowExecutionInfo();
            String workflowType = execInfo.getType().getName();
            io.temporal.api.enums.v1.WorkflowExecutionStatus status = execInfo.getStatus();
            String statusStr = switch (status) {
                case WORKFLOW_EXECUTION_STATUS_RUNNING -> "RUNNING";
                case WORKFLOW_EXECUTION_STATUS_COMPLETED -> "COMPLETED";
                case WORKFLOW_EXECUTION_STATUS_FAILED -> "FAILED";
                case WORKFLOW_EXECUTION_STATUS_CANCELED -> "CANCELED";
                case WORKFLOW_EXECUTION_STATUS_TERMINATED -> "TERMINATED";
                case WORKFLOW_EXECUTION_STATUS_CONTINUED_AS_NEW -> "CONTINUED_AS_NEW";
                case WORKFLOW_EXECUTION_STATUS_TIMED_OUT -> "TIMED_OUT";
                default -> "UNKNOWN";
            };

            if ("RUNNING".equals(statusStr) && isSuspendedMemo(client, execInfo)) {
                statusStr = "SUSPENDED";
            }

            Map<String, Object> info = new HashMap<>();
            info.put("workflowId", workflowId);
            info.put("workflowType", workflowType);
            info.put("status", statusStr);
            // The kind memo is only readable off the workflow thread, so resolve it here and
            // let the caller carry it into the record — its id-prefix fallback cannot classify
            // the bare ids new executions issue.
            try {
                io.temporal.api.common.v1.Payload kindPayload =
                        execInfo.getMemo().getFieldsMap().get(TaskKeys.KIND);
                if (kindPayload != null && !kindPayload.getData().isEmpty()) {
                    String kind = client.getOptions().getDataConverter()
                            .fromPayload(kindPayload, String.class, String.class);
                    if (kind != null && !kind.isBlank()) {
                        info.put("kind", kind);
                    }
                }
            } catch (Exception e) {
                // The kind is a routing hint; an info read must not fail over it.
            }
            return info;
        }
    }

    /**
     * Returns {@code true} when the execution's memo carries the {@link #SUSPENDED_MEMO_KEY} flag upserted by the
     * {@code __wf_suspend} signal handler — i.e. the workflow is running but paused via the management API.
     *
     * @param client   the Temporal client (for its data converter)
     * @param execInfo the execution info returned by Describe/List visibility calls
     * @return whether the workflow is currently marked suspended
     */
    public static boolean isSuspendedMemo(WorkflowClient client,
                                          io.temporal.api.workflow.v1.WorkflowExecutionInfo execInfo) {
        try {
            io.temporal.api.common.v1.Payload payload =
                    execInfo.getMemo().getFieldsMap().get(SUSPENDED_MEMO_KEY);
            if (payload == null) {
                return false;
            }
            Boolean suspended = client.getOptions().getDataConverter()
                    .fromPayload(payload, Boolean.class, Boolean.class);
            return Boolean.TRUE.equals(suspended);
        } catch (Exception e) {
            return false;
        }
    }
}

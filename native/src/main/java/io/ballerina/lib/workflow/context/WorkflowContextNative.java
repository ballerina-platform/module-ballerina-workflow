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

package io.ballerina.lib.workflow.context;

import io.ballerina.lib.workflow.ModuleUtils;
import io.ballerina.lib.workflow.TaskKeys;
import io.ballerina.lib.workflow.runtime.nativeimpl.InstanceReads;
import io.ballerina.lib.workflow.runtime.nativeimpl.WaitUtils;
import io.ballerina.lib.workflow.utils.TypesUtil;
import io.ballerina.lib.workflow.worker.ActivityNaming;
import io.ballerina.lib.workflow.worker.InstanceIdNaming;
import io.ballerina.lib.workflow.worker.WorkflowWorkerNative;
import io.ballerina.runtime.api.creators.ErrorCreator;
import io.ballerina.runtime.api.types.FunctionType;
import io.ballerina.runtime.api.types.Parameter;
import io.ballerina.runtime.api.types.Type;
import io.ballerina.runtime.api.types.TypeTags;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BFunctionPointer;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.api.values.BTypedesc;
import io.temporal.api.enums.v1.ParentClosePolicy;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.CanceledFailure;
import io.temporal.failure.ChildWorkflowFailure;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.ChildWorkflowStub;
import io.temporal.workflow.ExternalWorkflowStub;
import io.temporal.workflow.Promise;
import io.temporal.workflow.SignalExternalWorkflowException;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowLocal;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Native implementation for workflow context operations. Provides workflow-specific operations like sleep, state
 * queries, and activity execution.
 *
 * <p>ARCHITECTURE NOTES:
 * <ul>
 *   <li>Per-Instance ServiceObject: Each workflow execution gets its own ServiceObject instance
 *       (created in WorkflowWorkerNative.createServiceInstance()) to avoid state sharing between
 *       workflow instances, including during replay scenarios.</li>
 *   <li>Context objects are created per workflow execution and hold workflow-specific information.</li>
 *   <li>Activity execution is done via ctx.callActivity() remote method on the Context client.</li>
 *   <li>Signal handling is done via Ballerina's wait action with event futures.</li>
 * </ul>
 *
 * @since 0.1.0
 */
public final class WorkflowContextNative {

    // Key used to mark a call configuration map passed as the last activity argument
    private static final String CALL_CONFIG_MARKER = "__callConfig__";
    private static final String RETRY_ON_ERROR_KEY = "retryOnError";
    /**
     * Call-site identity, as {@code <activity>#<ordinal>}. Travels in the call config the
     * activity already carries — unlike an activity id, which the SDK does not let us choose,
     * and unlike the activity type, which participates in replay validation. Activity *inputs*
     * are not validated on replay, so adding this key is safe for in-flight executions.
     */
    public static final String STEP_ID_KEY = "stepId";

    /** Memo key naming the review's OWN graph node, as opposed to the step it reviews. */
    public static final String REVIEW_STEP_ID_KEY = "reviewStepId";

    /** What a review node's id adds to the reviewed step's id; mirrors the compiler plugin. */
    public static final String REVIEW_STEP_ID_SUFFIX = "#review";

    private WorkflowContextNative() {
        // Utility class, prevent instantiation
    }

    /**
     * Execute an activity function within the workflow context.
     * <p>
     * This is the remote method implementation for ctx->callActivity(). Activities are non-deterministic operations
     * that should only be executed once during workflow execution (not during replay).
     * <p>
     * The method uses dependent typing - the return type is determined by the typedesc parameter and the result is
     * converted using cloneWithType.
     * <p>
     * The {@code retryPolicy} parameter controls failure behaviour:
     * <ul>
     *   <li>{@code null} / NoRetry — the error is returned as a Ballerina value; no retry.</li>
     *   <li>AutoRetry BMap — Temporal automatic backoff retry using the configured fields.</li>
     *   <li>ManualRetry string sentinel — on failure a built-in review-activity child workflow is
     *       started; execution blocks until a human decides to retry, retry with different
     *       input, or permanently fail the activity. Task name is derived from the activity.</li>
     * </ul>
     *
     * @param self             the Context BObject (self reference from Ballerina)
     * @param activityFunction the activity function to execute
     * @param args             the map&lt;anydata&gt; args containing arguments to pass to the activity
     * @param typedesc         the expected return type descriptor for dependent typing
     * @param stepId           the compiler-injected call-site identity, or nil
     * @param options          the {@code CallActivityOptions} record; carries {@code retryPolicy}
     *                         (null for NoRetry, AutoRetry BMap, or ManualRetry string sentinel)
     *                         and, being open, whatever a future version adds
     * @return the result of the activity execution converted to the expected type, or an error
     */
    @SuppressWarnings("unchecked")
    public static Object callActivity(BObject self, BFunctionPointer activityFunction, BMap<BString, Object> args,
                                      BTypedesc typedesc, Object stepId, BMap<BString, Object> options) {
        Object retryPolicy = options.get(StringUtils.fromString(RETRY_POLICY_FIELD));
        Object approvalPolicy = options.get(StringUtils.fromString(APPROVAL_POLICY_FIELD));
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            String simpleActivityName = activityFunction.getType().getName();
            String workflowType = Workflow.getInfo().getWorkflowType();
            // The plain activity name for executions started since the naming patch; the legacy
            // qualified name for older ones, whose history records it.
            String fullActivityName = ActivityNaming.activityTypeFor(workflowType, simpleActivityName);

            Map<String, Object> namedArgs = convertArgsMapWithConnectionMarkers(args);

            // Three shapes share one union: a review names an audience, AutoRetry names attempts,
            // RetryBeforeReview names both. A mapping naming neither is a mistake, not AutoRetry.
            ReviewDeclaration review = readHumanReview(retryPolicy);
            boolean retries = retriesBeforeReview(retryPolicy);
            if (review == null && retryPolicy instanceof BMap<?, ?> policy && (!retries || declaresAudience(policy))) {
                return ErrorCreator.createError(StringUtils.fromString(
                        "retryPolicy of '" + simpleActivityName + "' must name 'userRoles' or 'users'"));
            }
            boolean isAutoRetry = retries;

            // Build the call config map forwarded to the activity adapter
            Map<String, Object> callConfig = new HashMap<>();
            callConfig.put(CALL_CONFIG_MARKER, true);
            callConfig.put(RETRY_ON_ERROR_KEY, isAutoRetry);
            String stepIdValue = stepId instanceof BString bStepId ? bStepId.getValue() : null;
            if (stepIdValue != null) {
                callConfig.put(STEP_ID_KEY, stepIdValue);
            }

            ReviewDeclaration gate = readHumanReview(approvalPolicy);
            if (gate == null && approvalPolicy instanceof BMap<?, ?>) {
                return ErrorCreator.createError(StringUtils.fromString(
                        "approvalPolicy of '" + simpleActivityName + "' must name 'userRoles' or 'users'"));
            }
            if (gate != null) {
                Object approved = awaitApproval(gate, workflowType, simpleActivityName, fullActivityName,
                        namedArgs, stepIdValue);
                if (approved instanceof BError denied) {
                    return denied;
                }
                namedArgs = (Map<String, Object>) approved;
            }

            io.temporal.activity.ActivityOptions.Builder optionsBuilder =
                    io.temporal.activity.ActivityOptions.newBuilder().setStartToCloseTimeout(
                            java.time.Duration.ofMinutes(5));
            if (!isAutoRetry) {
                optionsBuilder.setRetryOptions(
                        io.temporal.common.RetryOptions.newBuilder().setMaximumAttempts(1).build());
            } else {
                optionsBuilder.setRetryOptions(buildPerCallRetryOptions((BMap<BString, Object>) retryPolicy));
            }
            if (stepIdValue != null) {
                // Also visible in the Temporal UI, on servers that record user metadata.
                optionsBuilder.setSummary(stepIdValue);
            }

            if (review != null) {
                // Each attempt runs under the same options; a failure raises a review and the loop repeats
                // on the reviewer's say-so.
                return executeWithManualRetry(fullActivityName, workflowType, simpleActivityName, namedArgs,
                        callConfig, review, typedesc, stepIdValue, optionsBuilder.build());
            }

            io.temporal.workflow.ActivityStub activityStub = Workflow.newUntypedActivityStub(optionsBuilder.build());

            Object result = activityStub.execute(fullActivityName, Object.class, new Object[]{namedArgs, callConfig});

            Object ballerinaResult = TypesUtil.convertJavaToBallerinaType(result);
            return TypesUtil.cloneWithType(ballerinaResult, typedesc.getDescribingType());

        } catch (io.temporal.failure.ActivityFailure e) {
            Throwable cause = e.getCause();
            String errorMsg;
            if (cause instanceof io.temporal.failure.ApplicationFailure appFailure) {
                errorMsg = appFailure.getOriginalMessage();
            } else {
                errorMsg = cause != null ? cause.getMessage() : e.getMessage();
            }
            return ErrorCreator.createError(StringUtils.fromString(errorMsg));
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString("Activity execution failed: " + e.getMessage()));
        }
    }

    // Field names of the Ballerina policy records read here.
    private static final String RETRY_POLICY_FIELD = "retryPolicy";
    private static final String APPROVAL_POLICY_FIELD = "approvalPolicy";
    private static final String TIMEOUT_FIELD = "timeout";
    private static final String MAX_RETRIES_FIELD = "maxRetries";

    /**
     * A review as declared: its audience, wording and deadline. Null wording means "derive it from
     * the activity being reviewed"; the audience lists are never null.
     *
     * @param userRoles     roles permitted to answer
     * @param users         user ids permitted to answer
     * @param excludedUsers user ids that may not answer
     * @param excludedRoles roles that may not answer
     * @param administratorRoles roles that administer the review
     * @param administratorUsers user ids that administer the review
     * @param title         inbox summary, or null to derive it
     * @param description   context shown with the decision, or null to derive it
     * @param timeoutMillis how long to wait for a decision, or null to wait indefinitely
     */
    record ReviewDeclaration(String[] userRoles, String[] users, String[] excludedUsers, String[] excludedRoles,
                             String[] administratorRoles, String[] administratorUsers,
                             String title, String description, Long timeoutMillis) {

        boolean namesNobody() {
            return userRoles.length == 0 && users.length == 0;
        }

        static ReviewDeclaration rolesOnly(String[] userRoles, String title, String description, Long timeoutMillis) {
            return new ReviewDeclaration(userRoles != null ? userRoles : new String[0], new String[0],
                    new String[0], new String[0], new String[0], new String[0], title, description, timeoutMillis);
        }
    }

    // A policy mapping is review-bearing when it names an audience; AutoRetry never does.
    @SuppressWarnings("unchecked")
    static ReviewDeclaration readHumanReview(Object retryPolicy) {
        if (!(retryPolicy instanceof BMap<?, ?> raw)) {
            return null;
        }
        BMap<BString, Object> policy = (BMap<BString, Object>) raw;
        Object roles = policy.get(StringUtils.fromString(TaskKeys.USER_ROLES));
        Object users = policy.get(StringUtils.fromString(TaskKeys.USERS));
        if (roles == null && users == null) {
            return null;
        }
        Object timeout = policy.get(StringUtils.fromString(TIMEOUT_FIELD));
        ReviewDeclaration decl = new ReviewDeclaration(
                rolesOf(roles),
                rolesOf(users),
                rolesOf(policy.get(StringUtils.fromString(TaskKeys.EXCLUDED_USERS))),
                rolesOf(policy.get(StringUtils.fromString(TaskKeys.EXCLUDED_ROLES))),
                rolesOf(policy.get(StringUtils.fromString(TaskKeys.ADMINISTRATOR_ROLES))),
                rolesOf(policy.get(StringUtils.fromString(TaskKeys.ADMINISTRATOR_USERS))),
                stringFieldOf(policy, TaskKeys.TITLE),
                stringFieldOf(policy, TaskKeys.DESCRIPTION),
                timeout instanceof BMap<?, ?> duration
                        ? computeTimeoutMillis((BMap<BString, Object>) duration) : null);
        // Present but empty names nobody: not a review, so the caller reports the misdeclaration.
        return decl.namesNobody() ? null : decl;
    }

    // RetryBeforeReview carries AutoRetry's fields beside the review's; maxRetries always has a value.
    // A mapping that spells out userRoles or users declared a review; naming nobody there is not AutoRetry.
    private static boolean declaresAudience(BMap<?, ?> policy) {
        return policy.containsKey(StringUtils.fromString(TaskKeys.USER_ROLES))
                || policy.containsKey(StringUtils.fromString(TaskKeys.USERS));
    }

    static boolean retriesBeforeReview(Object retryPolicy) {
        return retryPolicy instanceof BMap<?, ?> policy
                && policy.containsKey(StringUtils.fromString(MAX_RETRIES_FIELD));
    }

    /** One role or a list of them, as a plain array. */
    private static String[] rolesOf(Object roles) {
        if (roles instanceof BString single) {
            return new String[]{single.getValue()};
        }
        if (roles instanceof io.ballerina.runtime.api.values.BArray list) {
            String[] values = new String[(int) list.size()];
            for (int i = 0; i < values.length; i++) {
                values[i] = String.valueOf(list.get(i));
            }
            return values;
        }
        return new String[0];
    }

    /** A record's string field, or null when absent, nil, or blank. */
    private static String stringFieldOf(BMap<BString, Object> record, String field) {
        Object value = record.get(StringUtils.fromString(field));
        if (value instanceof BString text && !text.getValue().isBlank()) {
            return text.getValue();
        }
        return null;
    }

    /**
     * Executes the given activity in a loop, starting a built-in review-activity child workflow whenever the
     * activity fails,
     * and repeating based on the human's decision.
     * <p>
     * Loop exits when:
     * <ul>
     *   <li>The activity succeeds — result is returned.</li>
     *   <li>The human chooses {@code "fail"} — the original error is returned.</li>
     * </ul>
     * Between attempts the human can choose {@code "retry"} (same args) or
     * {@code "retry-with-input"} (override args map).
     */
    @SuppressWarnings("unchecked")
    private static Object executeWithManualRetry(String fullActivityName, String workflowType,
                                                 String simpleActivityName,
                                                 Map<String, Object> initialArgs, Map<String, Object> callConfig,
                                                 ReviewDeclaration review, BTypedesc typedesc, String stepId,
                                                 io.temporal.activity.ActivityOptions activityOptions) {
        io.temporal.workflow.ActivityStub activityStub = Workflow.newUntypedActivityStub(activityOptions);

        Map<String, Object> currentArgs = initialArgs;
        String lastErrorMsg = null;

        while (true) {
            try {
                WorkflowWorkerNative.awaitWhileSuspended();
                Object result = activityStub.execute(fullActivityName, Object.class,
                                                     new Object[]{currentArgs, callConfig});
                Object ballerinaResult = TypesUtil.convertJavaToBallerinaType(result);
                return TypesUtil.cloneWithType(ballerinaResult, typedesc.getDescribingType());

            } catch (io.temporal.failure.ActivityFailure e) {
                Throwable cause = e.getCause();
                if (cause instanceof io.temporal.failure.ApplicationFailure appFailure) {
                    lastErrorMsg = appFailure.getOriginalMessage();
                } else {
                    lastErrorMsg = cause != null ? cause.getMessage() : e.getMessage();
                }
            }

            // Activity failed — start a review-activity child workflow and await the human decision
            Map<String, Object> decision = callBuiltinReviewActivity(workflowType, fullActivityName,
                    simpleActivityName, currentArgs, lastErrorMsg, review, stepId);

            String action = actionOf(decision);
            if (TaskKeys.ACTION_PROCEED.equals(action)) {
                continue;
            }
            if (TaskKeys.ACTION_PROCEED_WITH_INPUT.equals(action)) {
                currentArgs = mergedArgs(currentArgs, decision);
                continue;
            }
            return reviewError(decision, fullActivityName, TaskKeys.TRIGGER_ON_FAILURE,
                    lastErrorMsg != null ? lastErrorMsg : "Activity failed and the review decision was 'reject'");
        }
    }

    // The approval gate: a PRE_RUN review; proceed yields the (possibly edited) arguments, else an error.
    private static Object awaitApproval(ReviewDeclaration gate, String workflowType, String simpleActivityName,
                                        String fullActivityName, Map<String, Object> args, String stepId) {
        Map<String, Object> decision = startReviewActivity(TaskKeys.TRIGGER_PRE_RUN,
                ActivityNaming.reviewTaskNameFor(workflowType, simpleActivityName), fullActivityName, args, "",
                gate, stepId);
        String action = actionOf(decision);
        if (TaskKeys.ACTION_PROCEED.equals(action)) {
            return args;
        }
        if (TaskKeys.ACTION_PROCEED_WITH_INPUT.equals(action)) {
            return mergedArgs(args, decision);
        }
        return reviewError(decision, fullActivityName, TaskKeys.TRIGGER_PRE_RUN, null);
    }

    private static String actionOf(Map<String, Object> decision) {
        Object action = decision.get(TaskKeys.ACTION);
        return action == null ? TaskKeys.ACTION_REJECT : String.valueOf(action);
    }

    // The reviewer's edits override; omitted keys keep their values, so a partial form drops nothing.
    private static Map<String, Object> mergedArgs(Map<String, Object> current, Map<String, Object> decision) {
        if (!(decision.get(TaskKeys.INPUT) instanceof Map<?, ?> edits)) {
            return current;
        }
        Map<String, Object> merged = new HashMap<>(current);
        edits.forEach((key, value) -> merged.put(String.valueOf(key), value));
        return merged;
    }

    /**
     * The typed error for a review that did not proceed: timed out, rejected, or ended without a
     * decision. For a failed activity the original failure travels as the cause and, for a rejection,
     * keeps its message so existing callers still read it.
     */
    private static BError reviewError(Map<String, Object> decision, String activityName, String trigger,
                                      String causeMessage) {
        BError cause = causeMessage == null ? null : ErrorCreator.createError(StringUtils.fromString(causeMessage));
        String taskName = String.valueOf(decision.getOrDefault(TaskKeys.TASK_NAME, activityName));
        String taskId = String.valueOf(decision.getOrDefault(TaskKeys.TASK_ID, "unknown"));
        BMap<BString, Object> detail = io.ballerina.runtime.api.creators.ValueCreator.createMapValue();
        detail.put(StringUtils.fromString(TaskKeys.TASK_NAME), StringUtils.fromString(taskName));
        detail.put(StringUtils.fromString("taskWorkflowId"), StringUtils.fromString(taskId));
        detail.put(StringUtils.fromString(TaskKeys.ACTIVITY_NAME), StringUtils.fromString(activityName));
        detail.put(StringUtils.fromString(TaskKeys.TRIGGER), StringUtils.fromString(trigger));
        Object feedback = decision.get(TaskKeys.FEEDBACK);
        String note = feedback instanceof String fb && !fb.isBlank() ? fb : null;

        if (Boolean.TRUE.equals(decision.get(TaskKeys.TIMED_OUT))) {
            String after = String.valueOf(decision.getOrDefault(TaskKeys.TIMED_OUT_AFTER, "unknown"));
            detail.put(StringUtils.fromString(TaskKeys.TIMED_OUT_AFTER), StringUtils.fromString(after));
            detail.put(StringUtils.fromString(TaskKeys.TIMED_OUT_AT),
                    StringUtils.fromString(String.valueOf(decision.getOrDefault(TaskKeys.TIMED_OUT_AT, "unknown"))));
            return moduleError("ReviewTimeoutError",
                    "Review of '" + activityName + "' timed out after " + after, cause, detail);
        }
        if (Boolean.TRUE.equals(decision.get(TaskKeys.FAILED))) {
            return moduleError("ReviewFailedError", "Review of '" + activityName + "' ended without a decision"
                    + (note != null ? ": " + note : ""), cause, null);
        }
        detail.put(StringUtils.fromString(TaskKeys.FEEDBACK), note == null ? null : StringUtils.fromString(note));
        Object by = decision.get(TaskKeys.DECIDED_BY);
        detail.put(StringUtils.fromString("rejectedBy"), by instanceof String s ? StringUtils.fromString(s) : null);
        String message = causeMessage != null
                ? causeMessage + (note != null ? " (reviewer: " + note + ")" : "")
                : "Review of '" + activityName + "' was rejected" + (note != null ? ": " + note : "");
        return moduleError("ReviewRejectedError", message, cause, detail);
    }

    private static BError moduleError(String type, String message, BError cause, BMap<BString, Object> detail) {
        try {
            return ErrorCreator.createError(ModuleUtils.getModule(), type, StringUtils.fromString(message), cause,
                    detail);
        } catch (Exception e) {
            // Module types are absent in bare unit tests; keep the message and the cause.
            return ErrorCreator.createError(StringUtils.fromString(type + ": " + message), cause);
        }
    }

    /**
     * Starts a built-in review-activity child workflow and blocks until a human sends a {@code "taskDecision"}
     * signal. Returns the signal payload map ({@code action}, optionally {@code input}/{@code feedback}).
     * <p>Used for the on-failure manual-retry path (via {@link #callBuiltinReviewActivity}); the pre-run
     * approval gate (PRE_RUN) shares this starter when gated-activity policies land.
     *
     * @param trigger          {@code "PRE_RUN"} (approval gate) or {@code "ON_FAILURE"} (rerun decision)
     * @param qualifiedTaskName the qualified review task name, from
     *                          {@link ActivityNaming#reviewTaskNameFor} — what the task is
     *                          listed under and what its child workflow type is derived from
     * @param activityType     the Temporal activity type being reviewed, used to look its input
     *                         schema up in the registry
     * @param activityArgs     the proposed (or last-attempted) arguments, shown to the reviewer
     * @param errorMessage     the failure message for ON_FAILURE, or empty/null for PRE_RUN
     * @param userRoles        roles permitted to decide (empty → any role)
     * @param timeoutMillis    max wait for a decision, or null to wait indefinitely
     * @param stepId           the reviewed step's identity, so the review attaches to that step in an
     *                         instance diagram rather than becoming a step of its own, or nil
     * @return the decision map
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> startReviewActivity(String trigger, String qualifiedTaskName, String activityType,
                                                   Map<String, Object> activityArgs, String errorMessage,
                                                   String[] userRoles, Long timeoutMillis, String stepId) {
        return startReviewActivity(trigger, qualifiedTaskName, activityType, activityArgs, errorMessage,
                userRoles, timeoutMillis, stepId, null, null);
    }

    // Roles, wording and deadline only: the agent paths carry no assignment lists until Phase 3.
    static Map<String, Object> startReviewActivity(String trigger, String qualifiedTaskName, String activityType,
                                                   Map<String, Object> activityArgs, String errorMessage,
                                                   String[] userRoles, Long timeoutMillis, String stepId,
                                                   String titleOverride, String descriptionOverride) {
        return startReviewActivity(trigger, qualifiedTaskName, activityType, activityArgs, errorMessage,
                ReviewDeclaration.rolesOnly(userRoles, titleOverride, descriptionOverride, timeoutMillis), stepId);
    }

    /**
     * Starts a review child and blocks for its decision. Every decision map returned carries the
     * review's {@code taskId} and {@code taskName} beside the action, so a caller can build a typed
     * error from it; null wording in the declaration means the derived phrasing stands.
     *
     * @return the decision map
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> startReviewActivity(String trigger, String qualifiedTaskName, String activityType,
                                                   Map<String, Object> activityArgs, String errorMessage,
                                                   ReviewDeclaration decl, String stepId) {
        WorkflowWorkerNative.awaitWhileSuspended();

        String fullActivityName = qualifiedTaskName;
        String parentWorkflowId = Workflow.getInfo().getWorkflowId();
        // A bare UUID: the kind travels in the memo and the reviewed activity in the type name,
        // so the id carries no classification of its own. Gated per execution — a run whose
        // history recorded a prefixed id must keep issuing it, or it fails replay validation.
        String reviewId = InstanceIdNaming.childInstanceId("reviewactivity-", Workflow.randomUUID().toString());

        // Temporal WorkflowType carries the reviewed activity's qualified name (mirroring the
        // humantask- child types) so the reviewed activity is identifiable from the type alone.
        String reviewTypeName = WorkflowWorkerNative.REVIEW_ACTIVITY_TYPE_PREFIX + qualifiedTaskName;
        WorkflowWorkerNative.ensureReviewActivityRegistered(reviewTypeName);

        // Title and description distinguish the review trigger for task inboxes: a failed
        // activity awaiting a rerun decision reads differently from a pre-run approval gate.
        // Titles carry the short activity name — the workflow qualifier travels in taskName
        // and parentWorkflowType, and repeating it in the title says everything twice.
        boolean onFailure = TaskKeys.TRIGGER_ON_FAILURE.equals(trigger);
        String shortActivityName = fullActivityName.substring(fullActivityName.lastIndexOf('.') + 1);
        String title = decl.title() != null ? decl.title() : onFailure
                ? "Review failed activity: " + shortActivityName
                : "Approval required: " + shortActivityName;
        String description = decl.description() != null ? decl.description() : onFailure
                ? "Activity '" + fullActivityName + "' failed with: "
                        + (errorMessage != null && !errorMessage.isBlank() ? errorMessage : "an unknown error")
                        + ". Proceed to rerun it with the original input, proceed with edited input, "
                        + "or reject to surface the failure to the workflow."
                : "Activity '" + fullActivityName + "' is awaiting approval before it runs. "
                        + "Proceed to run it with the proposed input, proceed with edited input, "
                        + "or reject to skip the call.";

        TaskRecord task = TaskRecord.builder(TaskRecord.REVIEW_ACTIVITY)
                .taskId(reviewId).taskName(qualifiedTaskName)
                .parentWorkflowId(parentWorkflowId).rootWorkflowId(rootWorkflowId())
                .parentWorkflowType(currentWorkflowDefinitionName())
                .stepId(stepId).title(title).description(description)
                .userRoles(List.of(decl.userRoles())).users(List.of(decl.users()))
                .excludedUsers(List.of(decl.excludedUsers())).excludedRoles(List.of(decl.excludedRoles()))
                .administratorRoles(List.of(decl.administratorRoles()))
                .administratorUsers(List.of(decl.administratorUsers()))
                .taskInput(activityArgs)
                .formSchema(deriveReviewInputSchema(activityType, activityArgs))
                .timeoutMillis(decl.timeoutMillis())
                .createdAt(Instant.ofEpochMilli(Workflow.currentTimeMillis()).toString())
                .trigger(trigger).activityName(fullActivityName).errorMessage(errorMessage)
                .build();

        // REQUEST_CANCEL (not TERMINATE) so a review retired by its parent closing ends as
        // CANCELED — distinguishable from an admin terminating the task (ballerina-library#8892).
        io.temporal.workflow.ChildWorkflowOptions.Builder optsBuilder =
                io.temporal.workflow.ChildWorkflowOptions.newBuilder().setWorkflowId(reviewId).setParentClosePolicy(
                        ParentClosePolicy.PARENT_CLOSE_POLICY_REQUEST_CANCEL)
                        .setMemo(task.toMemo());
        if (WorkflowWorkerNative.isKindSearchAttributeReady()) {
            // The indexed kind, so lists can include or exclude reviews server-side. Not part of
            // replay command validation, so the gate is safe for in-flight executions.
            optsBuilder.setTypedSearchAttributes(io.temporal.common.SearchAttributes.newBuilder()
                    .set(WorkflowWorkerNative.WORKFLOW_KIND_KEY, "REVIEW_ACTIVITY").build());
        }

        io.temporal.workflow.ChildWorkflowStub childStub = Workflow.newUntypedChildWorkflowStub(
                reviewTypeName, optsBuilder.build());

        Map<String, Object> decision;
        try {
            Object rawResult = childStub.execute(Object.class, task.toInputs());
            decision = rawResult instanceof Map<?, ?> resultMap
                    ? new HashMap<>((Map<String, Object>) resultMap) : new HashMap<>();
            decision.putIfAbsent(TaskKeys.ACTION, TaskKeys.ACTION_REJECT);
        } catch (ChildWorkflowFailure e) {
            decision = reviewFailureDecision(e);
        }
        decision.put(TaskKeys.TASK_ID, reviewId);
        decision.put(TaskKeys.TASK_NAME, qualifiedTaskName);
        recordReviewDecision(reviewId, qualifiedTaskName, decision);
        return decision;
    }

    // The child ended without a decision: a timeout is reported as one, anything else as a plain reject.
    private static Map<String, Object> reviewFailureDecision(ChildWorkflowFailure e) {
        Map<String, Object> decision = new HashMap<>();
        decision.put(TaskKeys.ACTION, TaskKeys.ACTION_REJECT);
        if (e.getCause() instanceof ApplicationFailure af
                && WorkflowWorkerNative.REVIEW_TIMEOUT_FAILURE_TYPE.equals(af.getType())) {
            String msg = af.getOriginalMessage();
            String[] parts = msg == null ? new String[0] : msg.split("\\|", -1);
            decision.put(TaskKeys.TIMED_OUT, true);
            decision.put(TaskKeys.TIMED_OUT_AFTER, parts.length > 2 ? parts[2] : "unknown");
            decision.put(TaskKeys.TIMED_OUT_AT, parts.length > 3 ? parts[3] : "unknown");
            decision.put(TaskKeys.FEEDBACK, "the review timed out before a human decided");
            return decision;
        }
        decision.put(TaskKeys.FAILED, true);
        decision.put(TaskKeys.FEEDBACK, e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        return decision;
    }

    // The current workflow's user-facing type: the Temporal type without the "workflow-" prefix.
    static String currentWorkflowDefinitionName() {
        String rawType = Workflow.getInfo().getWorkflowType();
        return rawType.startsWith(WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX)
                ? rawType.substring(WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX.length()) : rawType;
    }

    // On-failure manual-retry review (the ManualRetry policy). Delegates to the shared starter.
    private static Map<String, Object> callBuiltinReviewActivity(String workflowType, String activityType,
                                                                 String simpleActivityName,
                                                                 Map<String, Object> activityArgs,
                                                                 String errorMessage, ReviewDeclaration review,
                                                                 String stepId) {
        // A review's name is always derived from the activity it reviews; so are its title
        // and description when the declaration stated none.
        return startReviewActivity(TaskKeys.TRIGGER_ON_FAILURE,
                ActivityNaming.reviewTaskNameFor(workflowType, simpleActivityName),
                activityType, activityArgs, errorMessage, review, stepId);
    }

    /**
     * Builds the JSON Schema for a review activity's {@code proceed-with-input} form: an object whose properties are
     * the reviewed activity's data parameters (ballerina-library#8895). Preferred source is the registered activity
     * function's signature (accurate types); when the activity is not in this JVM's registry (e.g. an agent tool
     * closure) the schema is derived from the recorded argument values instead. The values themselves are served
     * separately as {@code activityArgs} so a form can be pre-filled.
     */
    private static String deriveReviewInputSchema(String fullActivityName, Map<String, Object> activityArgs) {
        try {
            io.ballerina.lib.workflow.worker.WorkflowFunctionRef fn =
                    WorkflowWorkerNative.getActivityRegistry().get(fullActivityName);
            if (fn != null && fn.getType() instanceof FunctionType funcType) {
                Parameter[] allParams = funcType.getParameters();
                List<Parameter> dataParams = new ArrayList<>();
                if (allParams != null) {
                    for (Parameter p : allParams) {
                        // Skip non-data parameters a reviewer can never supply: typedescs and
                        // client objects (connections are bound at registration, not per call).
                        if (p.type.getTag() == TypeTags.TYPEDESC_TAG || WorkflowWorkerNative.isObjectParam(p)) {
                            continue;
                        }
                        dataParams.add(p);
                    }
                }
                Parameter[] params = dataParams.toArray(new Parameter[0]);
                // Honor parameter defaults: a defaultable activity parameter need not be supplied
                // by the reviewer, so it must not appear in the schema's `required` list.
                return TypesUtil.toJsonSchemaForParameters(params, 0, params.length, true);
            }
        } catch (Exception e) {
            // Fall through to the value-derived schema below.
        }

        Map<String, Object> properties = new java.util.LinkedHashMap<>();
        if (activityArgs != null) {
            for (Map.Entry<String, Object> entry : activityArgs.entrySet()) {
                Map<String, Object> prop = new java.util.LinkedHashMap<>();
                String jsonType = jsonTypeOf(entry.getValue());
                if (jsonType != null) {
                    prop.put("type", jsonType);
                }
                properties.put(entry.getKey(), prop);
            }
        }
        Map<String, Object> root = new java.util.LinkedHashMap<>();
        root.put("type", "object");
        root.put("properties", properties);
        return TypesUtil.toJsonString(root);
    }

    // Maps a recorded argument value to its JSON Schema type name, or null when unknown (nil values).
    private static String jsonTypeOf(Object value) {
        if (value instanceof String) {
            return "string";
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        if (value instanceof Integer || value instanceof Long) {
            return "integer";
        }
        if (value instanceof Number) {
            return "number";
        }
        if (value instanceof Map) {
            return "object";
        }
        if (value instanceof List || (value != null && value.getClass().isArray())) {
            return "array";
        }
        return null;
    }

    /**
     * Builds Temporal {@link io.temporal.common.RetryOptions} from an {@code AutoRetry} BMap. Fields:
     * {@code maxRetries}, {@code retryDelay}, {@code retryBackoff}, {@code maxRetryDelay}.
     *
     * @param autoRetryMap the AutoRetry BMap passed as retryPolicy
     * @return configured RetryOptions
     */
    static io.temporal.common.RetryOptions buildPerCallRetryOptions(BMap<BString, Object> autoRetryMap) {
        io.temporal.common.RetryOptions.Builder builder = io.temporal.common.RetryOptions.newBuilder();

        // maxRetries → maximumAttempts (maxRetries=0 means 1 total attempt, no retries)
        Object maxRetriesVal = autoRetryMap.get(StringUtils.fromString(MAX_RETRIES_FIELD));
        long maxRetries = 3; // AutoRetry default
        if (maxRetriesVal instanceof Long longVal) {
            maxRetries = longVal;
        }
        builder.setMaximumAttempts(maximumAttemptsOf(maxRetries));

        // retryDelay → initialInterval (decimal seconds)
        Object retryDelayVal = autoRetryMap.get(StringUtils.fromString("retryDelay"));
        if (retryDelayVal instanceof io.ballerina.runtime.api.values.BDecimal bDecimal) {
            double delaySeconds = bDecimal.floatValue();
            if (delaySeconds > 0) {
                builder.setInitialInterval(java.time.Duration.ofMillis((long) (delaySeconds * 1000)));
            }
        }

        // retryBackoff → backoffCoefficient
        Object retryBackoffVal = autoRetryMap.get(StringUtils.fromString("retryBackoff"));
        if (retryBackoffVal instanceof io.ballerina.runtime.api.values.BDecimal bDecimal) {
            double backoff = bDecimal.floatValue();
            if (backoff >= 1.0) {
                builder.setBackoffCoefficient(backoff);
            }
        }

        // maxRetryDelay → maximumInterval (optional, decimal seconds)
        Object maxRetryDelayVal = autoRetryMap.get(StringUtils.fromString("maxRetryDelay"));
        if (maxRetryDelayVal instanceof io.ballerina.runtime.api.values.BDecimal bDecimal) {
            double maxDelaySeconds = bDecimal.floatValue();
            if (maxDelaySeconds > 0) {
                builder.setMaximumInterval(java.time.Duration.ofMillis((long) (maxDelaySeconds * 1000)));
            }
        }

        return builder.build();
    }

    // The engine reads 0 attempts as unlimited, so a negative count runs once: retries end and a review can follow.
    static int maximumAttemptsOf(long maxRetries) {
        return maxRetries >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(maxRetries, 0) + 1;
    }

    /**
     * Converts an activity {@code args} BMap to a Java map for Temporal serialization, replacing any {@link BObject}
     * value with the marker string {@code "connection:<name>"}.
     * <p>
     * The map type at the Ballerina level is {@code map<anydata|object {}>}: only client-object values are non-anydata
     * and they cannot cross the Temporal boundary. The compiler plugin has already validated at the call site that any
     * such value is a module-level {@code final} {@code client object} reference and that {@code registerConnection}
     * has been emitted for it during module init, so the registry lookup is expected to succeed.
     *
     * @param args the raw BMap passed to {@code callActivity}
     * @return a serializable Java map with connection refs replaced by markers
     * @throws IllegalArgumentException if a {@link BObject} value is not registered; this surfaces as a
     *                          workflow-side error in the catch block above.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> convertArgsMapWithConnectionMarkers(BMap<BString, Object> args) {
        Map<String, Object> result = new HashMap<>();
        for (BString key : args.getKeys()) {
            Object value = args.get(key);
            if (value instanceof BObject bObject) {
                String name = WorkflowWorkerNative.getConnectionName(bObject);
                if (name == null) {
                    throw new IllegalArgumentException("Activity argument '" + key.getValue() + "' is a client " +
                                                       "object that has not been registered as a module-level " +
                                                       "connection. Only module-level `final` `client object` " +
                                                       "variables may be passed to activities.");
                }
                result.put(key.getValue(), WorkflowWorkerNative.CONNECTION_MARKER_PREFIX + name);
            } else {
                result.put(key.getValue(), TypesUtil.convertBallerinaToJavaType(value));
            }
        }
        return result;
    }

    /**
     * Create a new context info object. This is called when creating a new workflow context.
     *
     * @param workflowId   the workflow ID
     * @param workflowType the workflow type name
     * @return a ContextInfo object
     */
    public static Object createContext(String workflowId, String workflowType) {
        return new ContextInfo(workflowId, workflowType);
    }

    // Marks executions started once sleep counts weeks and days and refuses months and years
    private static final String SLEEP_UNITS_CHANGE_ID = "sleep-units";
    private static final int SLEEP_ALL_UNITS = 1;

    /**
     * Durable sleep for a {@code workflow:Duration}.
     *
     * @param contextHandle Context handle
     * @param duration      the duration record
     * @param stepId        the step's identity, recorded as the timer's summary, or nil
     * @return null on success, error on failure
     */
    public static Object sleep(Object contextHandle, BMap<BString, Object> duration, Object stepId) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            // Executions whose history predates the change keep the timer they recorded: weeks and
            // days ignored, months and years too. Newer executions get every unit.
            boolean allUnits = Workflow.getVersion(SLEEP_UNITS_CHANGE_ID, Workflow.DEFAULT_VERSION,
                    SLEEP_ALL_UNITS) != Workflow.DEFAULT_VERSION;
            long millis = allUnits ? WaitUtils.durationToMillis(duration, "A sleep")
                    : WaitUtils.legacySleepDurationToMillis(duration);
            String stepIdValue = stepId instanceof BString bStepId ? bStepId.getValue() : null;
            if (stepIdValue == null) {
                Workflow.sleep(Duration.ofMillis(millis));
                return null;
            }
            // A timer's id is replay-validated and the SDK assigns it, so the step id travels as the
            // timer's summary instead — user metadata, which replay does not compare. `Workflow.sleep`
            // has no options overload, hence newTimer.
            io.temporal.workflow.TimerOptions options = io.temporal.workflow.TimerOptions.newBuilder()
                    .setSummary(stepIdValue).build();
            Workflow.newTimer(Duration.ofMillis(millis), options).get();
            return null;
        } catch (IllegalArgumentException e) {
            return ErrorCreator.createError(StringUtils.fromString(e.getMessage()));
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString("Workflow sleep failed: " + e.getMessage()));
        }
    }

    /**
     * Returns the current workflow time as epoch milliseconds.
     * <p>
     * The workflow engine records the timestamp at each workflow task and provides it via
     * {@code Workflow.currentTimeMillis()}. This value is replayed identically, making it safe to use inside workflow
     * functions.
     *
     * @param contextHandle Context handle
     * @return epoch milliseconds as a long
     */
    public static long currentTimeMillis(Object contextHandle) {
        return Workflow.currentTimeMillis();
    }

    /**
     * Check if the workflow is currently replaying history.
     *
     * @param contextHandle Context handle
     * @return true if replaying, false otherwise
     */
    public static boolean isReplaying(Object contextHandle) {
        return Workflow.isReplaying();
    }

    /**
     * Get the workflow ID.
     *
     * @param contextHandle Context handle
     * @return the workflow ID as BString
     */
    public static Object getWorkflowId(Object contextHandle) {
        try {
            if (contextHandle instanceof ContextInfo) {
                return StringUtils.fromString(((ContextInfo) contextHandle).workflowId());
            }
            io.temporal.workflow.WorkflowInfo info = Workflow.getInfo();
            return StringUtils.fromString(info.getWorkflowId());
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString("Failed to get workflow ID: " + e.getMessage()));
        }
    }

    /**
     * Get the workflow type.
     *
     * @param contextHandle Context handle
     * @return the workflow type as BString
     */
    public static Object getWorkflowType(Object contextHandle) {
        try {
            if (contextHandle instanceof ContextInfo) {
                return StringUtils.fromString(((ContextInfo) contextHandle).workflowType());
            }
            io.temporal.workflow.WorkflowInfo info = Workflow.getInfo();
            return StringUtils.fromString(info.getWorkflowType());
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString("Failed to get workflow type: " + e.getMessage()));
        }
    }

    /**
     * Starts a built-in human task child workflow and blocks until a human completes it (via a {@code "taskCompletion"}
     * signal) or an optional timeout elapses.
     *
     * <p>The child workflow type equals {@code taskName}, which must have been registered
     * in the {@code HUMANTASK_REGISTRY} via {@code WorkflowWorkerNative.registerHumanTask} before the worker started.
     * {@code awaitHumanTask} also performs a lazy in-workflow registration so that ad-hoc calls work without
     * compile-time plugin support.
     *
     * <p>On success the {@code result} field of the signal payload is coerced to the
     * caller's {@code typedesc T} and returned.
     *
     * <p>When {@code timeout} is absent (nil) the workflow waits indefinitely.
     * When a timeout is set and fires, a {@code HumanTaskTimeoutError} distinct error is returned.
     *
     * @param self         the Context BObject (unused; present for Ballerina calling convention)
     * @param taskNameBStr identifies the task type; used as the Temporal workflow type
     * @param typedesc     the expected result type descriptor (for dependent-typing and coercion)
     * @param stepId       the compiler-injected call-site identity, or nil — workflow
     *                     mechanics, so a parameter rather than an options field
     * @param taskInput    what the decider is shown, checked against the declared taskInputType
     * @param definition   the {@code HumanTaskDefinition} record
     * @return the coerced result value, a task-input-shape error, or a
     *         {@code HumanTaskTimeoutError} BError
     */
    public static Object awaitHumanTask(BObject self, BString taskNameBStr, BMap<BString, Object> taskInput,
                                        BTypedesc typedesc, Object stepId, BMap<BString, Object> definition) {
        // Checked before the task exists, so a mis-shaped form never reaches anyone.
        BError inputError = validateTaskInputShape(taskInput, definition, taskNameBStr.getValue());
        if (inputError != null) {
            return inputError;
        }
        return awaitHumanTaskExploded(self, taskNameBStr,
                definition.get(StringUtils.fromString(TaskKeys.USER_ROLES)),
                definition.get(StringUtils.fromString(TaskKeys.USERS)),
                definition.get(StringUtils.fromString(TaskKeys.EXCLUDED_USERS)),
                definition.get(StringUtils.fromString(TaskKeys.EXCLUDED_ROLES)),
                definition.get(StringUtils.fromString(TaskKeys.ADMINISTRATOR_ROLES)),
                definition.get(StringUtils.fromString(TaskKeys.ADMINISTRATOR_USERS)),
                taskInput,
                definition.get(StringUtils.fromString(TaskKeys.TITLE)),
                definition.get(StringUtils.fromString(TaskKeys.DESCRIPTION)),
                definition.get(StringUtils.fromString(TIMEOUT_FIELD)),
                typedesc,
                stepId);
    }

    /**
     * Checks a task input against the {@code taskInputType} its definition declares. Shared by
     * the workflow path, where the input is an argument, and the agent path, where a model
     * supplies it.
     *
     * @param taskInput  the input supplied
     * @param definition the {@code HumanTaskDefinition} declaring {@code taskInputType}
     * @param taskName   the task's name, for the message
     * @return an error describing the mismatch, or null when the shape holds
     */
    static BError validateTaskInputShape(BMap<BString, Object> taskInput, BMap<BString, Object> definition,
                                         String taskName) {
        Object declared = definition == null ? null : definition.get(StringUtils.fromString("taskInputType"));
        return validateTaskInputShape(taskInput, declared, taskName);
    }

    /**
     * The typedesc form of {@link #validateTaskInputShape(BMap, BMap, String)}: the agent path
     * carries the declared type on its own registration rather than in a definition record.
     *
     * @param taskInput the input supplied
     * @param declared  the declared input typedesc, or anything else for "no declaration"
     * @param taskName  the task's name, for the message
     * @return an error describing the mismatch, or null when the shape holds
     */
    static BError validateTaskInputShape(BMap<BString, Object> taskInput, Object declared, String taskName) {
        if (!(declared instanceof BTypedesc inputType) || taskInput == null) {
            return null;
        }
        Object converted = TypesUtil.validateAndConvert(taskInput, inputType.getDescribingType());
        if (converted instanceof BError mismatch) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "The input for human task '" + taskName + "' does not match its declared taskInputType ("
                            + inputType.getDescribingType() + "): " + TypesUtil.errorDetail(mismatch)));
        }
        return null;
    }

    /**
     * The exploded form of {@link #awaitHumanTask}: one argument per option. The Ballerina
     * surface passes the options record; the agent path ({@code AgentContextNative}) still
     * calls this directly with the values its own declaration carries.
     */
    @SuppressWarnings("unchecked")
    public static Object awaitHumanTaskExploded(BObject self, BString taskNameBStr, Object userRolesObj,
                                        Object usersObj, Object excludedUsersObj, Object excludedRolesObj,
                                        Object administratorRolesObj, Object administratorUsersObj,
                                        BMap<BString, Object> taskInputObj, Object titleObj, Object descriptionObj,
                                        Object timeoutObj, BTypedesc typedesc, Object stepId) {
        // Named outside the try so a failure can report which task it belongs to.
        String taskName = taskNameBStr.getValue();
        String taskWorkflowId = "unknown";
        try {
            WorkflowWorkerNative.awaitWhileSuspended();

            // taskName must be non-blank and must not contain '.' (qualifier separator) or '|' (timeout msg separator)
            if (taskName.isBlank()) {
                throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                        "HumanTask taskName must not be blank", "HUMANTASK_CONFIG_ERROR");
            }
            if (taskName.contains(".") || taskName.contains("|")) {
                throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
                        "HumanTask taskName '" + taskName + "' must not contain '.' or '|'", "HUMANTASK_CONFIG_ERROR");
            }

            List<String> userRoles = List.of(rolesOf(userRolesObj));
            List<String> users = List.of(rolesOf(usersObj));
            if (userRoles.isEmpty() && users.isEmpty()) {
                return buildTaskFailedError("Human task '" + taskName + "' must name 'userRoles' or 'users'");
            }

            // title defaults to taskName when absent/null
            String title = (titleObj instanceof BString bs) ? bs.getValue() : taskName;

            // description
            String description = (descriptionObj instanceof BString bs) ? bs.getValue() : "";

            // task input (always a BMap: the Ballerina surface makes the argument required)
            Object taskInput = taskInputObj;

            // timeout: nil (BNull/null) means wait indefinitely
            Long timeoutMillis = null;
            if (timeoutObj instanceof BMap) {
                timeoutMillis = computeTimeoutMillis((BMap<BString, Object>) timeoutObj);
            }

            // --- Build child workflow identity ---------------------------------------
            String parentWorkflowId = Workflow.getInfo().getWorkflowId();
            // Strip the "workflow-" prefix from the current type to get the user-facing name.
            String rawWorkflowType = Workflow.getInfo().getWorkflowType();
            String workflowDefinitionName = rawWorkflowType.startsWith(WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX) ?
                                            rawWorkflowType.substring(
                                                    WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX.length()) :
                                            rawWorkflowType;
            // Display name stored in memo (user-facing, e.g. "procurementApproval.approveRequest")
            String qualifiedTaskName = workflowDefinitionName + "." + taskName;
            // Temporal WorkflowType: prefixed so internal tasks are separate from user workflows
            String humanTaskTypeName = WorkflowWorkerNative.HUMANTASK_TYPE_PREFIX + qualifiedTaskName;

            // --- Ensure the human task workflow type is registered ------------------
            // Lazy registration covers ad-hoc / test usage without compiler-plugin support.
            if (!WorkflowWorkerNative.getHumanTaskRegistry().contains(humanTaskTypeName)) {
                WorkflowWorkerNative.registerHumanTask(StringUtils.fromString(humanTaskTypeName));
            }
            // Remember the expected result type so completeHumanTask can validate the completion payload before
            // the task is completed (ballerina-library#8866).
            WorkflowWorkerNative.registerHumanTaskResultType(humanTaskTypeName, typedesc.getDescribingType());

            // A bare UUID (deterministic across replays): the kind travels in the memo and the
            // task in the type name, so the id carries no classification of its own. Gated per
            // execution — a run parked on a task whose history recorded a prefixed id must keep
            // issuing it, or it fails replay validation.
            taskWorkflowId = InstanceIdNaming.childInstanceId("humantask-", Workflow.randomUUID().toString());

            TaskRecord task = TaskRecord.builder(TaskRecord.HUMAN_TASK)
                    .taskId(taskWorkflowId).taskName(qualifiedTaskName)
                    .parentWorkflowId(parentWorkflowId).rootWorkflowId(rootWorkflowId())
                    .parentWorkflowType(workflowDefinitionName)
                    .stepId(stepId instanceof BString site ? site.getValue() : null)
                    .title(title).description(description).userRoles(userRoles).users(users)
                    .excludedUsers(List.of(rolesOf(excludedUsersObj)))
                    .excludedRoles(List.of(rolesOf(excludedRolesObj)))
                    .administratorRoles(List.of(rolesOf(administratorRolesObj)))
                    .administratorUsers(List.of(rolesOf(administratorUsersObj)))
                    .taskInput(TypesUtil.convertBallerinaToJavaType(taskInput))
                    .formSchema(TypesUtil.toJsonSchema(typedesc.getDescribingType()))
                    .timeoutMillis(timeoutMillis)
                    .createdAt(Instant.ofEpochMilli(Workflow.currentTimeMillis()).toString())
                    .build();
            Map<String, Object> inputs = task.toInputs();

            // --- Start child workflow and block until completion --------------------
            // REQUEST_CANCEL (not TERMINATE) so a task retired by its parent closing ends as
            // CANCELED — distinguishable from an admin terminating the task (ballerina-library#8892).
            ChildWorkflowOptions.Builder childOptionsBuilder = ChildWorkflowOptions
                    .newBuilder()
                    .setWorkflowId(taskWorkflowId)
                    .setParentClosePolicy(
                            ParentClosePolicy.PARENT_CLOSE_POLICY_REQUEST_CANCEL)
                    .setMemo(task.toMemo());
            if (WorkflowWorkerNative.isKindSearchAttributeReady()) {
                childOptionsBuilder.setTypedSearchAttributes(io.temporal.common.SearchAttributes.newBuilder()
                        .set(WorkflowWorkerNative.WORKFLOW_KIND_KEY, "HUMAN_TASK").build());
            }
            ChildWorkflowOptions childOptions = childOptionsBuilder.build();

            ChildWorkflowStub childStub = Workflow.newUntypedChildWorkflowStub(humanTaskTypeName, childOptions);

            Object rawResult = childStub.execute(Object.class, inputs);
            recordHumanTaskCompletion(taskWorkflowId, qualifiedTaskName, rawResult);

            // --- Extract the "result" field from the signal payload -----------------
            // Signal payload shape: { completedBy: {...}, result: <json> }
            Object formResult = extractResultField(rawResult);

            // Coerce to the caller's typedesc T. Use validateAndConvert (not cloneWithType) so a nil result
            // against a non-nilable T yields a proper error instead of a nil that panics with a TypeCastError
            // at the Java→Ballerina boundary (ballerina-library#8866).
            Object ballerinaResult = TypesUtil.convertJavaToBallerinaType(formResult);
            Type targetType = typedesc.getDescribingType();
            Object converted = TypesUtil.validateAndConvert(ballerinaResult, targetType);
            if (converted instanceof BError conversionError) {
                // A submitted value that does not match T is a task failure, and must be
                // returned as one of the declared error types rather than as a bare error.
                return buildTaskFailedError("Human task '" + taskName + "' returned a value that is not a valid '"
                        + targetType + "': " + conversionError.getMessage());
            }
            return converted;

        } catch (ChildWorkflowFailure e) {
            Throwable cause = e.getCause();
            if (cause instanceof ApplicationFailure af && WorkflowWorkerNative.HUMANTASK_TIMEOUT_FAILURE_TYPE.equals(
                    af.getType())) {
                return buildTimeoutError(af.getOriginalMessage());
            }
            // Rejection via the management `fail` operation — the task workflow failed with the
            // rejection reason as the failure message (ballerina-library#8892).
            if (cause instanceof ApplicationFailure af
                    && WorkflowWorkerNative.HUMANTASK_REJECTED_FAILURE_TYPE.equals(af.getType())) {
                return buildRejectedError(taskName, taskWorkflowId, af);
            }
            // Some other child workflow failure — the task was terminated, or its result did
            // not match the caller's type.
            String msg = cause != null ? cause.getMessage() : e.getMessage();
            return buildTaskFailedError("Human task failed: " + msg);

        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return buildTaskFailedError("awaitHumanTask failed: " + e.getMessage());
        }
    }

    // -----------------------------------------------------------------------
    // awaitHumanTask
    // -----------------------------------------------------------------------

    /**
     * Converts a {@code time:Duration} BMap to total milliseconds as a {@code long}. Returns {@code null} to indicate
     * "no timeout" when the duration map is absent.
     */
    @SuppressWarnings("unchecked")
    static Long computeTimeoutMillis(BMap<BString, Object> duration) {
        if (duration == null) {
            return null; // no timeout — wait indefinitely
        }
        long years = getLongField(duration, "years");
        long months = getLongField(duration, "months");
        if (years != 0 || months != 0) {
            throw new IllegalArgumentException("HumanTask timeout does not support months or years");
        }
        long days = getLongField(duration, "days");
        long hours = getLongField(duration, "hours");
        long minutes = getLongField(duration, "minutes");
        double seconds = getDoubleField(duration, "seconds");
        long milliSeconds = getLongField(duration, "milliSeconds");
        long millis = Math.addExact(Math.addExact(days * 86_400_000L, hours * 3_600_000L),
                                    Math.addExact(minutes * 60_000L, Math.round(seconds * 1000) + milliSeconds));
        if (millis < 0) {
            throw new IllegalArgumentException("HumanTask timeout must be non-negative");
        }
        return millis;
    }

    private static long getLongField(BMap<BString, Object> map, String key) {
        Object val = map.get(StringUtils.fromString(key));
        if (val instanceof Long l) {
            return l;
        }
        if (val instanceof io.ballerina.runtime.api.values.BDecimal bd) {
            return bd.value().longValue();
        }
        if (val instanceof Number n) {
            return n.longValue();
        }
        return 0L;
    }

    private static double getDoubleField(BMap<BString, Object> map, String key) {
        Object val = map.get(StringUtils.fromString(key));
        if (val instanceof Double d) {
            return d;
        }
        if (val instanceof io.ballerina.runtime.api.values.BDecimal bd) {
            return bd.value().doubleValue();
        }
        if (val instanceof Number n) {
            return n.doubleValue();
        }
        return 0.0;
    }

    /**
     * Extracts the {@code result} field from the signal completion payload. Uses {@code containsKey} so that an
     * explicit {@code null} result (tasks completed with no input value) is returned as {@code null} rather than
     * falling back to the whole payload map. If the payload is not a Map or has no "result" key, the raw value is
     * returned as-is.
     */
    // Who acted on each task this execution created, keyed by qualified task name; "" holds the latest.
    // Rebuilt on replay from the child results, so reads are deterministic.
    private static final WorkflowLocal<Map<String, Map<String, Object>>> HUMAN_TASK_COMPLETIONS =
            WorkflowLocal.withCachedInitial(HashMap::new);
    private static final WorkflowLocal<Map<String, Map<String, Object>>> REVIEW_DECISIONS =
            WorkflowLocal.withCachedInitial(HashMap::new);
    private static final String LATEST = "";

    private static void recordHumanTaskCompletion(String taskId, String taskName, Object rawResult) {
        Map<String, Object> completion = new HashMap<>();
        completion.put(TaskKeys.TASK_ID, taskId);
        completion.put(TaskKeys.TASK_NAME, taskName);
        if (rawResult instanceof Map<?, ?> envelope) {
            completion.put(TaskKeys.COMPLETED_BY, envelope.get(TaskKeys.COMPLETED_BY));
            completion.put(TaskKeys.COMPLETED_AS, envelope.get(TaskKeys.COMPLETED_AS));
            completion.put(TaskKeys.COMPLETED_AT, envelope.get(TaskKeys.COMPLETED_AT));
            completion.put(TaskKeys.IDENTITY_SOURCE, envelope.get(TaskKeys.IDENTITY_SOURCE));
        }
        remember(HUMAN_TASK_COMPLETIONS.get(), taskName, completion);
    }

    // Filed under the qualified name, the bare name a workflow wrote, and as the latest.
    private static void remember(Map<String, Map<String, Object>> store, String qualifiedName,
                                 Map<String, Object> record) {
        store.put(qualifiedName, record);
        store.put(qualifiedName.substring(qualifiedName.lastIndexOf('.') + 1), record);
        store.put(LATEST, record);
    }

    private static void recordReviewDecision(String taskId, String taskName, Map<String, Object> decision) {
        Map<String, Object> record = new HashMap<>();
        record.put(TaskKeys.TASK_ID, taskId);
        record.put(TaskKeys.TASK_NAME, taskName);
        record.put(TaskKeys.ACTION, decision.get(TaskKeys.ACTION));
        record.put(TaskKeys.FEEDBACK, decision.get(TaskKeys.FEEDBACK));
        record.put(TaskKeys.DECIDED_BY, decision.get(TaskKeys.DECIDED_BY));
        record.put(TaskKeys.COMPLETED_AS, decision.get(TaskKeys.COMPLETED_AS));
        record.put(TaskKeys.DECIDED_AT, decision.get(TaskKeys.DECIDED_AT));
        remember(REVIEW_DECISIONS.get(), taskName, record);
    }

    // The most recent completion of the named task, or of any task when the name is null; null when none.
    public static Map<String, Object> lastHumanTaskCompletion(String taskName) {
        return HUMAN_TASK_COMPLETIONS.get().get(taskName == null ? LATEST : taskName);
    }

    public static Map<String, Object> lastReviewDecision(String taskName) {
        return REVIEW_DECISIONS.get().get(taskName == null ? LATEST : taskName);
    }

    // Context.lastHumanTaskCompletion(): the stored envelope as a HumanTaskCompletion record, or nil.
    public static Object lastHumanTaskCompletionRecord(Object contextHandle, Object taskName) {
        Map<String, Object> completion = lastHumanTaskCompletion(taskName instanceof BString n ? n.getValue() : null);
        if (completion == null) {
            return null;
        }
        BMap<BString, Object> record = io.ballerina.runtime.api.creators.ValueCreator.createRecordValue(
                ModuleUtils.getModule(), "HumanTaskCompletion");
        putText(record, TaskKeys.TASK_ID, completion.get(TaskKeys.TASK_ID));
        putText(record, TaskKeys.TASK_NAME, completion.get(TaskKeys.TASK_NAME));
        putText(record, TaskKeys.COMPLETED_BY, completion.get(TaskKeys.COMPLETED_BY));
        putText(record, TaskKeys.COMPLETED_AS,
                completedAsOf(completion));
        putText(record, TaskKeys.COMPLETED_AT, completion.get(TaskKeys.COMPLETED_AT));
        putText(record, TaskKeys.IDENTITY_SOURCE, completion.get(TaskKeys.IDENTITY_SOURCE));
        return record;
    }

    // Context.lastReviewDecision(): the stored decision as a ReviewDecisionRecord, or nil.
    public static Object lastReviewDecisionRecord(Object contextHandle, Object taskName) {
        Map<String, Object> decision = lastReviewDecision(taskName instanceof BString n ? n.getValue() : null);
        if (decision == null) {
            return null;
        }
        BMap<BString, Object> record = io.ballerina.runtime.api.creators.ValueCreator.createRecordValue(
                ModuleUtils.getModule(), "ReviewDecisionRecord");
        putText(record, TaskKeys.TASK_ID, decision.get(TaskKeys.TASK_ID));
        putText(record, TaskKeys.TASK_NAME, decision.get(TaskKeys.TASK_NAME));
        putText(record, TaskKeys.ACTION, decision.getOrDefault(TaskKeys.ACTION, TaskKeys.ACTION_REJECT));
        putText(record, TaskKeys.FEEDBACK, decision.get(TaskKeys.FEEDBACK));
        putText(record, TaskKeys.DECIDED_BY, decision.get(TaskKeys.DECIDED_BY));
        putText(record, TaskKeys.COMPLETED_AS,
                completedAsOf(decision));
        putText(record, TaskKeys.DECIDED_AT, decision.get(TaskKeys.DECIDED_AT));
        return record;
    }

    private static String completedAsOf(Map<String, Object> entry) {
        Object value = entry.get(TaskKeys.COMPLETED_AS);
        return value == null ? TaskKeys.COMPLETED_AS_AUDIENCE : String.valueOf(value);
    }

    private static void putText(BMap<BString, Object> record, String key, Object value) {
        record.put(StringUtils.fromString(key), value == null ? null : StringUtils.fromString(String.valueOf(value)));
    }

    @SuppressWarnings("unchecked")
    private static Object extractResultField(Object rawResult) {
        if (rawResult instanceof Map<?, ?> rawMap) {
            Map<String, Object> map = (Map<String, Object>) rawMap;
            if (map.containsKey("result")) {
                return map.get("result"); // may be null — valid for tasks with no input
            }
        }
        return rawResult;
    }

    /**
     * Builds a Ballerina {@code HumanTaskTimeoutError} from the pipe-delimited message encoded by
     * {@code executeBuiltinHumanTask}. Format: {@code taskName|taskWorkflowId|timedOutAfter|timedOutAt}
     */
    private static BError buildTimeoutError(String msg) {
        String[] parts = msg == null ? new String[0] : msg.split("\\|", -1);
        String taskName = parts.length > 0 ? parts[0] : "unknown";
        String taskWorkflowId = parts.length > 1 ? parts[1] : "unknown";
        String timedOutAfter = parts.length > 2 ? parts[2] : "unknown";
        String timedOutAt = parts.length > 3 ? parts[3] : "unknown";

        BMap<BString, Object> detail = io.ballerina.runtime.api.creators.ValueCreator.createMapValue();
        detail.put(StringUtils.fromString(TaskKeys.TASK_NAME), StringUtils.fromString(taskName));
        detail.put(StringUtils.fromString("taskWorkflowId"), StringUtils.fromString(taskWorkflowId));
        detail.put(StringUtils.fromString(TaskKeys.TIMED_OUT_AFTER), StringUtils.fromString(timedOutAfter));
        detail.put(StringUtils.fromString(TaskKeys.TIMED_OUT_AT), StringUtils.fromString(timedOutAt));

        try {
            return ErrorCreator.createError(ModuleUtils.getModule(), "HumanTaskTimeoutError", StringUtils.fromString(
                    "Human task '" + taskName + "' timed out after " + timedOutAfter), null, detail);
        } catch (Exception e) {
            // Fallback if the module type hasn't been initialised yet (e.g. in unit tests)
            return ErrorCreator.createError(StringUtils.fromString(
                    "HumanTaskTimeoutError: Human task '" + taskName + "' timed out after " + timedOutAfter), detail);
        }
    }

    /**
     * Builds a Ballerina {@code HumanTaskRejectedError} from the failure the rejected task
     * workflow raised. The reason is the failure message; the structured details and the
     * rejecting user travel as failure details, so both reach the awaiting workflow as data.
     */
    @SuppressWarnings("unchecked")
    private static BError buildRejectedError(String taskName, String taskWorkflowId, ApplicationFailure af) {
        String reason = af.getOriginalMessage();
        Object details = null;
        Object rejectedBy = null;
        try {
            // Details are absent for a rejection recorded before they were carried; a task
            // rejected by an older runtime still yields the reason.
            if (af.getDetails() != null && af.getDetails().getSize() > 0) {
                Map<String, Object> rejection = af.getDetails().get(0, Map.class);
                if (rejection != null) {
                    details = rejection.get("details");
                    rejectedBy = rejection.get("rejectedBy");
                }
            }
        } catch (Exception e) {
            // Undecodable details must not mask the rejection itself.
        }

        BMap<BString, Object> detail = io.ballerina.runtime.api.creators.ValueCreator.createMapValue();
        detail.put(StringUtils.fromString(TaskKeys.TASK_NAME), StringUtils.fromString(taskName));
        detail.put(StringUtils.fromString("taskWorkflowId"), StringUtils.fromString(taskWorkflowId));
        detail.put(StringUtils.fromString("reason"), StringUtils.fromString(reason == null ? "" : reason));
        detail.put(StringUtils.fromString("details"),
                details == null ? null : TypesUtil.convertJavaToBallerinaType(details));
        detail.put(StringUtils.fromString("rejectedBy"),
                rejectedBy instanceof String by ? StringUtils.fromString(by) : null);

        String message = "Human task rejected: " + reason;
        try {
            return ErrorCreator.createError(ModuleUtils.getModule(), "HumanTaskRejectedError",
                    StringUtils.fromString(message), null, detail);
        } catch (Exception e) {
            // Fallback if the module type hasn't been initialised yet (e.g. in unit tests)
            return ErrorCreator.createError(StringUtils.fromString(message), detail);
        }
    }

    /**
     * Builds a Ballerina {@code HumanTaskFailedError}. Every failure path of
     * {@code awaitHumanTask} must return one of the error types its signature declares —
     * an untyped error would panic with a {@code TypeCastError} at the Java→Ballerina
     * boundary instead of reaching the workflow.
     */
    private static BError buildTaskFailedError(String message) {
        try {
            return ErrorCreator.createError(ModuleUtils.getModule(), "HumanTaskFailedError",
                    StringUtils.fromString(message), null, null);
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(message));
        }
    }

    // -----------------------------------------------------------------------------------------
    // Child workflow composition (ctx->runChildWorkflow / getChildWorkflowResult /
    // waitForChildWorkflow / callWorkflow / sendDataToChildWorkflow)
    // -----------------------------------------------------------------------------------------


    /**
     * Child workflow handles started by the current workflow execution, keyed by the child workflow ID returned
     * from {@code runChildWorkflow}. {@link WorkflowLocal} scopes the map to the workflow execution — during
     * replay {@code runChildWorkflow} re-executes deterministically (same {@code Workflow.randomUUID()} ids) and
     * repopulates the map, so result reads always find the stub/promise pair belonging to this run.
     */
    private static final WorkflowLocal<Map<String, ChildWorkflowHandle>> CHILD_HANDLES =
            WorkflowLocal.withCachedInitial(HashMap::new);

    /**
     * A started child workflow.
     *
     * @param stub   the untyped child workflow stub
     * @param result the promise of the child's result
     * @param workflowType the child's registered type, so an agent reads only its own children
     */
    private record ChildWorkflowHandle(ChildWorkflowStub stub, Promise<Object> result, String workflowType) { }

    /**
     * Starts a child workflow and returns its instance ID without waiting for the result. The child is a true
     * Temporal child workflow (REQUEST_CANCEL parent-close policy), so in-flight children are cancelled when the
     * parent closes. The handle is retained so {@code getChildWorkflowResult}/{@code waitForChildWorkflow} can
     * await the result promise and correlate by the returned ID.
     *
     * @param self          the Context BObject (self reference from Ballerina)
     * @param childWorkflow the child workflow function (annotated with @Workflow; validated by the compiler plugin)
     * @param input         the optional input for the child (nil or any anydata value)
     * @return the child workflow instance ID as a Ballerina string, or a BError if the child could not start
     */
    public static Object runChildWorkflow(BObject self, BFunctionPointer childWorkflow, Object input,
                                          Object stepId) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            String functionName = childWorkflow.getType().getName();
            String childId = InstanceIdNaming.childInstanceId("childwf-", functionName + "-" + Workflow.randomUUID());
            ChildWorkflowStub stub = newChildStub(functionName, childId,
                    stepId instanceof BString bStepId ? bStepId.getValue() : null);
            Object javaInput = input == null ? null : TypesUtil.convertBallerinaToJavaType(input);
            Promise<Object> result = stub.executeAsync(Object.class, javaInput);
            // Block (durably) until the child has actually started, so a start failure (e.g. an
            // unregistered workflow type or a duplicate workflow ID) surfaces here, not at the read.
            stub.getExecution().get();
            CHILD_HANDLES.get().put(childId, new ChildWorkflowHandle(stub, result,
                    WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX + functionName));
            return StringUtils.fromString(childId);
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (CanceledFailure e) {
            throw e;
        } catch (ChildWorkflowFailure e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to start child workflow: " + childFailureMessage(e)));
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to start child workflow: " + e.getMessage()));
        }
    }

    /**
     * Returns the result of a child workflow started with {@code runChildWorkflow} if it has already completed,
     * without waiting. While the child is still running a {@code workflow:WorkflowBusyError} is returned.
     * <p>
     * {@link Promise#isCompleted()} is a non-blocking peek and is deterministic: at any given point in workflow
     * code the event-loop state (and therefore the promise state) is identical between the original execution and
     * replay, because history events are processed in the same workflow-task batches.
     *
     * @param self            the Context BObject (self reference from Ballerina)
     * @param childWorkflowId the child workflow instance ID returned by {@code runChildWorkflow}
     * @param typedesc        the expected result type descriptor for dependent typing
     * @return the typed result, a WorkflowBusyError while running, or a BError if the child failed
     */
    public static Object getChildWorkflowResult(BObject self, BString childWorkflowId, BTypedesc typedesc) {
        try {
            ChildWorkflowHandle handle = CHILD_HANDLES.get().get(childWorkflowId.getValue());
            if (handle == null) {
                return unknownChildWorkflowError(childWorkflowId.getValue());
            }
            if (!handle.result().isCompleted()) {
                return InstanceReads.inProgress(childWorkflowId.getValue());
            }
            return readChildResult(childWorkflowId.getValue(), handle, typedesc);
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to read child workflow result: " + e.getMessage()));
        }
    }

    /**
     * Durably waits until a child workflow started with {@code runChildWorkflow} completes and returns its
     * result. The wait suspends the workflow (no thread held) and is crash-resumable: on replay the result is
     * served from history.
     *
     * @param self            the Context BObject (self reference from Ballerina)
     * @param childWorkflowId the child workflow instance ID returned by {@code runChildWorkflow}
     * @param typedesc        the expected result type descriptor for dependent typing
     * @return the typed result, or a BError if the child failed
     */
    public static Object waitForChildWorkflow(BObject self, BString childWorkflowId, BTypedesc typedesc) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            ChildWorkflowHandle handle = CHILD_HANDLES.get().get(childWorkflowId.getValue());
            if (handle == null) {
                return unknownChildWorkflowError(childWorkflowId.getValue());
            }
            return readChildResult(childWorkflowId.getValue(), handle, typedesc);
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to read child workflow result: " + e.getMessage()));
        }
    }

    /**
     * Starts a child workflow and durably waits for its result — {@code runChildWorkflow} followed by
     * {@code waitForChildWorkflow} fused into one call.
     *
     * @param self          the Context BObject (self reference from Ballerina)
     * @param childWorkflow the child workflow function (annotated with @Workflow; validated by the compiler plugin)
     * @param input         the optional input for the child (nil or any anydata value)
     * @param typedesc      the expected result type descriptor for dependent typing
     * @return the typed result, or a BError if the child failed
     */
    public static Object callWorkflow(BObject self, BFunctionPointer childWorkflow, Object input,
                                      BTypedesc typedesc, Object stepId) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            String functionName = childWorkflow.getType().getName();
            String childId = InstanceIdNaming.childInstanceId("childwf-", functionName + "-" + Workflow.randomUUID());
            ChildWorkflowStub stub = newChildStub(functionName, childId,
                    stepId instanceof BString bStepId ? bStepId.getValue() : null);
            Object javaInput = input == null ? null : TypesUtil.convertBallerinaToJavaType(input);
            Object raw = stub.execute(Object.class, javaInput);
            // validateAndConvert (not cloneWithType) so a nil result against a non-nilable T
            // yields a proper conversion error instead of panicking at the Java-Ballerina boundary.
            Object ballerinaResult = TypesUtil.convertJavaToBallerinaType(raw);
            return TypesUtil.validateAndConvert(ballerinaResult, typedesc.getDescribingType());
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (CanceledFailure e) {
            throw e;
        } catch (ChildWorkflowFailure e) {
            return ErrorCreator.createError(StringUtils.fromString(childFailureMessage(e)));
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Child workflow execution failed: " + e.getMessage()));
        }
    }

    /**
     * Sends data to a running workflow instance's events record from inside a workflow. Implemented with an
     * external workflow stub (a {@code signalExternalWorkflow} command), which is deterministic and works for any
     * workflow instance ID — typically a child started with {@code runChildWorkflow}, but not necessarily.
     *
     * @param self            the Context BObject (self reference from Ballerina)
     * @param childWorkflowId the target workflow instance ID
     * @param dataName        the events-record field name (used as the signal name)
     * @param data            the payload (any anydata value)
     * @return null on success, or a BError (e.g. when the target workflow does not exist)
     */
    public static Object sendDataToChildWorkflow(BObject self, BString childWorkflowId, BString dataName,
                                                 Object data) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            Object javaData = TypesUtil.convertBallerinaToJavaType(data);
            ExternalWorkflowStub stub = Workflow.newUntypedExternalWorkflowStub(childWorkflowId.getValue());
            stub.signal(dataName.getValue(), javaData);
            return null;
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (CanceledFailure e) {
            throw e;
        } catch (SignalExternalWorkflowException e) {
            // The target does not exist or is already closed — an application-level error the
            // caller can handle, not a workflow-task failure.
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to send data to workflow '" + childWorkflowId.getValue() + "': "
                            + (e.getCause() != null ? e.getCause().getMessage() : e.getMessage())));
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to send data to workflow '" + childWorkflowId.getValue() + "': " + e.getMessage()));
        }
    }

    // -----------------------------------------------------------------------------------------
    // Durable agent (object model) child support — used by DurableAgentNative when
    // DurableAgent.run / result reads execute inside a workflow.
    // -----------------------------------------------------------------------------------------


    /**
     * Starts a workflow as a detached child of the current execution: an agent's workflow peer. The child
     * keeps running when this execution closes (ABANDON parent-close policy), so the parent keeps no handle
     * and never reads its result. The start is still awaited, so a start failure surfaces at the call.
     *
     * @param functionName the workflow function name (its registered type without the prefix)
     * @param input        the child's input, already converted to Java types (nullable)
     * @return the child instance ID as a Ballerina string, or a BError if the child could not start
     */
    public static Object startDetachedChildWorkflow(String functionName, Object input) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            String childId = InstanceIdNaming.childInstanceId("childwf-", functionName + "-" + Workflow.randomUUID());
            ChildWorkflowStub stub = newChildStub(functionName, childId, null,
                    ParentClosePolicy.PARENT_CLOSE_POLICY_ABANDON);
            stub.executeAsync(Object.class, input);
            stub.getExecution().get();
            return StringUtils.fromString(childId);
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (CanceledFailure e) {
            throw e;
        } catch (ChildWorkflowFailure e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to start workflow '" + functionName + "': " + childFailureMessage(e)));
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to start workflow '" + functionName + "': " + e.getMessage()));
        }
    }

    /**
     * Starts a durable agent instance as a true Temporal child workflow of the current workflow.
     * The agent's workflow type is {@code workflow-<agentName>} and the handle is retained so
     * {@code getResult}/{@code waitForResult} can await the child's result promise by the
     * returned instance ID.
     *
     * @param agentName the agent name (module-level variable name)
     * @param runInput  the runner input map ({agentName, query, input})
     * @return the child instance ID as a Ballerina string, or a BError
     */
    public static Object startDurableAgentChild(String agentName, Map<String, Object> runInput) {
        try {
            WorkflowWorkerNative.awaitWhileSuspended();
            String childId = InstanceIdNaming.childInstanceId("childagent-", agentName + "-" + Workflow.randomUUID());
            // Started by an agent's model rather than from a call site, so there is no step id.
            ChildWorkflowStub stub = newChildStub(agentName, childId, null);
            Promise<Object> result = stub.executeAsync(Object.class, runInput);
            stub.getExecution().get();
            CHILD_HANDLES.get().put(childId, new ChildWorkflowHandle(stub, result,
                    WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX + agentName));
            return StringUtils.fromString(childId);
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (CanceledFailure e) {
            throw e;
        } catch (ChildWorkflowFailure e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to start durable agent '" + agentName + "': " + childFailureMessage(e)));
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to start durable agent '" + agentName + "': " + e.getMessage()));
        }
    }

    /**
     * Reads the result of a durable agent child started with {@code startDurableAgentChild}.
     * Non-blocking reads return a {@code workflow:AgentBusyError} while the child is running;
     * blocking reads durably suspend until it completes.
     *
     * @param childId  the child instance ID returned by {@code startDurableAgentChild}
     * @param typedesc the expected result type descriptor
     * @param blocking whether to durably wait for completion
     * @return the typed result, an AgentBusyError (non-blocking, still running), or a BError
     */
    public static Object readDurableAgentChildResult(String agentName, String childId, BTypedesc typedesc,
                                                     boolean blocking) {
        try {
            if (blocking) {
                WorkflowWorkerNative.awaitWhileSuspended();
            }
            ChildWorkflowHandle handle = CHILD_HANDLES.get().get(childId);
            // Scoped as the client read is: another agent's child, or a workflow's, is not this agent's.
            if (handle == null || !handle.workflowType()
                    .equals(WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX + agentName)) {
                return InstanceReads.notFound(childId, ": inside a workflow, an agent reads only the instances "
                        + "it started with run() in this execution");
            }
            if (!blocking && !handle.result().isCompleted()) {
                return InstanceReads.inProgress(childId);
            }
            return readChildResult(childId, handle, typedesc);
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to read the result of durable agent instance '" + childId + "': "
                            + e.getMessage()));
        }
    }

    /**
     * Reads a durable-agent child's result without type binding: the raw final response converted
     * to its natural Ballerina value. Used by the peer-agent dispatch, whose contract is anydata.
     *
     * @param childId  the child instance ID
     * @param blocking whether to durably wait for completion
     * @return the child's result as a Ballerina value, an AgentBusyError (non-blocking), or a BError
     */
    public static Object readDurableAgentChildRaw(String childId, boolean blocking) {
        try {
            if (blocking) {
                WorkflowWorkerNative.awaitWhileSuspended();
            }
            ChildWorkflowHandle handle = CHILD_HANDLES.get().get(childId);
            if (handle == null) {
                return ErrorCreator.createError(StringUtils.fromString(
                        "Unknown peer agent instance '" + childId + "'"));
            }
            if (!blocking && !handle.result().isCompleted()) {
                return InstanceReads.inProgress(childId);
            }
            try {
                return TypesUtil.convertJavaToBallerinaType(handle.result().get());
            } catch (ChildWorkflowFailure e) {
                return ErrorCreator.createError(StringUtils.fromString(childFailureMessage(e)));
            }
        } catch (io.temporal.worker.NonDeterministicException e) {
            throw e;
        } catch (io.temporal.failure.TemporalFailure e) {
            throw e;
        } catch (Exception e) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Failed to read the result of peer agent instance '" + childId + "': " + e.getMessage()));
        }
    }

    // The top of the run's tree: the trace a task or child belongs to, even when created under a child workflow.
    static String rootWorkflowId() {
        io.temporal.workflow.WorkflowInfo info = Workflow.getInfo();
        return info.getRootWorkflowId().orElse(info.getWorkflowId());
    }

    /**
     * Builds an untyped child workflow stub for the given @Workflow function name. The child workflow type uses
     * the same user-workflow prefix as {@code workflow:run}, so it resolves against the worker's process
     * registry. REQUEST_CANCEL (not TERMINATE) ties the child's lifecycle to the parent while letting it end as
     * CANCELED; ABANDON leaves a detached child running. The memo carries the parent linkage for the
     * management/tree views.
     */
    private static ChildWorkflowStub newChildStub(String functionName, String childId, String stepId) {
        return newChildStub(functionName, childId, stepId,
                ParentClosePolicy.PARENT_CLOSE_POLICY_REQUEST_CANCEL);
    }

    private static ChildWorkflowStub newChildStub(String functionName, String childId, String stepId,
                                                  ParentClosePolicy parentClosePolicy) {
        String childType = WorkflowWorkerNative.WORKFLOW_TYPE_PREFIX + functionName;

        // Fixed at start, so a child agent is listed and tagged as AGENT for its whole run.
        String childKind = WorkflowWorkerNative.isAgentWorkflowType(childType) ? InstanceKind.AGENT
                : InstanceKind.CHILD_WORKFLOW;
        Map<String, Object> memo = new HashMap<>();
        memo.put(TaskKeys.KIND, childKind);
        memo.put(TaskKeys.PARENT_WORKFLOW_ID, Workflow.getInfo().getWorkflowId());
        memo.put(TaskKeys.ROOT_WORKFLOW_ID, rootWorkflowId());
        memo.put(TaskKeys.CREATED_AT, Instant.ofEpochMilli(Workflow.currentTimeMillis()).toString());
        if (stepId != null) {
            // Which call started this child, so two starts of the same workflow are distinguishable
            // in the parent's diagram.
            memo.put(STEP_ID_KEY, stepId);
        }

        ChildWorkflowOptions.Builder optionsBuilder = ChildWorkflowOptions.newBuilder()
                .setWorkflowId(childId)
                .setParentClosePolicy(parentClosePolicy)
                .setMemo(memo);
        // The @display label, as the child's summary in the Temporal UI, exactly as a top-level start sets it.
        String displayName = io.ballerina.lib.workflow.runtime.nativeimpl.DisplayNames.workflowLabel(childType);
        if (displayName != null) {
            optionsBuilder.setStaticSummary(displayName);
        }
        if (WorkflowWorkerNative.isKindSearchAttributeReady()) {
            optionsBuilder.setTypedSearchAttributes(io.temporal.common.SearchAttributes.newBuilder()
                    .set(WorkflowWorkerNative.WORKFLOW_KIND_KEY, childKind).build());
        }
        return Workflow.newUntypedChildWorkflowStub(childType, optionsBuilder.build());
    }

    /**
     * Awaits a completed (or completing) child result promise and converts it to the expected Ballerina type.
     * A failed child surfaces as a BError carrying the child's application error message.
     */
    private static Object readChildResult(String childId, ChildWorkflowHandle handle, BTypedesc typedesc) {
        try {
            Object raw = handle.result().get();
            // validateAndConvert (not cloneWithType) so a nil result against a non-nilable T
            // yields a proper conversion error instead of panicking at the Java-Ballerina boundary.
            Object ballerinaResult = TypesUtil.convertJavaToBallerinaType(raw);
            return TypesUtil.validateAndConvert(ballerinaResult, typedesc.getDescribingType());
        } catch (ChildWorkflowFailure e) {
            // The same typed error a client read answers, with the child's closed status in its detail.
            return InstanceReads.failed(childId, childCloseStatus(e), childFailureMessage(e));
        }
    }

    private static String childCloseStatus(ChildWorkflowFailure e) {
        Throwable cause = e.getCause();
        if (cause instanceof CanceledFailure) {
            return InstanceReads.STATUS_CANCELED;
        }
        if (cause instanceof io.temporal.failure.TerminatedFailure) {
            return InstanceReads.STATUS_TERMINATED;
        }
        if (cause instanceof io.temporal.failure.TimeoutFailure) {
            return InstanceReads.STATUS_TIMED_OUT;
        }
        return "FAILED";
    }

    /**
     * Extracts the application-level failure message from a child workflow failure, mirroring the activity
     * failure handling in {@code callActivity}.
     */
    private static String childFailureMessage(ChildWorkflowFailure e) {
        Throwable cause = e.getCause();
        if (cause instanceof ApplicationFailure appFailure) {
            return appFailure.getOriginalMessage();
        }
        return cause != null ? cause.getMessage() : e.getMessage();
    }

    private static BError unknownChildWorkflowError(String childWorkflowId) {
        return InstanceReads.notFound(childWorkflowId, ": inside a workflow, result reads are only available "
                + "for children started with runChildWorkflow in this execution");
    }

    /**
     * Context information holder. Stores workflow-specific context information.
     *
     * @param workflowId   the workflow ID
     * @param workflowType the workflow type
     */
    public record ContextInfo(String workflowId, String workflowType) { }
}

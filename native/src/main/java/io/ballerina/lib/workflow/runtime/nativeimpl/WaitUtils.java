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

import io.ballerina.lib.workflow.context.TemporalFutureValue;
import io.ballerina.lib.workflow.utils.TypesUtil;
import io.ballerina.runtime.api.creators.ErrorCreator;
import io.ballerina.runtime.api.creators.TypeCreator;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.types.ArrayType;
import io.ballerina.runtime.api.types.PredefinedTypes;
import io.ballerina.runtime.api.types.TupleType;
import io.ballerina.runtime.api.types.Type;
import io.ballerina.runtime.api.types.TypeTags;
import io.ballerina.runtime.api.types.UnionType;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BDecimal;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.api.values.BTypedesc;
import io.ballerina.runtime.internal.values.FutureValue;
import io.temporal.workflow.Workflow;
import org.slf4j.Logger;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Native implementation for workflow data-wait utility functions.
 * <p>
 * Provides {@code awaitFutures} — a Temporal-safe, replay-aware way to wait for N out of M data futures to complete.
 * Uses {@link Workflow#await(java.util.function.Supplier)} to cooperatively yield the workflow thread, avoiding the
 * deadlocks that occur with Ballerina's built-in {@code wait { ... }} syntax on Temporal signal futures. During
 * event-history replay the condition is already satisfied, so the function completes immediately without any blocking.
 *
 * @since 0.3.0
 */
public final class WaitUtils {

    private static final Logger LOGGER = Workflow.getLogger(WaitUtils.class);

    private static final BString YEARS_KEY = StringUtils.fromString("years");
    private static final BString MONTHS_KEY = StringUtils.fromString("months");
    private static final BString WEEKS_KEY = StringUtils.fromString("weeks");
    private static final BString DAYS_KEY = StringUtils.fromString("days");
    private static final BString HOURS_KEY = StringUtils.fromString("hours");
    private static final BString MINUTES_KEY = StringUtils.fromString("minutes");
    private static final BString SECONDS_KEY = StringUtils.fromString("seconds");
    private static final BString MILLISECONDS_KEY = StringUtils.fromString("milliSeconds");
    // Marks executions started once ctx->await bounds count weeks and days and refuse months and years
    private static final String WAIT_BOUND_UNITS_CHANGE_ID = "wait-bound-units";
    private static final int WAIT_BOUND_ALL_UNITS = 1;

    private WaitUtils() {
        // Utility class
    }

    /**
     * Waits for at least {@code minCount} of the provided data futures to complete.
     * <p>
     * Uses {@code Workflow.await()} so it cooperates with Temporal's deterministic scheduler and is a no-op during
     * event-history replay (the condition is already met). Returns the completed values converted to the type described
     * by {@code typedesc} — either a tuple {@code [T1, T2, ...]} or a plain {@code anydata[]} array.
     * <p>
     * When {@code timeout} is non-null, uses the timed overload of {@code Workflow.await(duration, condition)}: if the
     * required number of futures have not completed within the given duration an error is returned.
     *
     * @param self     the Context BObject (unused — needed for remote method routing)
     * @param futures  a Ballerina array of {@code future<anydata>} values
     * @param minCount the minimum number of futures that must complete
     * @param timeout  optional Ballerina {@code time:Duration} record; {@code null} means wait forever
     * @param typedesc the expected return type (inferred by the compiler via {@code T = <>})
     * @return a typed tuple or array of completed values, or an error
     */
    @SuppressWarnings("unchecked")
    public static Object awaitFutures(BObject self, BArray futures, long minCount, Object timeout, BTypedesc typedesc) {
        int originalTotal = futures.size();

        // Store original futures for positional result alignment.
        // Each position in the result must correspond to the same position in the input array.
        FutureValue[] originalFutures = new FutureValue[originalTotal];
        for (int i = 0; i < originalTotal; i++) {
            originalFutures[i] = (FutureValue) futures.get(i);
        }

        // Extract unique FutureValue references using identity comparison to prevent
        // duplicate future instances from being counted more than once.
        java.util.IdentityHashMap<FutureValue, Boolean> seen = new java.util.IdentityHashMap<>(originalTotal);
        FutureValue[] uniqueFutures = new FutureValue[originalTotal];
        int uniqueCount = 0;
        for (int i = 0; i < originalTotal; i++) {
            if (seen.putIfAbsent(originalFutures[i], Boolean.TRUE) == null) {
                uniqueFutures[uniqueCount++] = originalFutures[i];
            }
        }
        uniqueFutures = java.util.Arrays.copyOf(uniqueFutures, uniqueCount);

        // A minCount of the list's length, the default, means all of them, however often one is listed.
        long wanted = minCount == originalTotal ? uniqueCount : minCount;
        // Validate minCount as long before casting to int to avoid truncation overflow.
        if ((wanted < 1 && uniqueCount > 0) || wanted > uniqueCount) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Invalid minCount=" + minCount + " for " + uniqueCount +
                            " futures: minCount must be between 1 and " + uniqueCount));
        }
        int required = (int) wanted;

        // Final aliases required for use inside lambda expressions.
        final FutureValue[] lambdaFutures = uniqueFutures;
        final int lambdaRequired = required;
        // A repeatable event whose last delivery an earlier wait took waits for its next one.
        for (FutureValue future : uniqueFutures) {
            if (future instanceof TemporalFutureValue event) {
                event.rearmIfTaken();
            }
        }

        boolean replaying = Workflow.isReplaying();
        if (!replaying) {
            LOGGER.debug("[WaitUtils] awaitFutures: waiting for {}/{} futures", required, originalTotal);
        }

        // Cooperatively block until the required number of futures are done (or timeout).
        // During replay this condition is immediately true — no blocking occurs.
        boolean conditionMet;
        if (timeout instanceof BMap<?, ?> timeoutMap) {
            long timeoutMillis;
            try {
                // Executions whose history predates the change keep the bound they recorded: weeks
                // and days ignored, months and years too. Newer executions get every unit.
                boolean allUnits = Workflow.getVersion(WAIT_BOUND_UNITS_CHANGE_ID, Workflow.DEFAULT_VERSION,
                        WAIT_BOUND_ALL_UNITS) != Workflow.DEFAULT_VERSION;
                timeoutMillis = allUnits ? durationToMillis((BMap<BString, Object>) timeoutMap)
                        : legacyDurationToMillis((BMap<BString, Object>) timeoutMap);
            } catch (IllegalArgumentException e) {
                return ErrorCreator.createError(StringUtils.fromString(e.getMessage()));
            }
            conditionMet = Workflow.await(java.time.Duration.ofMillis(timeoutMillis),
                                          () -> countReady(lambdaFutures) >= lambdaRequired);
        } else {
            Workflow.await(() -> countReady(lambdaFutures) >= lambdaRequired);
            conditionMet = true;
        }

        if (!conditionMet) {
            return ErrorCreator.createError(StringUtils.fromString(
                    "Timeout waiting for futures: only " + countReady(uniqueFutures) + " of " + required +
                            " completed within the specified duration"));
        }

        // The wait is satisfied: take the deliveries it returns. A timed-out wait took none.
        for (FutureValue future : uniqueFutures) {
            if (future instanceof TemporalFutureValue event) {
                event.takeDelivery();
            }
        }

        if (!replaying) {
            LOGGER.debug("[WaitUtils] awaitFutures: {}/{} futures completed", countDone(uniqueFutures), originalTotal);
        }

        // Collect completed values as a positional sparse array aligned to input positions.
        // For full waits (minCount == total): all positions are populated (no nil).
        // For partial waits (minCount < total): incomplete positions carry null (→ Ballerina nil).
        // A separate boolean[] tracks completion state so that a future whose payload is
        // genuinely null (Ballerina nil) is not confused with an incomplete position.
        Object[] results = new Object[originalTotal];
        boolean[] completed = new boolean[originalTotal];
        for (int i = 0; i < originalTotal; i++) {
            FutureValue fv = originalFutures[i];
            if (fv.completableFuture.isDone()) {
                try {
                    results[i] = fv.completableFuture.join();
                    completed[i] = true;
                } catch (Exception e) {
                    return ErrorCreator.createError(
                            StringUtils.fromString("Error retrieving completed future value: " + e.getMessage()));
                }
            }
            // else: results[i] remains null, completed[i] remains false
        }

        // Convert results to the caller's expected type (dependent-typing via typedesc)
        return convertResults(results, completed, typedesc.getDescribingType());
    }

    /**
     * Converts a Ballerina {@code time:Duration} record to a wait bound in milliseconds: weeks down to
     * milliseconds, no months or years (they have no fixed length), never negative, never overflowing.
     *
     * @param duration the duration record
     * @return the bound in milliseconds
     * @throws IllegalArgumentException when the duration is not a bound
     */
    public static long durationToMillis(BMap<BString, Object> duration) {
        return durationToMillis(duration, "A wait bound");
    }

    /**
     * As {@link #durationToMillis(BMap)}, with {@code what} naming the caller in the messages ("A sleep").
     */
    public static long durationToMillis(BMap<BString, Object> duration, String what) {
        if (getLongField(duration, YEARS_KEY) != 0 || getLongField(duration, MONTHS_KEY) != 0) {
            throw new IllegalArgumentException(what + " does not support months or years");
        }
        // Exact total first: an intermediate overflow or a sub-millisecond negative must not slip through
        BigDecimal totalMillis = unitMillis(duration, WEEKS_KEY, 604_800_000L)
                .add(unitMillis(duration, DAYS_KEY, 86_400_000L))
                .add(unitMillis(duration, HOURS_KEY, 3_600_000L))
                .add(unitMillis(duration, MINUTES_KEY, 60_000L))
                .add(secondsToExactMillis(duration.get(SECONDS_KEY)))
                .add(unitMillis(duration, MILLISECONDS_KEY, 1L));
        if (totalMillis.signum() < 0) {
            throw new IllegalArgumentException(what + " must not be negative, got "
                    + totalMillis.stripTrailingZeros().toPlainString() + " ms");
        }
        try {
            return totalMillis.setScale(0, RoundingMode.DOWN).longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(what + " is too large to represent in milliseconds");
        }
    }

    // The bound as executions before the units change recorded it: hours, minutes and seconds only, a decimal
    // seconds term beyond the long range wrapped (BigDecimal.longValue) and so replayed as that wrapped value
    public static long legacyDurationToMillis(BMap<BString, Object> duration) {
        Object seconds = duration.get(SECONDS_KEY);
        try {
            long secondsMillis = seconds instanceof BDecimal ? secondsToExactMillis(seconds).longValue()
                    : secondsToMillis(seconds);
            return (getLongField(duration, HOURS_KEY) * 3600_000L) + (getLongField(duration, MINUTES_KEY) * 60_000L)
                    + secondsMillis;
        } catch (ArithmeticException e) {
            // An int seconds term overflowed before too, as an escaped exception no history recorded
            throw new IllegalArgumentException("A wait bound is too large to represent in milliseconds");
        }
    }

    // What sleep recorded before the units change: the Ballerina `<int>(totalSeconds * 1000)`, which rounds the
    // whole total half to even, unlike the bound's truncation of the seconds term
    public static long legacySleepDurationToMillis(BMap<BString, Object> duration) {
        BigDecimal totalMillis = unitMillis(duration, HOURS_KEY, 3_600_000L)
                .add(unitMillis(duration, MINUTES_KEY, 60_000L))
                .add(secondsToExactMillis(duration.get(SECONDS_KEY)));
        try {
            return totalMillis.setScale(0, RoundingMode.HALF_EVEN).longValueExact();
        } catch (ArithmeticException e) {
            // The Ballerina conversion panicked on overflow, so no history holds such a timer
            throw new IllegalArgumentException("A sleep is too large to represent in milliseconds");
        }
    }

    private static BigDecimal unitMillis(BMap<BString, Object> duration, BString key, long millisPerUnit) {
        return BigDecimal.valueOf(getLongField(duration, key)).multiply(BigDecimal.valueOf(millisPerUnit));
    }

    private static long secondsToMillis(Object seconds) {
        // Exact so an overflow is refused by the caller rather than wrapping into a short wait
        return secondsToExactMillis(seconds).setScale(0, RoundingMode.DOWN).longValueExact();
    }

    private static BigDecimal secondsToExactMillis(Object seconds) {
        if (seconds instanceof Long secLong) {
            return BigDecimal.valueOf(secLong).multiply(BigDecimal.valueOf(1000L));
        } else if (seconds instanceof Double secDouble) {
            return BigDecimal.valueOf(secDouble).multiply(BigDecimal.valueOf(1000L));
        } else if (seconds instanceof BDecimal secDec) {
            return secDec.decimalValue().multiply(BigDecimal.valueOf(1000L));
        }
        return BigDecimal.ZERO;
    }

    private static long getLongField(BMap<BString, Object> map, BString key) {
        Object val = map.get(key);
        if (val instanceof Long l) {
            return l;
        }
        return 0L;
    }

    /**
     * Converts the raw result array to the target type described by {@code targetType}.
     * <p>
     * The {@code completed} array distinguishes incomplete positions from completed futures that carry a null
     * (Ballerina nil) payload.
     * <p>
     * <ul>
     *   <li>If the effective type is a {@link TupleType}, each element is converted to
     *       its corresponding member type — enabling direct typed access without
     *       {@code cloneWithType}. When a member type itself accepts {@code error}
     *       (e.g. {@code [Approval|error, Payment|error]}), a per-position conversion
     *       failure is surfaced in that slot instead of failing the whole wait.</li>
     *   <li>If the effective type is an {@link ArrayType} with a non-anydata element type,
     *       each element is uniformly converted to the array element type.</li>
     *   <li>Otherwise the results are returned as a plain {@code anydata[]} array.</li>
     * </ul>
     * <p>
     * Because the dependent type parameter is {@code typedesc<anydata|error|(anydata|error)[]>} and the
     * function returns {@code T} (not {@code T|error}), the inferred {@code targetType} may be a union
     * such as {@code [Approval, Payment]|error} when the caller captures the result without {@code check}.
     * {@link #resolveEffectiveType(Type)} strips the outer {@code error} so the underlying tuple/array
     * shape is still built.
     */
    private static Object convertResults(Object[] results, boolean[] completed, Type targetType) {
        Type effectiveType = resolveEffectiveType(targetType);
        if (effectiveType instanceof TupleType tupleType) {
            java.util.List<Type> memberTypes = tupleType.getTupleTypes();
            BArray tupleValue = ValueCreator.createTupleValue(tupleType);
            for (int i = 0; i < results.length; i++) {
                Type memberType = i < memberTypes.size() ? memberTypes.get(i) : tupleType.getRestType();
                if (memberType == null) {
                    // More futures completed than the fixed tuple's arity (and no rest type). The result
                    // cannot fit the declared shape, so fail deterministically rather than write past arity.
                    return ErrorCreator.createError(StringUtils.fromString(
                            "await result has " + results.length + " value(s) but the expected tuple type has only "
                                    + memberTypes.size() + " member(s)"));
                }
                if (!completed[i]) {
                    // Incomplete future position → nil ()
                    tupleValue.add(i, (Object) null);
                    continue;
                }
                Object raw = TypesUtil.convertJavaToBallerinaType(results[i]);
                // validateAndConvert rejects a nil payload against a non-nilable member type instead of letting a
                // nil cross into a typed slot and panic with a TypeCastError (ballerina-library#8866).
                Object converted = TypesUtil.validateAndConvert(raw, memberType);
                if (converted instanceof BError err) {
                    // If this position's type accepts an error, surface it per-position;
                    // otherwise the failure is fatal for the whole wait.
                    if (typeAcceptsError(memberType)) {
                        tupleValue.add(i, err);
                        continue;
                    }
                    return err;
                }
                tupleValue.add(i, converted);
            }
            return tupleValue;
        }

        if (effectiveType instanceof ArrayType arrayType
                && arrayType.getElementType() != PredefinedTypes.TYPE_ANYDATA) {
            Type elemType = arrayType.getElementType();
            Object[] converted = new Object[results.length];
            for (int i = 0; i < results.length; i++) {
                Object raw = TypesUtil.convertJavaToBallerinaType(results[i]);
                Object conv = TypesUtil.validateAndConvert(raw, elemType);
                if (conv instanceof BError err) {
                    return err;
                }
                converted[i] = conv;
            }
            return ValueCreator.createArrayValue(converted, arrayType);
        }

        // Default: return as anydata[]
        Object[] ballerinaResults = new Object[results.length];
        for (int i = 0; i < results.length; i++) {
            ballerinaResults[i] = TypesUtil.convertJavaToBallerinaType(results[i]);
        }
        return ValueCreator.createArrayValue(ballerinaResults,
                                             TypeCreator.createArrayType(PredefinedTypes.TYPE_ANYDATA));
    }

    /**
     * Resolves the effective data type the result should take, stripping a wrapping {@code |error} (and {@code nil})
     * union introduced when the dependent type parameter ({@code typedesc<anydata|error>}) is inferred from a
     * union LHS such as {@code [Approval, Payment]|error}. When exactly one non-error/non-nil member remains, that
     * member is used (recursively); otherwise the type is returned unchanged so the caller falls back to
     * {@code anydata[]}.
     */
    private static Type resolveEffectiveType(Type type) {
        Type implied = TypeUtils.getImpliedType(type);
        if (!(implied instanceof UnionType union)) {
            return implied;
        }
        Type single = null;
        for (Type member : union.getMemberTypes()) {
            Type m = TypeUtils.getImpliedType(member);
            if (m.getTag() == TypeTags.ERROR_TAG || m.getTag() == TypeTags.NULL_TAG) {
                continue;
            }
            if (single != null) {
                // Ambiguous (more than one data member) — leave as-is.
                return implied;
            }
            single = m;
        }
        return single != null ? resolveEffectiveType(single) : implied;
    }

    /**
     * Returns {@code true} when {@code type} (or, for a union, any member) is an {@code error} type — i.e. the result
     * position may legally hold a per-position error value.
     */
    private static boolean typeAcceptsError(Type type) {
        Type implied = TypeUtils.getImpliedType(type);
        if (implied.getTag() == TypeTags.ERROR_TAG) {
            return true;
        }
        if (implied instanceof UnionType union) {
            for (Type member : union.getMemberTypes()) {
                if (typeAcceptsError(member)) {
                    return true;
                }
            }
        }
        return false;
    }

    // Done futures, plus repeatable events with a delivery queued that the wait can take.
    private static int countReady(FutureValue[] futures) {
        int count = 0;
        for (FutureValue fv : futures) {
            if (fv.completableFuture.isDone() || fv instanceof TemporalFutureValue event && event.hasDelivery()) {
                count++;
            }
        }
        return count;
    }

    private static int countDone(FutureValue[] futures) {
        int count = 0;
        for (FutureValue fv : futures) {
            if (fv.completableFuture.isDone()) {
                count++;
            }
        }
        return count;
    }
}

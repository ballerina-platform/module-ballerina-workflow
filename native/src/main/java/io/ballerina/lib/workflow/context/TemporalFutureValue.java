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

import io.ballerina.lib.workflow.utils.TypesUtil;
import io.ballerina.runtime.api.types.Type;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.internal.scheduling.Scheduler;
import io.ballerina.runtime.internal.scheduling.Strand;
import io.ballerina.runtime.internal.values.FutureValue;
import io.temporal.workflow.CompletablePromise;
import io.temporal.workflow.Workflow;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * A FutureValue implementation for Temporal workflow signals.
 *
 * <p>This class extends Ballerina's {@link FutureValue} to bridge Temporal's
 * {@link CompletablePromise} to Ballerina's wait mechanism.
 *
 * <h3>Problem</h3>
 * Ballerina's {@code AsyncUtils} handles wait expressions by:
 * <ol>
 *   <li>Calling {@code future.getAndSetWaited()} on each future</li>
 *   <li>Calling {@code completableFuture.get()} (single wait) or
 *       {@code CompletableFuture.anyOf(...).get()} (alternate wait)</li>
 * </ol>
 * {@code CompletableFuture.get()} blocks the Java thread, which triggers Temporal's
 * deadlock detection because Temporal expects workflow threads to yield via
 * {@code Workflow.await()}.
 *
 * <h3>Solution</h3>
 * <ul>
 *   <li>Each {@code TemporalFutureValue} knows about its <em>sibling group</em> — all
 *       event futures for the same workflow execution.</li>
 *   <li>{@code getAndSetWaited()} uses {@code Workflow.await()} to cooperatively block
 *       until <em>any</em> sibling's {@code completableFuture} is done.</li>
 *   <li>The inherited {@code completableFuture} is replaced (via reflection) with a
 *       {@link TemporalCompletableFuture} whose {@code get()} methods use
 *       {@code Workflow.await()} as a fallback, ensuring no Temporal thread is blocked.</li>
 * </ul>
 *
 * <p>This design supports:
 * <ul>
 *   <li><b>Single wait</b> ({@code wait f1}) — blocks until this signal arrives.</li>
 *   <li><b>Alternate wait</b> ({@code wait f1|f2}) — blocks until <em>any</em> signal
 *       arrives; AsyncUtils' {@code anyOf().get()} returns immediately because at least
 *       one CF is already complete.</li>
 *   <li><b>Sequential wait</b> ({@code wait f1; wait f2;}) — each handled independently.</li>
 * </ul>
 *
 * <p>Newer runs take one delivery per wait instead, through {@link EventWaitGroup}.
 *
 * @since 0.1.0
 */
public class TemporalFutureValue extends FutureValue {

    private static final Logger LOGGER = Workflow.getLogger(TemporalFutureValue.class);

    /**
     * The Temporal promise that receives signal data.
     */
    private final CompletablePromise<SignalAwaitWrapper.SignalData> promise;

    // Set when each wait takes the next delivery; null for the one-shot behaviour of older runs.
    private final EventWaitGroup waits;

    /**
     * The signal name this future is waiting for.
     */
    private final String signalName;

    /**
     * The expected Ballerina type for the signal data.
     */
    private final Type constraintType;

    /**
     * Sibling group — all event futures belonging to the same workflow execution. Set after construction via
     * {@link #setSiblingGroup(List)}. Used by {@link #getAndSetWaited()} to wait for <em>any</em> sibling signal.
     */
    private List<TemporalFutureValue> siblingGroup;

    /**
     * Creates a new TemporalFutureValue wrapping a Temporal CompletablePromise.
     *
     * <p>After construction, call {@link #setSiblingGroup(List)} to register all
     * event futures for this workflow so that alternate wait can work.
     *
     * @param promise        the Temporal CompletablePromise to wrap
     * @param signalName     the name of the signal this future is waiting for
     * @param constraintType the Ballerina type that the signal data should be converted to
     * @param scheduler      the Ballerina scheduler (from runtime)
     */
    public TemporalFutureValue(CompletablePromise<SignalAwaitWrapper.SignalData> promise, String signalName,
                               Type constraintType, Scheduler scheduler) {
        super(createStrand(scheduler, signalName), constraintType);
        this.promise = promise;
        this.waits = null;
        this.signalName = signalName;
        this.constraintType = constraintType;
        // Default group: just this future (single-event workflows)
        this.siblingGroup = new ArrayList<>(Collections.singletonList(this));

        // Replace first: an already-completed promise runs the callback inline, into whichever future is installed.
        replaceCompletableFuture();
        setupPromiseCallback();
    }

    // A future whose every wait takes the next delivery of its event.
    public TemporalFutureValue(String signalName, Type constraintType, Scheduler scheduler, EventWaitGroup waits) {
        super(createStrand(scheduler, signalName), constraintType);
        this.promise = null;
        this.waits = waits;
        this.signalName = signalName;
        this.constraintType = constraintType;
        this.siblingGroup = new ArrayList<>(Collections.singletonList(this));
        replaceCompletableFuture();
    }

    String signalName() {
        return signalName;
    }

    // A wait took the last delivery, so the next wait needs a fresh completableFuture.
    public void rearmIfTaken() {
        if (waits != null && completableFuture.isDone()) {
            replaceCompletableFuture();
        }
    }

    // A delivery is queued, so ctx->await counts this future as ready.
    public boolean hasDelivery() {
        return waits != null && waits.hasDelivery(this);
    }

    public void takeDelivery() {
        if (waits != null) {
            waits.takeIfDelivered(this);
        }
    }

    boolean tookErrorValue() {
        return completableFuture.isDone() && !completableFuture.isCompletedExceptionally()
                && completableFuture.getNow(null) instanceof BError;
    }

    void complete(SignalAwaitWrapper.SignalData signalData) {
        try {
            Object ballerinaData = TypesUtil.convertJavaToBallerinaType(signalData.data());
            this.completableFuture.complete(TypesUtil.cloneWithType(ballerinaData, constraintType));
        } catch (Exception e) {
            LOGGER.error("[TemporalFutureValue] Error processing signal '{}': {}", signalName, e.getMessage(), e);
            this.completableFuture.completeExceptionally(e);
        }
    }

    private static Strand createStrand(Scheduler scheduler, String signalName) {
        if (scheduler == null) {
            scheduler = new Scheduler(null);
        }
        return new Strand(scheduler, "signal-" + signalName, null, true, Collections.emptyMap(), null);
    }

    // ---- Internal helpers ----

    /**
     * Sets the sibling group for this future. Called by {@code EventFutureCreator} after all event futures for a
     * workflow execution have been created.
     *
     * @param group all event futures (including this one) for the workflow
     */
    public void setSiblingGroup(List<TemporalFutureValue> group) {
        this.siblingGroup = group;
    }

    /**
     * Replaces the inherited {@code completableFuture} field with a {@link TemporalCompletableFuture} that uses
     * {@code Workflow.await()} in its {@code get()} methods, providing a safety net against thread-blocking.
     */
    private void replaceCompletableFuture() {
        try {
            TemporalCompletableFuture temporalCF =
                    new TemporalCompletableFuture(signalName, waits != null ? this : null);
            java.lang.reflect.Field cfField = FutureValue.class.getDeclaredField("completableFuture");
            cfField.setAccessible(true);
            // Reflection, not sun.misc.Unsafe, which JDK 24+ warns about; FutureValue takes no future of its own.
            cfField.set(this, temporalCF);
        } catch (Exception e) {
            // If reflection fails, fall back to the default CompletableFuture.
            // Single wait and sequential waits will still work; only alternate wait
            // may hang if signals arrive out of order.
            LOGGER.warn("[TemporalFutureValue] Could not replace completableFuture for '{}': {}", signalName,
                        e.getMessage());
        }
    }

    private void setupPromiseCallback() {
        promise.thenApply(signalData -> {
            try {
                LOGGER.debug("[TemporalFutureValue] Signal '{}' received, processing callback", signalName);
                Object rawData = signalData.data();
                Object ballerinaData = TypesUtil.convertJavaToBallerinaType(rawData);
                Object result = TypesUtil.cloneWithType(ballerinaData, constraintType);
                this.completableFuture.complete(result);
                LOGGER.debug("[TemporalFutureValue] CompletableFuture completed for signal '{}'", signalName);
                return result;
            } catch (Exception e) {
                LOGGER.error("[TemporalFutureValue] Error processing signal '{}': {}", signalName, e.getMessage(), e);
                this.completableFuture.completeExceptionally(e);
                throw e;
            }
        });

        promise.exceptionally(ex -> {
            LOGGER.error("[TemporalFutureValue] Signal '{}' promise failed: {}", signalName, ex.getMessage(), ex);
            this.completableFuture.completeExceptionally(ex);
            return null;
        });

        LOGGER.debug("[TemporalFutureValue] Promise callback registered for signal '{}'", signalName);
    }

    // ---- FutureValue overrides ----

    @Override
    public Object get() {
        if (waits != null) {
            try {
                return this.completableFuture.get();
            } catch (Exception e) {
                throw new IllegalStateException("Error getting signal value for '" + signalName + "'", e);
            }
        }
        try {
            ensureAnySiblingReady();
            ensureThisReady();
            return this.completableFuture.get();
        } catch (Exception e) {
            throw new IllegalStateException("Error getting signal value for '" + signalName + "'", e);
        }
    }

    /**
     * Called by Ballerina's AsyncUtils before accessing {@code completableFuture}.
     *
     * <p>For <b>single wait</b> and <b>sequential waits</b>, this cooperatively blocks
     * until <em>any</em> sibling signal arrives (which for a single-field events record means this signal). The
     * subsequent {@code completableFuture.get()} returns immediately because the CF is already complete.
     *
     * <p>For <b>alternate wait</b> ({@code wait f1|f2}), AsyncUtils calls this method
     * on each future in a loop before calling {@code anyOf().get()}. By waiting for
     * <em>any</em> sibling, the first call blocks until some signal arrives, pre-completing
     * at least one CF. Subsequent calls return immediately. When AsyncUtils then calls {@code anyOf().get()}, it also
     * returns immediately.
     *
     * @return always {@code false} (allow waiting)
     */
    @Override
    public boolean getAndSetWaited() {
        if (waits != null) {
            // A wait starts: re-arm if the last delivery was taken, and join this wait's group.
            rearmIfTaken();
            waits.arm(this);
            return false;
        }
        ensureAnySiblingReady();
        return false;
    }

    /**
     * Cooperatively blocks until <em>any</em> sibling's completableFuture is done. Uses {@code Workflow.await()} so
     * that Temporal can deliver signals while this coroutine is suspended.
     */
    private void ensureAnySiblingReady() {
        if (anySiblingDone()) {
            return;
        }
        LOGGER.debug("[TemporalFutureValue] Waiting for any sibling signal (this='{}')", signalName);
        // Publish the wait to the execution memo/history so diagrams can render where the
        // workflow is halted; cleared as soon as the wait unblocks.
        WaitingEventsTracker.beginWait(signalName);
        try {
            Workflow.await(this::anySiblingDone);
        } finally {
            WaitingEventsTracker.endWait(signalName);
        }
        LOGGER.debug("[TemporalFutureValue] A sibling signal is ready (this='{}')", signalName);
    }

    /**
     * Cooperatively blocks until <em>this</em> future's completableFuture is done. Only called from {@link #get()} as a
     * safety net.
     */
    private void ensureThisReady() {
        if (!this.completableFuture.isDone()) {
            LOGGER.debug("[TemporalFutureValue] Waiting for signal '{}' using Temporal await", signalName);
            WaitingEventsTracker.beginWait(signalName);
            try {
                Workflow.await(this.completableFuture::isDone);
            } finally {
                WaitingEventsTracker.endWait(signalName);
            }
            LOGGER.debug("[TemporalFutureValue] Signal '{}' is ready", signalName);
        }
    }

    private boolean anySiblingDone() {
        for (TemporalFutureValue sibling : siblingGroup) {
            if (sibling.completableFuture.isDone()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean isDone() {
        return completableFuture.isDone();
    }

    @Override
    public boolean isPanic() {
        return completableFuture.isCompletedExceptionally();
    }

    @Override
    public void cancel() {
        LOGGER.warn("[TemporalFutureValue] cancel() called on signal future '{}' - not supported", signalName);
    }

    // ---- Temporal-safe CompletableFuture ----

    /**
     * A CompletableFuture subclass whose {@code get()} methods use {@code Workflow.await()} as a fallback to avoid
     * blocking the Temporal workflow thread. This provides a safety net: if something bypasses
     * {@link #getAndSetWaited()} and calls {@code get()} directly, we cooperatively yield instead of causing a
     * deadlock.
     */
    static final class TemporalCompletableFuture extends CompletableFuture<Object> {

        private final String signalName;
        // The repeatable future this backs, whose reads take deliveries; null for the one-shot behaviour.
        private final TemporalFutureValue owner;

        TemporalCompletableFuture(String signalName, TemporalFutureValue owner) {
            this.signalName = signalName;
            this.owner = owner;
        }

        // A single wait reads its future with get()
        private void takeOne() {
            if (owner != null && !isDone()) {
                owner.waits.takeOne(owner);
            }
        }

        // An alternate wait registers whenComplete on each future once all are armed.
        @Override
        public CompletableFuture<Object> whenComplete(BiConsumer<? super Object, ? super Throwable> action) {
            if (owner != null) {
                owner.waits.takeFirst();
            }
            return super.whenComplete(action);
        }

        // A multiple wait registers exceptionally on each future once all are armed.
        @Override
        public CompletableFuture<Object> exceptionally(Function<Throwable, ?> fn) {
            if (owner != null) {
                owner.waits.takeAll();
            }
            return super.exceptionally(fn);
        }

        @Override
        public Object get() throws InterruptedException, ExecutionException {
            takeOne();
            if (!isDone()) {
                WaitingEventsTracker.beginWait(signalName);
                try {
                    Workflow.await(this::isDone);
                } finally {
                    WaitingEventsTracker.endWait(signalName);
                }
            }
            return super.get();
        }

        @Override
        public Object get(long timeout, TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
            takeOne();
            if (!isDone()) {
                Workflow.await(this::isDone);
            }
            return super.get(timeout, unit);
        }

        @Override
        public Object join() {
            takeOne();
            if (!isDone()) {
                Workflow.await(this::isDone);
            }
            return super.join();
        }

        @Override
        public String toString() {
            return "TemporalCompletableFuture{signal='" + signalName + "', done=" + isDone() + "}";
        }
    }
}

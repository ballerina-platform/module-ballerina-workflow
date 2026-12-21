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

import io.temporal.workflow.Workflow;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

// Hands each wait on a run's events the next delivery; a delivery no wait takes stays queued for a later one.
// A wait arms all its futures before reading any, so the armed set since the last read is that wait's futures.
public final class EventWaitGroup {

    private final SignalAwaitWrapper signals;
    private final List<TemporalFutureValue> armed = new ArrayList<>();

    public EventWaitGroup(SignalAwaitWrapper signals) {
        this.signals = signals;
    }

    void arm(TemporalFutureValue future) {
        for (TemporalFutureValue each : armed) {
            if (each == future) {
                return;
            }
        }
        armed.add(future);
    }

    // A single wait: this event's next delivery.
    void takeOne(TemporalFutureValue future) {
        armed.clear();
        if (future.isDone()) {
            return;
        }
        List<TemporalFutureValue> group = List.of(future);
        awaitUntil(group, () -> hasDelivery(future));
        future.complete(signals.pollPending(future.signalName()));
    }

    // An alternate wait: the earliest delivery among its events; the other events keep theirs.
    // The runtime skips an error value and waits on the rest, so take the next one until a value or none is left.
    void takeFirst() {
        List<TemporalFutureValue> open = drainArmed();
        if (open.isEmpty() || open.stream().anyMatch(TemporalFutureValue::isDone)) {
            return;
        }
        TemporalFutureValue winner;
        do {
            winner = takeEarliest(open);
            open.remove(winner);
        } while (winner.tookErrorValue() && !open.isEmpty());
    }

    private TemporalFutureValue takeEarliest(List<TemporalFutureValue> open) {
        awaitUntil(open, () -> open.stream().anyMatch(this::hasDelivery));
        TemporalFutureValue winner = null;
        long earliest = Long.MAX_VALUE;
        for (TemporalFutureValue each : open) {
            SignalAwaitWrapper.SignalData next = signals.peekPending(each.signalName());
            if (next != null && (winner == null || signals.arrivalOf(next) < earliest)) {
                earliest = signals.arrivalOf(next);
                winner = each;
            }
        }
        winner.complete(signals.pollPending(winner.signalName()));
        return winner;
    }

    // A multiple wait: one delivery for each of its events.
    void takeAll() {
        List<TemporalFutureValue> group = drainArmed();
        if (group.isEmpty()) {
            return;
        }
        awaitUntil(group, () -> group.stream().allMatch(each -> each.isDone() || hasDelivery(each)));
        for (TemporalFutureValue each : group) {
            if (!each.isDone()) {
                each.complete(signals.pollPending(each.signalName()));
            }
        }
    }

    boolean hasDelivery(TemporalFutureValue future) {
        return signals.peekPending(future.signalName()) != null;
    }

    void takeIfDelivered(TemporalFutureValue future) {
        if (!future.isDone() && hasDelivery(future)) {
            future.complete(signals.pollPending(future.signalName()));
        }
    }

    private List<TemporalFutureValue> drainArmed() {
        List<TemporalFutureValue> group = new ArrayList<>(armed);
        armed.clear();
        return group;
    }

    private static void awaitUntil(List<TemporalFutureValue> group, Supplier<Boolean> ready) {
        if (ready.get()) {
            return;
        }
        // Published so diagrams show where the run is parked
        for (TemporalFutureValue each : group) {
            WaitingEventsTracker.beginWait(each.signalName());
        }
        try {
            Workflow.await(ready::get);
        } finally {
            for (TemporalFutureValue each : group) {
                WaitingEventsTracker.endWait(each.signalName());
            }
        }
    }
}

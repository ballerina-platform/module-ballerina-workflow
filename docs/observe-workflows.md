# Observe Workflows

The workflow module plugs into Ballerina's standard observability pipeline: build with
observability included, switch on metrics and tracing in `Config.toml`, and workflow
telemetry flows through the same reporters your HTTP services already use.

```toml
# Ballerina.toml
[build-options]
observabilityIncluded = true
```

## Metrics with Prometheus and Grafana

Ballerina's supported metrics reporter is Prometheus, via `ballerinax/prometheus`:

```ballerina
import ballerinax/prometheus as _;
```

```toml
# Config.toml
[ballerina.observe]
metricsEnabled = true
metricsReporter = "prometheus"
```

The reporter serves `http://localhost:9797/metrics` for Prometheus to scrape; point a
Grafana dashboard at Prometheus for graphs and alerts. Two things about how the reporter
exposes names: a counter is published with a `_value` suffix, so the queries below read
`workflow_events_total_value` in Prometheus (a summary publishes `_value`, `_mean`, `_max`
and the percentiles under the base name), and tag values are sanitised — a workflow type
`workflow-orderFlow` appears as `workflow_orderFlow`.

One counter carries every workflow lifecycle event, and logical metrics are derived from
it by tag filters:

| What you want | PromQL |
|---|---|
| Runs started | `workflow_events_total{event="started", task_kind="none"}` |
| Runs completed / failed | `workflow_events_total{event="closed", task_kind="none", outcome="success"/"failure"}` |
| Activity attempts and failures | `workflow_events_total{event="activity_executed", outcome=…}` |
| Data events delivered | `workflow_events_total{event="data_sent"}` |
| Human tasks created | `workflow_events_total{event="started", task_kind="HUMAN_TASK"}` |
| Human tasks decided, by outcome | `workflow_events_total{event="closed", task_kind="HUMAN_TASK", outcome=…}` — a rejection closes with `error_type="HUMANTASK_REJECTED"`, an expiry with `error_type="HUMANTASK_TIMEOUT"` |
| Decisions people submitted (accepted / refused) | `workflow_events_total{event="task_decided", outcome=…}` |
| Review activities decided | the same queries with `task_kind="REVIEW_ACTIVITY"` |
| Runs suspended / resumed / terminated / cancelled | `workflow_events_total{event="suspended"}`, `"resumed"`, `"terminated"`, `"cancelled"` — `outcome="failure"` with `error_type="WorkflowNotFound"` when the instance did not exist |

Durations are summaries with p50/p75/p90/p95/p99 over a five-minute window:
`workflow_duration_seconds` (run start to close — for a human task, that is its
**time to decision**, filter by `task_kind` and `task_name`) and
`workflow_activity_duration_seconds` (per attempt).

### Durable agents

A durable agent's loop is instrumented step by step, on the agent's own `workflow_type`,
so an agent dashboard is the same counter with different `event` values:

| What you want | PromQL |
|---|---|
| Thinking — model calls per agent | `workflow_events_total{event="agent_model_called", workflow_type="workflow-<agent>"}` (`activity_type` tells `llmChat` from `generate`) |
| Tool calls, by tool and outcome | `workflow_events_total{event="agent_tool_called", tool_name=…, outcome=…}` |
| Human tasks the agent created | `workflow_events_total{event="started", task_kind="HUMAN_TASK", task_name=~"<agent>\\..*"}` |
| …and how they were decided | `workflow_events_total{event="agent_task_awaited", task_name=…, outcome=…}` — `error_type` is `HUMANTASK_REJECTED` or `HUMANTASK_TIMEOUT` |
| Events received / waits that timed out | `workflow_events_total{event="agent_event_received", data_name=…, outcome=…}` — a timeout is `outcome="failure", error_type="TIMEOUT"` |
| Sleeps, and how they ended | `workflow_events_total{event="agent_slept", action="completed"/"interrupted"}` |
| Gated tools a person reviewed | `workflow_events_total{event="agent_tool_reviewed", tool_name=…, action=…}` |

Every step also lands in `workflow_agent_step_duration_seconds` (same percentiles, on the
engine's clock, tagged with the step's `event`, `tool_name`, `data_name`, `task_name` and
`outcome`): filter `event="agent_task_awaited"` for **creation-to-completion time** of the
tasks an agent hands to people, `event="agent_event_received"` for how long it waited on
each event, `event="agent_model_called"` for model latency as the loop saw it (retries
included). Token counts are not on these metrics — `ballerina/ai`'s own `ai.observe` spans
record them from inside the `llmChat` activity when tracing is on.

Every metric also carries the identity tags `module="workflow"`, `type` (`client` or
`worker`), `remote_url`, `task_queue`, `host`, and `icp.runtimeId` — the identity a
deployment registers with `observe:addTag("icp.runtimeId", …)`, read once at the first
increment and held for the life of the process. Every increment carries the same label
keys — a dimension that does not apply holds `none`, so `sum by (...)` never splits a
series.

## Traces with Jaeger

Tracing answers *what happened to one run*. Every instance owns a trace, and the trace's ID
is derived from the instance ID — so calls that never meet agree on it without passing a
context. In it are the calls an application makes about the run (starting it, sending it
data, waiting for its result, deciding one of its tasks — that last one tagged with who
decided and in which roles) and the run's own execution: the run itself, each activity
attempt, each data event it receives and, for a durable agent, each model call, tool call,
event wait, sleep and human-task wait, on whichever worker they run and across restarts. A
task child or a child workflow belongs to the trace of the run that started it.

The request that made each call is not lost: every client span carries a **link** to the
caller's own span, which a tracing UI follows back to the request trace.

Spans leave the process over OTLP, through the distribution's own `ballerina/otel` provider:

```ballerina
import ballerina/otel as _;
```

```toml
# Config.toml
[ballerina.observe]
tracingEnabled = true
tracingProvider = "otel"

[ballerina.otel]
tracesEndpoint = "http://localhost:4317"

[ballerina.otel.tracesResourceAttributes]
"service.name" = "claims"    # the name your spans are listed under
```

Any OTLP collector accepts them; [Jaeger](https://www.jaegertracing.io) is a good one to read
them with. (`ballerinax/jaeger` also speaks OTLP, but the exporter it bundles predates the
OpenTelemetry the distribution now carries.)

Run Jaeger locally (it accepts the OTLP traffic the provider sends on 4317) and open the
UI at `http://localhost:16686`:

```shell
docker run -d --name jaeger \
    -p 16686:16686 -p 4317:4317 -p 4318:4318 \
    jaegertracing/all-in-one:1.60
```

In the UI, pick the service your integration publishes under and search by the tag
`workflow.instance.id`: one trace comes back, and it holds both sides of the run — the client
spans (`start_workflow`, `send_data`, `complete_human_task`, …, tagged `type="client"`) and
the execution spans (`workflow <type>`, `activity <type>`, `execute_tool <tool>`, …, tagged
`type="worker"`), days of it if that is how long the run took. Follow a client span's link to
reach the request that made the call; search by `user.id` for every decision one person made.

A durable agent's step spans follow the OpenTelemetry GenAI conventions where one applies, so a GenAI trace
viewer can list them beside the model calls:

| Agent step | Span name | `gen_ai.operation.name` | Named by |
|---|---|---|---|
| Tool call (function tool or activity) | `execute_tool <tool>` | `execute_tool` | `gen_ai.tool.name` |
| Review of a tool call (approval gate, or raised by a failure) | `agent.tool_review <tool>` | `request_human_approval` | `gen_ai.tool.name` |
| Human task wait | `agent.task_wait <task>` | `wait_for_human_task` | `workflow.task.name` |
| Event wait | `agent.event_wait <event>` | `wait_for_event` | `workflow.data.name` |
| Sleep | `agent.sleep` | `wait_for_timer` | |
| Model call | `agent.model_call <activity>` | none | `workflow.activity.type` |

- A tool call follows the specification's execute-tool span: `gen_ai.tool.name`, `gen_ai.tool.type`
  (`function`), `gen_ai.tool.call.id` when the model gave one, and, when activity content is captured,
  `gen_ai.tool.call.arguments` and `gen_ai.tool.call.result`.
- The recorded arguments are what the tool received: a function tool's own arguments, and a reviewer's
  edited input when a review reran the call with it.
- A step is the parent of the work it did: each attempt of a tool or model call is an `activity <type>`
  span under the step's span, numbered by `workflow.activity.attempt`, so automatic retries stay inside it.
- A review carries `workflow.review.trigger` = `on_failure` when a failed tool call raised it, and the
  reviewer's decision as `workflow.task.action`. It names the tool and the tool call it belongs to, and a
  review a failure raised is a child of that tool call's span.
- A review that times out or fails is an error span with `error.type` `REVIEW_TIMEOUT` or `REVIEW_FAILED`
  and no `workflow.task.action`, since no reviewer decided. This holds for an approval gate and for a
  review a failure raised; for a gate, the `agent_tool_reviewed` metric counts it as a failure too.
- A wait ends on something outside the agent (a person, an event, a timer), so it is not a tool execution
  and carries no `gen_ai.tool.*` attribute.
- A model call carries no operation name: the model provider records its own `chat` span inside the activity.

`execute_tool` is from the OpenTelemetry specification, which names no operation for an approval or a wait.
`request_human_approval` is the `ballerina/ai` name for a pause on a person's decision, and the three
`wait_for_*` names are this module's own.

The trace's top spans name a parent that is never recorded — the anchor the instance ID
derives — so a UI shows them as roots. A refused decision, or a refused administrator's act
(`administer_task`), joins the run's trace whenever the runtime found the task at all: the
refusal names the owning run, whether the caller lacked a role, the payload was the wrong shape,
the task had already closed, or it belongs to another integration. A call with no run to anchor
on — a task the runtime could not find, or a start that failed before it was given an instance
ID — stays in its caller's own trace instead.

A span the worker opened is lost if the run leaves that worker before the step ends — a run
that survives a restart shows a `workflow.closed` marker instead of one long `workflow` span,
and the metrics still count every step.

By default every trace is reported (the sampler is `parentbased_always_on`); for production
volumes configure sampling under `[ballerina.otel]` (`tracesSampler`, `tracesSamplerArg`).
The derived anchor counts as a sampled parent, so a `parentbased_*` sampler keeps every
workflow span; `traceidratio` samples whole instances, since the trace ID is the instance's. Spans are exported
in batches (`tracesMaxExportBatchSize`, `tracesExporterTimeoutMillis`): a service keeps
flushing as it runs, but a short-lived program should stay up a few seconds past its last
operation or its final batch may never leave the process.

## Log-based metrics and the audit stream

Platforms that build metrics from log records instead of scrapes (such as the WSO2
Integration Control Plane) can index the module's structured samples — one record per
workflow event under `logger="workflow-metrics"`, the control operations and the agent
steps included (`agent.model_called`, `agent.tool_called`, …, with the same fields as the
registry tags) — and the human-decision **audit entries**, which are ordinary
`ballerina/log` output written whether or not any observability is enabled.

The samples carry `icp.runtimeId` only when the integration is built with observability
enabled (`--observability-included`, and metrics, tracing or metrics-logs on): the tag
lives in the observability layer, and `observe:addTag` stores nothing when that layer is
off. The samples are published when metrics or metrics logs are enabled, or when
`publishMetricSamples = true` is set explicitly.

See the proposal in
[`proposals/observability-integration.md`](proposals/observability-integration.md) for the
full vocabulary and the content-capture switches.

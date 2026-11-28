# Rotation browser diagnostics

Focused slice #347, follow-up to [#328](https://github.com/JordyNicholas/Keynest/issues/328). The `ROTATION_GENERATE_VALUE_TIMEOUT` marker has occurred on earlier main/design-only revisions and again in #346's first final-source run. A failed-job-only retry on unchanged source passed all four origin/motion journeys. The cause remains unverified; the maintainer's focused manual walkthrough did not reproduce a visible defect.

Generation in this routed page runs locally in the browser after loading the selected policy. A generic value timeout cannot distinguish a missed action, a closed/hidden page, unavailable controls or a transient local error that disappeared before the timeout. Do not infer an API failure or alter password generation from that marker alone.

The disposable browser driver installs a short-lived observer immediately before its existing Generate replacement click. It retains only whether a trusted click reached that button and whether the rotation page displayed an error. A MutationObserver records the latter as a boolean while it is visible, so normal error dismissal does not erase that observation. At the existing value timeout it reads fixed booleans about the route, field, expected length, disclosure and policy-loading element. It never reads/returns error text, a policy response, DOM serialization or a generated password for diagnostics. Listeners and the page-local probe are removed in a finally block, or destroyed with a closed page.

The emitted marker is `ROTATION_GENERATE_VALUE_<category>_TIMEOUT` for a timeout; the existing outer error classification is retained for other failures.

| Category | Observation; not a root-cause conclusion |
| --- | --- |
| `ROUTE_MISSING` | Rotation route/form no longer present |
| `PAGE_HIDDEN` | Browser reports the document hidden |
| `INPUT_MISSING` | Replacement input absent |
| `EXPECTED_VALUE_OBSERVED_AFTER_TIMEOUT` | Expected-length value present when the subsequent diagnostic sampled it |
| `LOCAL_ERROR_OBSERVED` | Rotation error UI was observed, including before dismissal |
| `POLICY_LOADING` | Policy-loading element present at the sample |
| `GENERATOR_CLOSED` | Disclosure closed |
| `ACTION_NOT_OBSERVED` | No trusted click observed reaching the current generator button |
| `UNEXPECTED_VALUE_LENGTH` | A value exists but its length differs from the unchanged expected twenty characters |
| `ACTION_WITHOUT_VALUE` | Trusted action observed, no value or more specific state observed |
| `STATE_UNAVAILABLE` | Page could not be sampled; no exception payload emitted |

Category precedence is explicit: route/visibility/input, then expected value, observed error, loading/disclosure/action and unexpected/absent value. Several conditions can coexist. Sampling can miss states, and instrumentation can affect timing. A missing observation is not proof an event never happened. A passing run neither reproduces nor repairs #328.

The original click, expected length, fifteen-second default wait, save/reveal/file assertions and lack of action retry remain. No production Angular/API/generator/policy/session code changes. Synthetic diagnostic controls run through a separate isolated Chrome page before production-build probes; they exercise trusted versus scripted clicks, transient error retention, expected/wrong/empty values, missing route/input and cleanup. Node controls pin the fixed vocabulary and check that unexpected private fields/truthy strings or page errors cannot become emitted output. These controls test diagnostics, not reproduction of the application failure.

Capture exact source, run, topology/motion and fixed marker on the next failure. Preserve the original attempt before any justified rerun; never loop retries until green or increase timeouts to hide the event. Keep #328 open until runtime evidence establishes a cause and a separately reviewed correction passes. Rollback removes only the observer/helper and its controls, returning the value failure to the earlier generic marker while retaining all lifecycle assertions. No real mailbox, deployment, release or H1/T01/M1 acceptance follows from these tests.

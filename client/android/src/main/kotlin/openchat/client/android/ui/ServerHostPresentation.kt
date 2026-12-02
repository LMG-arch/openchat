package openchat.client.android.ui

import openchat.client.android.mode.ServerHostFacts

/**
 * Single derivation from [AppState] to the phone-server facts page (AC-24 / D-A-484).
 *
 * Both the UI call site and unit tests go through this function, so the
 * "state -> facts" step is covered by tests instead of being re-implemented by
 * each test. The source-level wiring guard in `ServerHostPresentationWiringTest`
 * additionally pins the call site to this helper.
 */
internal fun serverHostFactsFor(state: AppState): ServerHostFacts =
    ServerHostFacts.of(
        plan = state.runModePlan,
        running = state.localServerRunning,
    )

package openchat.client.android.ui

import openchat.client.android.mode.ModeInitStatus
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

/**
 * D-A-489: the phone-server page's "运行状态" must not keep claiming READY after the
 * service stopped outside this view model (notification STOP / abnormal stop). The
 * live fact already retracts the address; this keeps the status line consistent with
 * it. A genuine FAILED or in-progress STARTING status is preserved as-is, and plans
 * that start no local server keep the plain mode-init label.
 */
internal fun serverRunStatusFor(state: AppState): String =
    if (
        state.runModePlan.startsLocalServer &&
        !state.localServerRunning &&
        state.modeInit == ModeInitStatus.READY
    ) {
        "未运行"
    } else {
        state.modeInit.label
    }

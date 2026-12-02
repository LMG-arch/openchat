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
 *
 * D-A-491: the same authority applies in the other direction. D-A-487 keeps the live
 * fact true when the loopback probe fails only at the HTTP layer, so a confirmed
 * listener can coexist with `modeInit = FAILED`. The status row must then report the
 * listener as ready instead of pairing "启动失败" with a live listening address; the
 * probe failure stays visible through `modeMessage`.
 *
 * D-A-492: the live fact is the top authority for every non-READY mode-init value.
 * SERVER_ONLY never runs the loopback probe, so its `modeInit` stays STARTING even
 * after the service reports a bound socket; a cold start can even leave IDLE behind a
 * live listener. Reporting "初始化中"/"未初始化" next to a named listening address is
 * the same contradiction D-A-491 removed for FAILED, so a confirmed listener always
 * reports READY. The plan guard mirrors [serverHostFactsFor]: a client-only plan names
 * no listener, so its status must not claim a running one either.
 */
internal fun serverRunStatusFor(state: AppState): String = when {
    state.runModePlan.startsLocalServer && state.localServerRunning ->
        ModeInitStatus.READY.label
    state.runModePlan.startsLocalServer &&
        !state.localServerRunning &&
        state.modeInit == ModeInitStatus.READY -> "未运行"
    else -> state.modeInit.label
}

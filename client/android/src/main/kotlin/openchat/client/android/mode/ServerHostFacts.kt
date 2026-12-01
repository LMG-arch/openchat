package openchat.client.android.mode

/**
 * What the phone-server management page may state without lying (AC-24).
 *
 * The facts are derived only from the last confirmed run-mode plan — never from the
 * fact that a start was requested. A plan that starts no local server (client-only
 * selection, or an explicit stop that fell back to client-only) must not display a
 * listening address or a reachability scope: nothing is bound, so any address would
 * be a false running-state claim (D-A-473 / D-A-475 same family).
 */
data class ServerHostFacts(
    val listeningAddress: String,
    val reach: String,
) {
    companion object {
        const val NOT_LISTENING = "未监听任何端口（当前为仅客户端模式）"
        const val NOT_REACHABLE = "不对外开放：当前为仅客户端模式"

        fun of(plan: RunModePlan, port: Int = LoopbackEndpoint.DEFAULT_PORT): ServerHostFacts {
            if (!plan.startsLocalServer) {
                return ServerHostFacts(listeningAddress = NOT_LISTENING, reach = NOT_REACHABLE)
            }
            val bindHost = plan.bindHost ?: LoopbackEndpoint.HOST
            val reach = if (bindHost == WILDCARD_HOST) {
                "局域网可达（需同一网络）"
            } else {
                "仅本机回环 ${LoopbackEndpoint.HOST}"
            }
            return ServerHostFacts(listeningAddress = "$bindHost:$port", reach = reach)
        }
    }
}

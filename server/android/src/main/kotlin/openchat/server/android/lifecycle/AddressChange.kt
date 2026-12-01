package openchat.server.android.lifecycle

/** Current device network view: what the server is bound to and which local addresses exist now. */
data class NetworkSnapshot(
    val bound: ServerAddress?,
    val localAddresses: Set<String>,
)

sealed interface AddressNotice {
    data object None : AddressNotice

    /** The bound interface went away. [candidates] are other local addresses the user may switch to. */
    data class Changed(
        val previous: ServerAddress,
        val candidates: List<String>,
        val message: String,
    ) : AddressNotice
}

/**
 * Detects that the server's bound address disappeared (Wi-Fi change, hotspot off).
 * A change notice is informational: the server keeps its stable identity, only the
 * reachable address differs.
 */
object AddressChangeDetector {
    private val WILDCARD_HOSTS = setOf("0.0.0.0", "::", "[::]", "*")

    fun evaluate(previous: ServerAddress?, snapshot: NetworkSnapshot): AddressNotice {
        val bound = previous ?: snapshot.bound ?: return AddressNotice.None
        if (isInterfaceAgnostic(bound.host)) return AddressNotice.None
        if (snapshot.localAddresses.contains(bound.host)) return AddressNotice.None

        val candidates = snapshot.localAddresses
            .filterNot { isInterfaceAgnostic(it) || it.startsWith("127.") || it == "::1" }
            .sorted()
        val message = if (candidates.isEmpty()) {
            "网络地址 ${bound.display} 已不可用，当前没有可用的局域网地址；服务器身份不变，接入网络后可继续访问"
        } else {
            "网络地址 ${bound.display} 已不可用，可改用 ${candidates.joinToString(" 或 ")}；服务器身份不变"
        }
        return AddressNotice.Changed(bound, candidates, message)
    }

    private fun isInterfaceAgnostic(host: String): Boolean =
        host in WILDCARD_HOSTS || host == "localhost" || host.startsWith("127.") || host == "::1"
}

/**
 * The notification subtext implied by one evaluation (D-A-456).
 *
 * [AddressNotice.None] must yield `null` so a previously shown notice is cleared: the
 * service previously only ever assigned on [AddressNotice.Changed], so the ongoing
 * notification kept claiming the old address was unavailable after the interface came
 * back on the same address.
 */
fun AddressNotice.notificationText(): String? = when (this) {
    AddressNotice.None -> null
    is AddressNotice.Changed -> message
}

/**
 * The address notice a start command begins with (D-A-456).
 *
 * Only a previous FAILED run contributes an error. Anything else starts with no notice,
 * so a message left by an earlier command in the same process cannot describe an address
 * this run never bound (for example after the user restarts on a wildcard binding).
 */
fun startAddressNotice(restored: ServerLifecycleState): String? =
    restored.lastError.takeIf { restored.phase == ServerPhase.FAILED }

/**
 * The address notice after one network evaluation for [phase] (D-A-460).
 *
 * Network callbacks may rewrite the notice only while a run is live (STARTING/RUNNING):
 * that is when the subtext describes whether the bound address is still reachable, and
 * [AddressNotice.None] must clear it once the interface recovers (D-A-456). In FAILED the
 * subtext is the failure reason from [startAddressNotice]; a callback fires with
 * `bound == null` in that phase, evaluates to [AddressNotice.None], and would otherwise
 * erase the only explanation of why the server stopped.
 */
fun nextAddressNotice(
    phase: ServerPhase,
    current: String?,
    evaluated: AddressNotice,
): String? = when (phase) {
    ServerPhase.STARTING, ServerPhase.RUNNING -> evaluated.notificationText()
    ServerPhase.STOPPED, ServerPhase.STOPPING, ServerPhase.FAILED -> current
}

/**
 * The address notice after a successful bind (D-A-462).
 *
 * A notice obtained from [startAddressNotice] explains why the previous attempt failed.
 * Once this run has bound its address that message no longer describes the live server,
 * so it must be dropped even before any network callback arrives; otherwise the RUNNING
 * notification keeps claiming, for example, that the port is in use. Live notices are
 * still produced and cleared by [nextAddressNotice].
 */
@Suppress("UNUSED_PARAMETER")
fun startedAddressNotice(previous: String?): String? = null

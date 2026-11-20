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

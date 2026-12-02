package openchat.server.android.lifecycle

/**
 * Thread-safe holder for the notification subtext (D-A-515).
 *
 * The foreground service writes the notice from the main thread (`handleStart` /
 * `enterFailed`) while the default-network callback thread rewrites it from
 * `refreshNetwork()` with `nextAddressNotice(phase, current = value, ...)`. With a plain
 * `var` that read-transform-write was not atomic: a callback that read the old value could
 * store its result after the main thread had published a failure reason, silently erasing
 * the only explanation of why the server stopped (D-A-460 promises it survives callbacks).
 *
 * Every mutation therefore runs under one monitor, so a transform always sees and stores
 * the latest notice. [value] is a single volatile read and needs no lock.
 */
class AddressNoticeHolder(initial: String? = null) {
    @Volatile
    private var current: String? = initial

    val value: String? get() = current

    /** Applies [transform] to the latest value and stores the result atomically. */
    @Synchronized
    fun update(transform: (String?) -> String?): String? {
        val next = transform(current)
        current = next
        return next
    }

    /** Replaces the notice atomically. */
    @Synchronized
    fun set(notice: String?) {
        current = notice
    }
}

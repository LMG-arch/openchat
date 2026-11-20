package openchat.client.android

/**
 * Contract the packaging module's Application implements so the client library's
 * Entry activity ([MainActivity]) can reach the shared [AppContainer] without the
 * client module depending on :app:android (the dependency direction is one-way:
 * :app:android -> :client:android, plan 3.3).
 */
interface OpenchatHost {
    val container: AppContainer
}

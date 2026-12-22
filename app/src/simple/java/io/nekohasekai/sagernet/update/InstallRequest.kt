package io.nekohasekai.sagernet.update

/** Only a fresh action or the saved permission round trip can authorize an install. */
internal data class InstallRequest(val key: String, val cacheOnly: Boolean, val notification: Boolean) {
    companion object {
        fun resolve(
            fromHistory: Boolean, recreated: Boolean, pending: String?, pendingLocal: Boolean,
            ready: String?, manual: String?,
        ): InstallRequest? = when {
            fromHistory -> null
            recreated -> pending?.let { InstallRequest(it, pendingLocal, false) }
            ready != null -> InstallRequest(ready, true, manual == null)
            manual != null -> InstallRequest(manual, false, false)
            else -> null
        }
    }
}

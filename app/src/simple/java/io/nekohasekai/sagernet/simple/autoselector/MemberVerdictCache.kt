package io.nekohasekai.sagernet.simple.autoselector

import java.security.MessageDigest

/**
 * Crown (touch point 36, #125): the core's verdicts on auto-selector members (SettingsMapper.CoreMemberCheck), so a
 * reconnect checks only the members that are new or changed. The key is the check's kind and the exact compact JSON
 * the core is given, so every field of the built member and every global setting the build reads is in it; a profile
 * id never is. In memory only: the core check runs in :bg, a new process (a new ThroneCore comes with the APK) starts
 * cold, and a cold cache only means the core checks everything again.
 */
class MemberVerdictCache(private val capacity: Int = CAPACITY) {

    /** A kept verdict: [error] null = the core accepted the config, else the core's message. */
    class Verdict(@JvmField val error: String?)

    // Access order: the least recently used verdict goes first once [capacity] is reached.
    private val verdicts = object : LinkedHashMap<String, Verdict>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Verdict>): Boolean = size > capacity
    }

    /**
     * The verdict on [config] of [kind] (null = valid, else the core's message), taken from the cache or from [check],
     * whose answer is then kept. A config that names a file is always checked: the file can change under the same JSON.
     * Safe from several threads; two threads missing the same key both run [check].
     */
    fun verdict(kind: String, config: String, check: () -> String?): String? {
        if (!cacheable(config)) return check()
        val key = key(kind, config)
        synchronized(verdicts) { verdicts[key] }?.let { return it.error }
        val error = check()
        synchronized(verdicts) { verdicts[key] = Verdict(error) }
        return error
    }

    /** The kept verdict on [config] of [kind], or null when the core has to be asked. */
    fun cached(kind: String, config: String): Verdict? =
        if (cacheable(config)) synchronized(verdicts) { verdicts[key(kind, config)] } else null

    val size: Int get() = synchronized(verdicts) { verdicts.size }

    companion object {
        /** Several thousand members: the pool cap of an auto-selector is 3000 (AutoSelector.POOL_CAP). */
        const val CAPACITY = 4096

        const val KIND_SINGBOX = "singbox"
        const val KIND_XRAY = "xray"

        // A string value under a key ending in `_path` (sing-box TLS certificate, client key, ECH config) or `file`
        // (Xray certificateFile / keyFile): the core opens that file when it checks the config. Any case: Go matches
        // JSON keys to fields regardless of case. `..._profile` names no file.
        private val FILE_VALUE = Regex("(_path|(?<!pro)file)\":\"", RegexOption.IGNORE_CASE)

        /** Whether a verdict on [config] may be kept: it names no file the core reads. */
        fun cacheable(config: String): Boolean = !FILE_VALUE.containsMatchIn(config)

        /** SHA-256 of the kind and the config: a key of fixed size, whatever the size of a custom Xray config. */
        fun key(kind: String, config: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(kind.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(config.toByteArray(Charsets.UTF_8))
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

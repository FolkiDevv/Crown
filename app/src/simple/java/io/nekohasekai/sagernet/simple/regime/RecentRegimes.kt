package io.nekohasekai.sagernet.simple.regime

/**
 * The verdicts of the last few physical networks (DataStore `simple_regime_recent`, written with every verdict
 * RegimeStore stores): a network the device comes back to gets its verdict at once and a check to confirm it
 * (traffic-modes «Результат проверки относится только к своей сети»). Newest first, at most [SIZE] networks, each
 * `regime@network@unix ms` and separated by `;`. A network handle is only unique within one boot, so entries written
 * before the current boot never count. Pure Kotlin, covered by JVM unit tests.
 */
object RecentRegimes {

    const val SIZE = 4

    /** How long a verdict is taken without a check of its own. */
    const val MAX_AGE_MS = 30 * 60_000L

    data class Entry(val regime: Regime, val network: Long, val atMs: Long)

    /** The entries of [text], newest first; damaged ones are left out. */
    fun parse(text: String?): List<Entry> = text.orEmpty().split(';').mapNotNull { item ->
        val parts = item.split('@')
        if (parts.size != 3) return@mapNotNull null
        val regime = Regime.of(parts[0]) ?: return@mapNotNull null
        if (regime == Regime.NO_INTERNET) return@mapNotNull null
        val network = parts[1].toLongOrNull() ?: return@mapNotNull null
        val at = parts[2].toLongOrNull() ?: return@mapNotNull null
        Entry(regime, network, at)
    }

    fun encode(entries: List<Entry>): String = entries.joinToString(";") { "${it.regime.key}@${it.network}@${it.atMs}" }

    /** [text] with [regime] found in [network] at [nowMs] in front; an older entry of the same network goes. */
    fun add(text: String?, regime: Regime, network: Long, nowMs: Long): String {
        val kept = parse(text).filter { it.network != network }
        return encode((listOf(Entry(regime, network, nowMs)) + kept).take(SIZE))
    }

    /**
     * The verdict of [network] in [text] if it was found in this boot ([bootMs], unix ms) no more than [MAX_AGE_MS]
     * before [nowMs]; null otherwise.
     */
    fun find(text: String?, network: Long, nowMs: Long, bootMs: Long): Entry? =
        parse(text).firstOrNull { it.network == network }
            ?.takeIf { it.atMs >= bootMs && it.atMs <= nowMs && nowMs - it.atMs <= MAX_AGE_MS }
}

package io.nekohasekai.sagernet.simple.servers

import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorProfiles
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.simple.modes.WhitelistKeywords
import io.nekohasekai.sagernet.simple.subs.SubscriptionState
import java.util.regex.Pattern

/**
 * Reads the groups and servers «Серверы» shows from the database (blocking: call it off the main thread). Auto-selectors
 * are left out (the simple interface has its own «Авто»), and so are archived groups. A subscription's placeholders
 * are marked ([SubscriptionState.isPlaceholder]): the list leaves them out.
 */
object ServerCatalog {

    class Snapshot(val groups: List<ProxyGroup>, val entries: List<GroupEntry>, val servers: List<ServerEntry>)

    /**
     * [detecting]: servers whose exit IP check runs now; [unnamed] stands in for a server without a name (its address
     * is technical detail the simple interface does not show). A delay measured before [cutoff] (epoch seconds,
     * [LatencyFreshness]) reads as not tested.
     */
    fun load(keywords: List<String>, detecting: Set<Long>, unnamed: String, cutoff: Long): Snapshot {
        val whitelist = whitelistPattern(keywords)
        val groups = GroupRepo.all().filter { !it.archive }
        val entries = groups.map { GroupEntry(it.id, it.displayName(), it.isSubscription) }
        val servers = groups.flatMap { group ->
            SagerDatabase.proxyDao.getByGroup(group.id).filter { it.type != AutoSelectorProfiles.TYPE }.map { profile ->
                val name = nameOf(profile, unnamed)
                ServerEntry(
                    id = profile.id,
                    groupId = group.id,
                    name = name,
                    latency = LatencyFreshness.shown(profile.latency, profile.latencyAt, cutoff),
                    country = CountryFromName.resolve(nameOf(profile), profile.testCountry, profile.id in detecting),
                    whitelist = whitelist.matcher(nameOf(profile)).find(),
                    placeholder = group.isSubscription && SubscriptionState.isPlaceholder(profile),
                    testedAt = profile.latencyAt,
                )
            }
        }
        return Snapshot(groups, entries, servers)
    }

    /**
     * The names of [choice]'s servers as the auto-selector matches them (the outbound's display name): the servers of
     * that subscription in that country, none for whitelists.
     */
    fun countryMembers(choice: CountryChoice, keywords: List<String>): List<String> {
        val whitelist = whitelistPattern(keywords)
        val (chosen, others) = SagerDatabase.proxyDao.getByGroup(choice.groupId)
            .filter { it.type != AutoSelectorProfiles.TYPE }
            // A placeholder is never chosen, but a name it shares is not a name of the country alone.
            .partition {
                !SubscriptionState.isPlaceholder(it) &&
                    !whitelist.matcher(nameOf(it)).find() &&
                    CountryFromName.resolve(nameOf(it), it.testCountry).code == choice.code
            }
        // The selector tells its members apart by name only: a name another server of the group (another country, a
        // server for whitelists) also has would let that server in, so such names are left out.
        return ServerList.exclusiveNames(chosen.map { it.outbound.displayName() }, others.map { it.outbound.displayName() })
    }

    /** The name the user gave the server, "" when none. */
    private fun nameOf(profile: ProxyEntity): String = profile.outbound.name.trim()

    /** The name as the simple interface shows it: tidied, [unnamed] for none (never the address). */
    fun nameOf(profile: ProxyEntity, unnamed: String): String = CountryFromName.tidy(profile.outbound.name).ifEmpty { unnamed }

    private fun whitelistPattern(keywords: List<String>): Pattern =
        Pattern.compile(WhitelistKeywords.regex(keywords), WhitelistKeywords.FLAGS)
}

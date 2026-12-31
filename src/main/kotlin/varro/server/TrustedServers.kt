package varro.server

/** Servers the user chose to always connect to in this workspace. Port of `trusted-servers.ts`. */
internal class TrustedServers(private val read: () -> List<String>, private val write: (List<String>) -> Unit) {
    @Synchronized fun has(url: String, account: ServerAccount): Boolean = entry(url, account)?.let { it in read() } == true

    @Synchronized fun remember(url: String, account: ServerAccount) {
        val entry = entry(url, account) ?: return
        val saved = read()
        if (entry !in saved) write(saved + entry)
    }

    @Synchronized fun clear() = write(emptyList())

    /** Leaves out the process, so a restarted server stays trusted but one with a different owner does not. */
    private fun entry(url: String, account: ServerAccount): String? = when (account.kind) {
        ServerAccount.Kind.UNKNOWN -> "$url unknown".takeUnless { account.timedOut }
        ServerAccount.Kind.DIFFERENT_USER -> account.accountId?.let { "$url account:$it" }
        ServerAccount.Kind.SAME_USER -> null
    }
}

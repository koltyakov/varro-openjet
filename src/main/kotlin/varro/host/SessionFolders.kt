package varro.host

/** IDE views of a verified conversation folder. Failures reach the chat that asked. */
interface SessionFolders {
    fun openTerminal(directory: String)
    fun showFiles(directory: String)
    /** Opens the folder's uncommitted Git changes. */
    fun showChanges(directory: String)
    fun closeFiles(directory: String)

    /** For proxies without an IDE surface. */
    object Unavailable : SessionFolders {
        override fun openTerminal(directory: String): Unit = error("Terminals are unavailable")
        override fun showFiles(directory: String): Unit = error("Worktree files are unavailable")
        override fun showChanges(directory: String): Unit = error("Worktree changes are unavailable")
        override fun closeFiles(directory: String) = Unit
    }
}

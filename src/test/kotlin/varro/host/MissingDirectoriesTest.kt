package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MissingDirectoriesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `a removed folder is skipped until the retry time or until it exists again on a shared disk`() {
        var now = 0L
        val directories = MissingDirectories { now }
        val path = temporary.root.resolve("tree")
        assertFalse(directories.isMissing(path.path, true))
        directories.mark(path.path)
        assertTrue(directories.isMissing(path.path, true) && directories.isMissing("${path.path}/", false))
        assertTrue(path.mkdir())
        // The same path on another computer's disk proves nothing.
        assertTrue(directories.isMissing(path.path, false))
        assertFalse(directories.isMissing(path.path, true))
        assertFalse("Asking again forgets the mark", directories.isMissing(path.path, false))

        directories.mark(path.path)
        now = MissingDirectories.RETRY_MS - 1
        assertTrue(directories.isMissing(path.path, false))
        now++
        assertFalse(directories.isMissing(path.path, false))
    }
}

package varro.store

import java.nio.file.Path

/** State shared with every Varro host of this OS user. Port of upstream `varro-state-paths.ts`. */
internal object VarroStateDirectory {
    fun resolve(kind: String, environment: Map<String, String> = System.getenv(), home: Path = Path.of(System.getProperty("user.home")),
        os: String = System.getProperty("os.name")): Path {
        // Test hosts must not read or write a production editor's state.
        environment["VARRO_TEST_STATE_ROOT"]?.takeIf { it.isNotBlank() }?.let {
            val root = Path.of(it)
            require(root.isAbsolute) { "VARRO_TEST_STATE_ROOT must be absolute" }
            return root.resolve(kind)
        }
        fun absolute(name: String) = environment[name]?.takeIf { it.isNotBlank() }?.let(Path::of)?.takeIf { it.isAbsolute }
        val root = when {
            os.lowercase().contains("mac") -> home.resolve("Library/Application Support/Varro")
            os.lowercase().contains("windows") -> (absolute("LOCALAPPDATA") ?: home.resolve("AppData/Local")).resolve("Varro")
            else -> (absolute("XDG_STATE_HOME") ?: home.resolve(".local/state")).resolve("varro")
        }
        return root.resolve(kind)
    }
}

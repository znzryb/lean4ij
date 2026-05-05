package lean4ij.project

import com.google.gson.Gson
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.Json
import lean4ij.setting.Lean4Settings
import lean4ij.util.fromJson
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path

data class GitHubTag(val name: String)

@Service(Service.Level.PROJECT)
class ElanService {

    val elanHomePath = Path.of(System.getProperty("user.home"), ".elan")
    val elanBinPath = elanHomePath.resolve("bin")
    val elanPath = elanBinPath.resolve("elan")

    fun getDefaultLakePath(): Path {
        val elanBinPath = Path.of(System.getProperty("user.home"), ".elan", "bin")
        return elanBinPath.resolve("lake")
    }
    fun getDefaultElanPath(): Path {
        val elanBinPath = Path.of(System.getProperty("user.home"), ".elan", "bin")
        return elanBinPath.resolve("elan")
    }

    /**
     * All versions are extracted locally from the lean4 repo with the following shell command:
     * ```
     * git --no-pager tag|grep v4|python -c 'import sys; print("".join(sorted(sys.stdin,key=lambda x:tuple(map(int,x.replace("v","").replace("-rc", ".").replace("-m", ".").split("."))), reverse=True)))'
     * ```
     * TODO maybe it can fetch locally or update in the pipeline
     * A curl version of this using the github api is
     * curl https://api.github.com/repos/leanprover/lean4/tags |grep name|awk '{print $2}'
     */
    fun toolchains(includeRemote: Boolean): List<String> {
        return javaClass.classLoader.getResource("toolchains.txt").readText().split("\n")
    }

    /**
     * Fetching all versions from https://api.github.com/repos/leanprover/lean4/tags
     */
    fun toolchainsFromGithub(proxy: Proxy? = null): List<String> {
        return getGitHubTags("leanprover", "lean4", proxy)
    }

    /**
     * The method here is using the GitHub API to fetch the tags of a repository
     * and then return the names of the tags.
     *
     * The method is from standard library and avoids relying on third party libraries
     */
    fun getGitHubTags(owner: String, repo: String, proxy: Proxy?): List<String> {
        val url = URL("https://api.github.com/repos/$owner/$repo/tags")
        val connection = (if (proxy != null) {
            url.openConnection(proxy)
        } else {
            url.openConnection()
        }) as HttpURLConnection

        try {
            connection.apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36")
                connectTimeout = 5000
                readTimeout = 5000
            }

            return when (connection.responseCode) {
                in 200..299 -> {
                    val response = connection.inputStream.bufferedReader().use { it.readText() }
                    Gson().fromJson<List<GitHubTag>>(response).map { it.name }
                }
                else -> throw Exception("HTTP Error ${connection.responseCode}: ${connection.responseMessage}")
            }
        } catch (e: Exception) {
            throw e;
        } finally {
            connection.disconnect()
        }
    }


    fun commandForRunningElan(arguments: String, project: Project, environment: Map<String, String>) : GeneralCommandLine {
        val command = mutableListOf(elanPath.toString())
        // TODO what if it's empty?
        if (arguments.isNotEmpty()) {
            // TODO DRY this
            command.addAll(arguments.split(Regex("\\s+")))
        }
        return GeneralCommandLine(*command.toTypedArray()).apply {
            this.workDirectory = Path.of(project.basePath!!).toFile()
            this.environment.putAll(environment)
        }
    }

}

/**
 * TODO this is project level service
 *      there should be a global service similar for system level elan/lake
 */
@Service(Service.Level.PROJECT)
class ToolchainService(val project: Project) {
    // set to true when the toolchain could not properly be
    // initialized
    var toolChainPath: Path? = null
    var lakePath:  Path? = null
    var leanPath: Path? = null

    // This is for creating new project
    var defaultLakePath: Path? = null
    var defaultElanPath: Path? = null

    companion object {
        // TODO DRY this with the above elan service
        private val ARGUMENT_SEPARATOR = Regex("\\s+")
        const val TOOLCHAIN_FILE_NAME = "lean-toolchain"

        /**
         * Returns the lean-toolchain path used by this project. First tries the project root.
         * If absent, falls back to the configured central playground path (loose-file mode).
         * Caller should still check `.toFile().isFile` on the returned path.
         */
        fun expectedToolchainPath(project: Project): Path {
            val projectToolchain = Path.of(project.basePath!!, TOOLCHAIN_FILE_NAME)
            if (projectToolchain.toFile().isFile) {
                return projectToolchain
            }
            val centralPath = service<Lean4Settings>().centralPlaygroundPath
            return Path.of(centralPath, TOOLCHAIN_FILE_NAME)
        }

        /**
         * True when the IDE project root has no lean-toolchain (so the plugin will use
         * the central playground's toolchain + run `lean --server` directly).
         */
        fun isLooseFileMode(project: Project): Boolean {
            val projectToolchain = Path.of(project.basePath!!, TOOLCHAIN_FILE_NAME)
            return !projectToolchain.toFile().isFile
        }

        /**
         * Builds LEAN_PATH for loose-file mode by globbing the central playground's
         * .lake/packages/<pkg>/.lake/build/lib/lean, then central .lake/build/lib/lean,
         * then the toolchain's lib/lean (Lean stdlib). Mirrors the order produced by
         * `lake env printenv LEAN_PATH` so import resolution matches.
         */
        fun computeLeanPath(toolchainPath: Path): String {
            val parts = mutableListOf<String>()
            val centralPath = Path.of(service<Lean4Settings>().centralPlaygroundPath)

            val packagesDir = centralPath.resolve(".lake/packages")
            if (Files.exists(packagesDir)) {
                Files.list(packagesDir).use { stream ->
                    stream.forEach { pkgDir ->
                        val libDir = pkgDir.resolve(".lake/build/lib/lean")
                        if (Files.exists(libDir)) {
                            parts.add(libDir.toString())
                        }
                    }
                }
            }
            val centralLib = centralPath.resolve(".lake/build/lib/lean")
            if (Files.exists(centralLib)) {
                parts.add(centralLib.toString())
            }
            val toolchainLib = toolchainPath.resolve("lib/lean")
            if (Files.exists(toolchainLib)) {
                parts.add(toolchainLib.toString())
            }
            return parts.joinToString(File.pathSeparator)
        }
    }

    fun expectedToolchainPath(): Path {
        return expectedToolchainPath(this.project)
    }

    fun toolchainNotFound(): Boolean {
        return !expectedToolchainPath().toFile().isFile
    }

    /**
     * Run a lean file. Real lake projects go through `lake env lean --run` (lake resolves
     * LEAN_PATH from the project's lakefile). Loose-file projects (no lean-toolchain in
     * the IDE project root) go through plain `lean --run` with LEAN_PATH/LEAN_SYSROOT
     * injected from the central playground — same source as the LSP path in
     * LeanLanguageServerProvider.getUserEnvironmentVariables(), so import resolution
     * matches between editor and run.
     */
    fun commandLineForRunningLeanFile(filePath: String, arguments: String = ""): GeneralCommandLine {
        if (isLooseFileMode(project)) {
            val lean = leanPath ?: expectedToolchainPath().resolve("bin/lean")
            val command = mutableListOf(lean.toString(), "--run", filePath)
            if (arguments.isNotEmpty()) {
                command.addAll(arguments.split(ARGUMENT_SEPARATOR))
            }
            return GeneralCommandLine(*command.toTypedArray()).apply {
                toolChainPath?.let { tcPath ->
                    this.environment["LEAN_PATH"] = computeLeanPath(tcPath)
                    this.environment["LEAN_SYSROOT"] = tcPath.toString()
                }
                this.workDirectory = Path.of(filePath).parent.toFile()
            }
        }
        val command = mutableListOf(lakePath.toString(), "env", "lean", "--run", filePath)
        if (arguments.isNotEmpty()) {
            command.addAll(arguments.split(ARGUMENT_SEPARATOR))
        }
        return GeneralCommandLine(*command.toTypedArray()).apply {
            this.workDirectory = Path.of(project.basePath!!).toFile()
        }
    }

    fun commandForRunningLake(arguments: String, environments: Map<String, String> = mapOf()): GeneralCommandLine {
        val command = mutableListOf(lakePath.toString())
        // TODO what if it's empty?
        if (arguments.isNotEmpty()) {
            command.addAll(arguments.split(ARGUMENT_SEPARATOR))
        }
        return GeneralCommandLine(*command.toTypedArray()).apply {
            this.workDirectory = Path.of(project.basePath!!).toFile()
            this.environment.putAll(environments)
        }
    }
}
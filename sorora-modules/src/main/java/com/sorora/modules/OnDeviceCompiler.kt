package com.sorora.modules

import com.sorora.core.Digests
import com.sorora.core.Layer
import com.sorora.core.Witness
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CompileResult(
    val ok: Boolean,
    val dexPath: String?,
    val log: String,
    val dexHash: String?,
)

/**
 * Compiles Java source into a loadable DEX, on the phone, with no build server.
 *
 * This is the capability the Termux substrate buys us and an ordinary Android app
 * cannot have. The bootstrapped userland ships a Java compiler and a dexer, so the
 * pipeline is just:
 *
 * ```
 *   .java  --ecj-->  .class  --d8-->  classes.dex  --DexClassLoader-->  running code
 * ```
 *
 * Both tools are invoked as subprocesses in the Termux prefix rather than linked in,
 * because they are ordinary programs there and shelling out keeps their failure
 * modes legible — a compile error arrives as compiler output, not as an exception
 * from a wrapper.
 *
 * Kotlin source is deliberately *not* supported: `kotlinc` is a heavy JVM
 * application and running it per-edit on a phone is not a thing anyone would enjoy.
 * Hard modules are written in Java; the fast path for iteration is a soft module.
 */
class OnDeviceCompiler(
    private val prefixPath: String,
    private val workDir: File,
    private val witness: Witness,
    private val runner: ProcessRunner = ProcessRunner.Default,
) {

    suspend fun compile(moduleId: String, javaSource: String): CompileResult =
        withContext(Dispatchers.IO) {
            val sourceHash = Digests.hex(Digests.SHA_256, javaSource.toByteArray()).take(16)
            witness.record(Layer.ACTION, "compile $moduleId ($sourceHash)")

            val moduleDir = File(workDir, "$moduleId/$sourceHash").apply { mkdirs() }
            val classesDir = File(moduleDir, "classes").apply { mkdirs() }

            val className = detectPublicClassName(javaSource)
                ?: return@withContext CompileResult(
                    ok = false,
                    dexPath = null,
                    dexHash = null,
                    log = "could not find a public class declaration in the source",
                )

            val sourceFile = File(moduleDir, "$className.java").apply { writeText(javaSource) }

            val ecj = runner.run(
                listOf(
                    "$prefixPath/bin/ecj",
                    "-source", "17",
                    "-target", "17",
                    "-nowarn",
                    "-d", classesDir.absolutePath,
                    sourceFile.absolutePath,
                ),
                moduleDir,
            )
            if (ecj.exitCode != 0) {
                witness.record(Layer.METACOGNITION, "compile FAILED $moduleId: ecj")
                return@withContext CompileResult(false, null, ecj.output, null)
            }

            val classFiles = classesDir.walkTopDown().filter { it.extension == "class" }.toList()
            if (classFiles.isEmpty()) {
                return@withContext CompileResult(false, null, "ecj produced no class files", null)
            }

            val d8 = runner.run(
                listOf("$prefixPath/bin/d8", "--output", moduleDir.absolutePath) +
                    classFiles.map { it.absolutePath },
                moduleDir,
            )
            if (d8.exitCode != 0) {
                witness.record(Layer.METACOGNITION, "compile FAILED $moduleId: d8")
                return@withContext CompileResult(false, null, ecj.output + "\n" + d8.output, null)
            }

            val dex = File(moduleDir, "classes.dex")
            if (!dex.exists()) {
                return@withContext CompileResult(false, null, "d8 produced no classes.dex", null)
            }

            val dexHash = Digests.hex(Digests.SHA_256, dex.readBytes())
            witness.record(Layer.ACTION, "compiled $moduleId -> dex ${dexHash.take(16)}")
            CompileResult(true, dex.absolutePath, ecj.output + d8.output, dexHash)
        }

    /** Whether the toolchain is actually present in the bootstrap. */
    fun toolchainAvailable(): Boolean =
        File("$prefixPath/bin/ecj").canExecute() && File("$prefixPath/bin/d8").canExecute()

    /**
     * The class to compile, taken from the source rather than the manifest so the two
     * cannot disagree. Matches the first `public class|interface|enum` declaration.
     */
    private fun detectPublicClassName(source: String): String? =
        PUBLIC_TYPE.find(source)?.groupValues?.getOrNull(2)

    private companion object {
        val PUBLIC_TYPE =
            Regex("""public\s+(?:final\s+|abstract\s+)?(class|interface|enum)\s+(\w+)""")
    }
}

data class ProcessResult(val exitCode: Int, val output: String)

/** Subprocess execution, injectable so compilation is testable off-device. */
fun interface ProcessRunner {
    fun run(command: List<String>, workingDir: File): ProcessResult

    companion object {
        val Default = ProcessRunner { command, workingDir ->
            val process = ProcessBuilder(command)
                .directory(workingDir)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            ProcessResult(process.waitFor(), output)
        }
    }
}

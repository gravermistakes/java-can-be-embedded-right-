package com.sorora.modules

import com.sorora.core.Layer
import com.sorora.core.ToolSpec
import com.sorora.core.Witness
import dalvik.system.DexClassLoader
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Loads compiled modules onto their own classloader.
 *
 * Each module gets a fresh [DexClassLoader] parented to this one, which is what
 * makes unloading meaningful: drop the loader and the classes become collectable.
 * It also means two modules can carry conflicting versions of the same class
 * without seeing each other.
 *
 * Loading here is irreversible in the way that matters — the code runs with the
 * app's full privileges — so governance must have approved before this is reached.
 */
class DexModuleHost(
    private val optimizedDir: File,
    private val witness: Witness,
) : ModuleHost {

    override val tier = ModuleTier.HARD

    private val loaded = ConcurrentHashMap<String, LoadedModule>()

    private data class LoadedModule(
        val manifest: ModuleManifest,
        val instance: SororaModule,
        val classLoader: ClassLoader,
    )

    override suspend fun load(artifact: ModuleArtifact, context: ModuleContext): SororaModule =
        withContext(Dispatchers.IO) {
            val dexPath = artifact.dexPath
                ?: throw ModuleLoadFailed("hard module ${artifact.manifest.id} has no dex")
            if (!File(dexPath).exists()) {
                throw ModuleLoadFailed("dex not found at $dexPath")
            }

            val loader = DexClassLoader(
                dexPath,
                optimizedDir.apply { mkdirs() }.absolutePath,
                null,
                javaClass.classLoader,
            )

            val instance = try {
                val clazz = loader.loadClass(artifact.manifest.entryPoint)
                clazz.getDeclaredConstructor().newInstance() as SororaModule
            } catch (e: ClassCastException) {
                throw ModuleLoadFailed(
                    "${artifact.manifest.entryPoint} does not implement SororaModule", e
                )
            } catch (e: Exception) {
                throw ModuleLoadFailed("could not instantiate ${artifact.manifest.entryPoint}", e)
            }

            instance.onLoad(context)
            loaded[artifact.manifest.id] = LoadedModule(artifact.manifest, instance, loader)
            witness.record(
                Layer.ACTION,
                "loaded hard module ${artifact.manifest.id}@${artifact.manifest.version}"
            )
            instance
        }

    override suspend fun unload(moduleId: String) {
        val module = loaded.remove(moduleId) ?: return
        module.instance.onUnload()
        witness.record(Layer.ACTION, "unloaded hard module $moduleId")
    }

    override fun loaded(): List<ModuleManifest> = loaded.values.map { it.manifest }
}

/**
 * A JavaScript interpreter hosting sandboxed modules.
 *
 * The intended backing is QuickJS over JNI — small, fast to start, and easy to
 * confine, which is what a hot-reload loop needs. It is behind an interface because
 * the engine is a native dependency and everything above it should not care which
 * one is underneath.
 *
 * The sandbox is the engine's, not the JVM's: a soft module has no reflection, no
 * classloader, and no filesystem except what its host explicitly binds in. That is
 * the whole reason soft modules can be auto-approved when they ask for nothing.
 */
interface ScriptEngine {
    /** Evaluates [source] in a fresh realm and returns a handle to it. */
    fun createRealm(moduleId: String, source: String): Long

    fun callFunction(realm: Long, name: String, argsJson: String): String

    fun destroyRealm(realm: Long)

    /** Exposes a host function to scripts inside [realm]. */
    fun bind(realm: Long, name: String, handler: (String) -> String)
}

class SoftModuleHost(
    private val engine: ScriptEngine,
    private val witness: Witness,
) : ModuleHost {

    override val tier = ModuleTier.SOFT

    private val loaded = ConcurrentHashMap<String, ScriptModule>()

    override suspend fun load(artifact: ModuleArtifact, context: ModuleContext): SororaModule {
        val source = artifact.source
            ?: throw ModuleLoadFailed("soft module ${artifact.manifest.id} has no source")

        val realm = try {
            engine.createRealm(artifact.manifest.id, source)
        } catch (e: Exception) {
            throw ModuleLoadFailed("script failed to evaluate: ${e.message}", e)
        }

        val module = ScriptModule(artifact.manifest, engine, realm)
        module.onLoad(context)
        loaded[artifact.manifest.id] = module
        witness.record(
            Layer.ACTION,
            "loaded soft module ${artifact.manifest.id}@${artifact.manifest.version}"
        )
        return module
    }

    override suspend fun unload(moduleId: String) {
        val module = loaded.remove(moduleId) ?: return
        module.onUnload()
        witness.record(Layer.ACTION, "unloaded soft module $moduleId")
    }

    override fun loaded(): List<ModuleManifest> = loaded.values.map { it.manifest }
}

/** A module whose behaviour lives inside a script realm. */
private class ScriptModule(
    override val manifest: ModuleManifest,
    private val engine: ScriptEngine,
    private val realm: Long,
) : SororaModule {

    private var declaredTools: List<ToolSpec> = emptyList()

    override suspend fun onLoad(context: ModuleContext) {
        val json = engine.callFunction(realm, "tools", "[]")
        declaredTools = parseToolSpecs(json)
    }

    override suspend fun onUnload() = engine.destroyRealm(realm)

    override fun tools(): List<ToolSpec> = declaredTools

    override suspend fun invoke(name: String, args: JsonObject): JsonElement {
        require(declaredTools.any { it.name == name }) {
            "module ${manifest.id} does not expose a tool named '$name'"
        }
        val result = engine.callFunction(realm, name, args.toString())
        return kotlinx.serialization.json.Json.parseToJsonElement(result)
    }

    private fun parseToolSpecs(json: String): List<ToolSpec> =
        kotlinx.serialization.json.Json
            .parseToJsonElement(json)
            .let { it as? kotlinx.serialization.json.JsonArray ?: return emptyList() }
            .mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitiveOrNull() ?: return@mapNotNull null
                ToolSpec(
                    name = name,
                    description = obj["description"]?.jsonPrimitiveOrNull().orEmpty(),
                    paramsJsonSchema = obj["parameters"]?.toString() ?: "{}",
                )
            }

    private fun JsonElement.jsonPrimitiveOrNull(): String? =
        (this as? kotlinx.serialization.json.JsonPrimitive)?.content
}

package com.sorora.net

import com.sorora.core.Capability
import com.sorora.core.CostTier
import com.sorora.core.Grant
import com.sorora.core.Health
import com.sorora.core.Integration
import com.sorora.core.SecretVault
import com.sorora.core.ToolSpec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** How the token stored under `gitlab.token` should be presented. */
enum class GitLabAuthScheme {
    /** A personal, project or group access token. */
    PRIVATE_TOKEN,

    /** An OAuth2 access token. */
    BEARER,
}

/**
 * GitLab REST v4, against gitlab.com or any self-managed instance.
 *
 * [baseUrl] is the instance origin (`https://gitlab.example.org`); the `/api/v4`
 * suffix is appended here. Every tool takes `project` as either the numeric id or
 * the URL-encoded path (`group/subgroup/project`) — encoding is handled for you.
 */
class GitLabIntegration(
    private val client: OkHttpClient = SororaHttp.shared,
    baseUrl: String = "https://gitlab.com",
    private val tokenKey: String = "gitlab.token",
    private val authScheme: GitLabAuthScheme = GitLabAuthScheme.PRIVATE_TOKEN,
    private val userAgent: String = "sorora-mechanica",
    private val expectedCapability: String = Capability.NET_GITLAB.id,
) : Integration {

    override val id: String = "gitlab"

    val costTier: CostTier = CostTier.FREE_API

    private val base: HttpUrl = baseUrl.trimEnd('/').toHttpUrl()
        .newBuilder().addPathSegments("api/v4").build()
    private val limiter = RateLimiter(minIntervalMillis = 50)

    private var vault: SecretVault? = null
    private var grant: Grant? = null

    override suspend fun connect(vault: SecretVault, grant: Grant) {
        require(grant.capabilityId == expectedCapability) {
            "expected capability '$expectedCapability', got '${grant.capabilityId}'"
        }
        this.vault = vault
        this.grant = grant
    }

    override suspend fun health(): Health = try {
        val result = call("GET", listOf("user"))
        if (result.isSuccess) {
            val user: GlUser = SororaJson.decodeFromString(result.body)
            Health(true, "authenticated as ${user.username} on ${base.host}")
        } else {
            Health(false, "HTTP ${result.code}: ${result.body.take(200)}")
        }
    } catch (e: Exception) {
        Health(false, e.message ?: e::class.java.simpleName)
    }

    // -----------------------------------------------------------------------
    // Tools
    // -----------------------------------------------------------------------

    override fun tools(): List<ToolSpec> = listOf(
        ToolSpec(
            "gitlab_list_issues",
            "List issues in a project.",
            jsonSchema {
                string("project", "Numeric id or full path, e.g. 'group/project'.", required = true)
                string("state", "Issue state.", enum = listOf("opened", "closed", "all"), default = "opened")
                stringArray("labels", "Only issues carrying every one of these labels.")
                string("search", "Full-text filter on title and description.")
                integer("per_page", "Results per page.", min = 1, max = 100, default = 30)
                integer("page", "1-based page number.", min = 1, default = 1)
            },
        ),
        ToolSpec(
            "gitlab_read_issue",
            "Read one issue, optionally with its notes (comments).",
            jsonSchema {
                string("project", "Numeric id or full path.", required = true)
                integer("iid", "Project-scoped issue number (the one in the URL), not the global id.", required = true)
                boolean("include_notes", "Also fetch the discussion notes.", default = false)
            },
        ),
        ToolSpec(
            "gitlab_create_issue",
            "Open a new issue.",
            jsonSchema {
                string("project", "Numeric id or full path.", required = true)
                string("title", "Issue title.", required = true)
                string("description", "Issue body in GitLab-flavoured Markdown.")
                stringArray("labels", "Label names to apply.")
                string("milestone_id", "Milestone id to attach.")
            },
        ),
        ToolSpec(
            "gitlab_list_merge_requests",
            "List merge requests in a project.",
            jsonSchema {
                string("project", "Numeric id or full path.", required = true)
                string(
                    "state",
                    "Merge request state.",
                    enum = listOf("opened", "closed", "locked", "merged", "all"),
                    default = "opened",
                )
                string("source_branch", "Filter by source branch.")
                string("target_branch", "Filter by target branch.")
                integer("per_page", "Results per page.", min = 1, max = 100, default = 30)
                integer("page", "1-based page number.", min = 1, default = 1)
            },
        ),
        ToolSpec(
            "gitlab_read_merge_request",
            "Read one merge request, optionally with its changed files.",
            jsonSchema {
                string("project", "Numeric id or full path.", required = true)
                integer("iid", "Project-scoped merge request number.", required = true)
                boolean("include_changes", "Also fetch the diff summary.", default = false)
            },
        ),
        ToolSpec(
            "gitlab_create_merge_request",
            "Open a merge request between two branches of the same project.",
            jsonSchema {
                string("project", "Numeric id or full path.", required = true)
                string("source_branch", "Branch to merge from.", required = true)
                string("target_branch", "Branch to merge into.", required = true)
                string("title", "Merge request title. Prefix with 'Draft:' to open as a draft.", required = true)
                string("description", "Description in Markdown.")
                boolean("remove_source_branch", "Delete the source branch on merge.", default = false)
            },
        ),
        ToolSpec(
            "gitlab_read_file",
            "Read a repository file at a ref.",
            jsonSchema {
                string("project", "Numeric id or full path.", required = true)
                string("path", "Path within the repository, no leading slash.", required = true)
                string("ref", "Branch, tag or commit SHA.", default = "HEAD")
            },
        ),
        ToolSpec(
            "gitlab_list_repository_tree",
            "List repository entries under a path.",
            jsonSchema {
                string("project", "Numeric id or full path.", required = true)
                string("path", "Directory to list. Empty means the repository root.")
                string("ref", "Branch, tag or commit SHA.", default = "HEAD")
                boolean("recursive", "Descend into subdirectories.", default = false)
                integer("per_page", "Results per page.", min = 1, max = 100, default = 50)
            },
        ),
        ToolSpec(
            "gitlab_list_pipelines",
            "List CI pipelines for a project.",
            jsonSchema {
                string("project", "Numeric id or full path.", required = true)
                string("ref", "Only pipelines for this branch or tag.")
                string(
                    "status",
                    "Pipeline status filter.",
                    enum = listOf("created", "waiting_for_resource", "preparing", "pending", "running", "success", "failed", "canceled", "skipped", "manual", "scheduled"),
                )
                integer("per_page", "Results per page.", min = 1, max = 100, default = 20)
            },
        ),
        ToolSpec(
            "gitlab_read_pipeline",
            "Read one pipeline, optionally with its jobs.",
            jsonSchema {
                string("project", "Numeric id or full path.", required = true)
                integer("pipeline_id", "Pipeline id.", required = true)
                boolean("include_jobs", "Also list the pipeline's jobs.", default = false)
            },
        ),
        ToolSpec(
            "gitlab_create_pipeline",
            "Trigger a pipeline on a ref.",
            jsonSchema {
                string("project", "Numeric id or full path.", required = true)
                string("ref", "Branch or tag to run against.", required = true)
                obj("variables", "Optional map of CI variable name to string value.")
            },
        ),
    )

    override suspend fun invoke(name: String, args: JsonObject): JsonElement = when (name) {
        "gitlab_list_issues" -> listIssues(args)
        "gitlab_read_issue" -> readIssue(args)
        "gitlab_create_issue" -> createIssue(args)
        "gitlab_list_merge_requests" -> listMergeRequests(args)
        "gitlab_read_merge_request" -> readMergeRequest(args)
        "gitlab_create_merge_request" -> createMergeRequest(args)
        "gitlab_read_file" -> readFile(args)
        "gitlab_list_repository_tree" -> readTree(args)
        "gitlab_list_pipelines" -> listPipelines(args)
        "gitlab_read_pipeline" -> readPipeline(args)
        "gitlab_create_pipeline" -> createPipeline(args)
        else -> throw IllegalArgumentException("unknown tool '$name' for integration '$id'")
    }

    // -----------------------------------------------------------------------
    // Implementations
    // -----------------------------------------------------------------------

    private suspend fun listIssues(args: JsonObject): JsonElement {
        val issues: List<GlIssue> = call(
            "GET",
            projectPath(args) + "issues",
            query = mapOf(
                "state" to (args.strOrNull("state") ?: "opened"),
                "labels" to args.stringsOrNull("labels")?.joinToString(","),
                "search" to args.strOrNull("search"),
                "per_page" to (args.intOrNull("per_page") ?: 30).toString(),
                "page" to (args.intOrNull("page") ?: 1).toString(),
            ),
        ).decode()
        return SororaJson.encodeToJsonElement(issues)
    }

    private suspend fun readIssue(args: JsonObject): JsonElement {
        val iid = args.int("iid").toString()
        val issue: GlIssue = call("GET", projectPath(args) + listOf("issues", iid)).decode()
        if (!args.bool("include_notes", false)) return SororaJson.encodeToJsonElement(issue)

        val notes: List<GlNote> = call(
            "GET",
            projectPath(args) + listOf("issues", iid, "notes"),
            query = mapOf("per_page" to "100", "sort" to "asc"),
        ).decode()
        return buildJsonObject {
            put("issue", SororaJson.encodeToJsonElement(issue))
            put("notes", SororaJson.encodeToJsonElement(notes))
        }
    }

    private suspend fun createIssue(args: JsonObject): JsonElement {
        val issue: GlIssue = call(
            "POST",
            projectPath(args) + "issues",
            body = buildJsonObject {
                put("title", args.str("title"))
                args.strOrNull("description")?.let { put("description", it) }
                args.stringsOrNull("labels")?.let { put("labels", it.joinToString(",")) }
                args.strOrNull("milestone_id")?.let { put("milestone_id", it) }
            },
        ).decode()
        return SororaJson.encodeToJsonElement(issue)
    }

    private suspend fun listMergeRequests(args: JsonObject): JsonElement {
        val mrs: List<GlMergeRequest> = call(
            "GET",
            projectPath(args) + "merge_requests",
            query = mapOf(
                "state" to (args.strOrNull("state") ?: "opened"),
                "source_branch" to args.strOrNull("source_branch"),
                "target_branch" to args.strOrNull("target_branch"),
                "per_page" to (args.intOrNull("per_page") ?: 30).toString(),
                "page" to (args.intOrNull("page") ?: 1).toString(),
            ),
        ).decode()
        return SororaJson.encodeToJsonElement(mrs)
    }

    private suspend fun readMergeRequest(args: JsonObject): JsonElement {
        val iid = args.int("iid").toString()
        val mr: GlMergeRequest = call("GET", projectPath(args) + listOf("merge_requests", iid)).decode()
        if (!args.bool("include_changes", false)) return SororaJson.encodeToJsonElement(mr)

        val changes = call("GET", projectPath(args) + listOf("merge_requests", iid, "changes")).orThrow().json()
        return buildJsonObject {
            put("merge_request", SororaJson.encodeToJsonElement(mr))
            put("changes", changes)
        }
    }

    private suspend fun createMergeRequest(args: JsonObject): JsonElement {
        val mr: GlMergeRequest = call(
            "POST",
            projectPath(args) + "merge_requests",
            body = buildJsonObject {
                put("source_branch", args.str("source_branch"))
                put("target_branch", args.str("target_branch"))
                put("title", args.str("title"))
                args.strOrNull("description")?.let { put("description", it) }
                put("remove_source_branch", args.bool("remove_source_branch", false))
            },
        ).decode()
        return SororaJson.encodeToJsonElement(mr)
    }

    private suspend fun readFile(args: JsonObject): JsonElement {
        val file: GlFile = call(
            "GET",
            projectPath(args) + listOf("repository", "files", args.str("path")),
            query = mapOf("ref" to (args.strOrNull("ref") ?: "HEAD")),
        ).decode()

        val bytes = if (file.encoding == "base64") decodeBase64(file.content) else file.content.toByteArray()
        return buildJsonObject {
            put("file_path", file.filePath)
            file.ref?.let { put("ref", it) }
            file.blobId?.let { put("blob_id", it) }
            put("size", file.size)
            if (bytes.any { it == 0.toByte() }) {
                put("encoding", "base64")
                put("content", file.content.replace("\n", ""))
            } else {
                put("encoding", "utf-8")
                put("content", String(bytes, Charsets.UTF_8))
            }
        }
    }

    private suspend fun readTree(args: JsonObject): JsonElement {
        val entries: List<GlTreeEntry> = call(
            "GET",
            projectPath(args) + listOf("repository", "tree"),
            query = mapOf(
                "path" to args.strOrNull("path"),
                "ref" to (args.strOrNull("ref") ?: "HEAD"),
                "recursive" to args.bool("recursive", false).toString(),
                "per_page" to (args.intOrNull("per_page") ?: 50).toString(),
            ),
        ).decode()
        return SororaJson.encodeToJsonElement(entries)
    }

    private suspend fun listPipelines(args: JsonObject): JsonElement {
        val pipelines: List<GlPipeline> = call(
            "GET",
            projectPath(args) + "pipelines",
            query = mapOf(
                "ref" to args.strOrNull("ref"),
                "status" to args.strOrNull("status"),
                "per_page" to (args.intOrNull("per_page") ?: 20).toString(),
            ),
        ).decode()
        return SororaJson.encodeToJsonElement(pipelines)
    }

    private suspend fun readPipeline(args: JsonObject): JsonElement {
        val pipelineId = args.int("pipeline_id").toString()
        val pipeline: GlPipeline = call("GET", projectPath(args) + listOf("pipelines", pipelineId)).decode()
        if (!args.bool("include_jobs", false)) return SororaJson.encodeToJsonElement(pipeline)

        val jobs: List<GlJob> = call(
            "GET",
            projectPath(args) + listOf("pipelines", pipelineId, "jobs"),
            query = mapOf("per_page" to "100"),
        ).decode()
        return buildJsonObject {
            put("pipeline", SororaJson.encodeToJsonElement(pipeline))
            put("jobs", SororaJson.encodeToJsonElement(jobs))
        }
    }

    private suspend fun createPipeline(args: JsonObject): JsonElement {
        val variables = args.objOrNull("variables")
        val pipeline: GlPipeline = call(
            "POST",
            projectPath(args) + "pipeline",
            query = mapOf("ref" to args.str("ref")),
            body = buildJsonObject {
                put("ref", args.str("ref"))
                if (variables != null) {
                    put(
                        "variables",
                        kotlinx.serialization.json.buildJsonArray {
                            variables.forEach { (key, value) ->
                                add(
                                    buildJsonObject {
                                        put("key", key)
                                        put("value", (value as? kotlinx.serialization.json.JsonPrimitive)?.content ?: value.toString())
                                    },
                                )
                            }
                        },
                    )
                }
            },
        ).decode()
        return SororaJson.encodeToJsonElement(pipeline)
    }

    // -----------------------------------------------------------------------
    // Transport
    // -----------------------------------------------------------------------

    /** `projects/<id-or-encoded-path>` — [okhttp3.HttpUrl.Builder.addPathSegment] percent-encodes the slashes. */
    private fun projectPath(args: JsonObject): List<String> =
        listOf("projects", args.str("project"))

    private suspend fun call(
        method: String,
        path: List<String>,
        query: Map<String, String?> = emptyMap(),
        body: JsonElement? = null,
    ): HttpResult {
        val url = base.newBuilder().apply {
            path.forEach { addPathSegment(it) }
            query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()

        val request = withToken { token ->
            Request.Builder()
                .url(url)
                .apply {
                    when (authScheme) {
                        GitLabAuthScheme.PRIVATE_TOKEN -> header("PRIVATE-TOKEN", token)
                        GitLabAuthScheme.BEARER -> header("Authorization", "Bearer $token")
                    }
                }
                .header("Accept", "application/json")
                .header("User-Agent", userAgent)
                .method(method, body?.let { jsonBody(it) } ?: if (method == "GET") null else EmptyBody)
                .build()
        }
        return client.exchange(request, limiter)
    }

    private suspend fun <T> withToken(block: suspend (String) -> T): T {
        val vault = vault ?: error("gitlab integration is not connected")
        val grant = grant ?: error("gitlab integration is not connected")
        require(grant.isValid()) { "grant for '${grant.capabilityId}' has expired" }
        return vault.withSecret(tokenKey, grant) { bytes -> block(String(bytes, Charsets.UTF_8)) }
    }
}

// ---------------------------------------------------------------------------
// Payloads
// ---------------------------------------------------------------------------

@Serializable
internal data class GlUser(
    val id: Long,
    val username: String,
    val name: String? = null,
    @SerialName("web_url") val webUrl: String? = null,
)

@Serializable
internal data class GlIssue(
    val id: Long,
    val iid: Int,
    val title: String,
    val state: String,
    val description: String? = null,
    val labels: List<String> = emptyList(),
    val author: GlUser? = null,
    val assignees: List<GlUser> = emptyList(),
    @SerialName("web_url") val webUrl: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("user_notes_count") val notesCount: Int = 0,
)

@Serializable
internal data class GlNote(
    val id: Long,
    val body: String? = null,
    val author: GlUser? = null,
    val system: Boolean = false,
    @SerialName("created_at") val createdAt: String? = null,
)

@Serializable
internal data class GlMergeRequest(
    val id: Long,
    val iid: Int,
    val title: String,
    val state: String,
    val description: String? = null,
    @SerialName("source_branch") val sourceBranch: String? = null,
    @SerialName("target_branch") val targetBranch: String? = null,
    val draft: Boolean = false,
    @SerialName("merge_status") val mergeStatus: String? = null,
    @SerialName("has_conflicts") val hasConflicts: Boolean = false,
    val author: GlUser? = null,
    val labels: List<String> = emptyList(),
    @SerialName("web_url") val webUrl: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
internal data class GlFile(
    @SerialName("file_path") val filePath: String,
    @SerialName("file_name") val fileName: String? = null,
    val size: Long = 0,
    val encoding: String = "base64",
    val content: String = "",
    val ref: String? = null,
    @SerialName("blob_id") val blobId: String? = null,
    @SerialName("last_commit_id") val lastCommitId: String? = null,
)

@Serializable
internal data class GlTreeEntry(
    val id: String,
    val name: String,
    val type: String,
    val path: String,
    val mode: String? = null,
)

@Serializable
internal data class GlPipeline(
    val id: Long,
    val iid: Int? = null,
    val status: String,
    val ref: String? = null,
    val sha: String? = null,
    val source: String? = null,
    @SerialName("web_url") val webUrl: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
internal data class GlJob(
    val id: Long,
    val name: String,
    val stage: String? = null,
    val status: String,
    @SerialName("allow_failure") val allowFailure: Boolean = false,
    val duration: Double? = null,
    @SerialName("web_url") val webUrl: String? = null,
)

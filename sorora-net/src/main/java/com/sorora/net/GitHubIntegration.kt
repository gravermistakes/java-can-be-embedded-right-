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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * GitHub REST v3 (api.github.com and GitHub Enterprise Server).
 *
 * [baseUrl] for Enterprise installs is the API root, e.g.
 * `https://github.example.com/api/v3` — not the web origin.
 */
class GitHubIntegration(
    private val client: OkHttpClient = SororaHttp.shared,
    baseUrl: String = "https://api.github.com",
    private val tokenKey: String = "github.token",
    private val userAgent: String = "sorora-mechanica",
    private val expectedCapability: String = Capability.NET_GITHUB.id,
) : Integration {

    override val id: String = "github"

    val costTier: CostTier = CostTier.FREE_API

    private val base: HttpUrl = baseUrl.trimEnd('/').toHttpUrl()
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
            val user: GhUser = SororaJson.decodeFromString(result.body)
            Health(true, "authenticated as ${user.login}")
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
            "github_list_issues",
            "List issues in a repository, newest first. Excludes pull requests.",
            jsonSchema {
                string("owner", "Repository owner or organisation.", required = true)
                string("repo", "Repository name.", required = true)
                string("state", "Issue state filter.", enum = listOf("open", "closed", "all"), default = "open")
                stringArray("labels", "Only issues carrying every one of these labels.")
                string("since", "ISO-8601 timestamp; only issues updated at or after it.")
                integer("per_page", "Results per page.", min = 1, max = 100, default = 30)
                integer("page", "1-based page number.", min = 1, default = 1)
            },
        ),
        ToolSpec(
            "github_read_issue",
            "Read a single issue, optionally with its comment thread.",
            jsonSchema {
                string("owner", "Repository owner.", required = true)
                string("repo", "Repository name.", required = true)
                integer("number", "Issue number.", required = true)
                boolean("include_comments", "Fetch the comment thread as well.", default = false)
            },
        ),
        ToolSpec(
            "github_create_issue",
            "Open a new issue.",
            jsonSchema {
                string("owner", "Repository owner.", required = true)
                string("repo", "Repository name.", required = true)
                string("title", "Issue title.", required = true)
                string("body", "Issue body in GitHub-flavoured Markdown.")
                stringArray("labels", "Label names to apply.")
                stringArray("assignees", "Logins to assign.")
            },
        ),
        ToolSpec(
            "github_list_pull_requests",
            "List pull requests in a repository.",
            jsonSchema {
                string("owner", "Repository owner.", required = true)
                string("repo", "Repository name.", required = true)
                string("state", "PR state filter.", enum = listOf("open", "closed", "all"), default = "open")
                string("head", "Filter by head branch, as 'user:branch'.")
                string("base", "Filter by base branch name.")
                integer("per_page", "Results per page.", min = 1, max = 100, default = 30)
                integer("page", "1-based page number.", min = 1, default = 1)
            },
        ),
        ToolSpec(
            "github_read_pull_request",
            "Read a single pull request, optionally with its changed files.",
            jsonSchema {
                string("owner", "Repository owner.", required = true)
                string("repo", "Repository name.", required = true)
                integer("number", "Pull request number.", required = true)
                boolean("include_files", "Also list the files the PR touches.", default = false)
            },
        ),
        ToolSpec(
            "github_create_pull_request",
            "Open a pull request. The head branch must already exist on the remote.",
            jsonSchema {
                string("owner", "Repository owner.", required = true)
                string("repo", "Repository name.", required = true)
                string("title", "Pull request title.", required = true)
                string("head", "Source branch; use 'fork_owner:branch' when across forks.", required = true)
                string("base", "Target branch, e.g. 'main'.", required = true)
                string("body", "Description in Markdown.")
                boolean("draft", "Open as a draft.", default = false)
                boolean("maintainer_can_modify", "Let base-repo maintainers push to the head branch.", default = true)
            },
        ),
        ToolSpec(
            "github_read_file",
            "Read a file's contents at a ref. Returns decoded text for text files, base64 otherwise. A directory path returns its listing.",
            jsonSchema {
                string("owner", "Repository owner.", required = true)
                string("repo", "Repository name.", required = true)
                string("path", "Path within the repository, no leading slash.", required = true)
                string("ref", "Branch, tag or commit SHA. Defaults to the repository's default branch.")
            },
        ),
        ToolSpec(
            "github_list_commits",
            "List commits on a branch, optionally restricted to a path.",
            jsonSchema {
                string("owner", "Repository owner.", required = true)
                string("repo", "Repository name.", required = true)
                string("sha", "Branch name or commit SHA to start from.")
                string("path", "Only commits touching this path.")
                string("author", "Filter by author login or email.")
                string("since", "ISO-8601 lower bound on commit date.")
                string("until", "ISO-8601 upper bound on commit date.")
                integer("per_page", "Results per page.", min = 1, max = 100, default = 30)
                integer("page", "1-based page number.", min = 1, default = 1)
            },
        ),
        ToolSpec(
            "github_search_code",
            "Search code with GitHub's code-search syntax, e.g. 'TerminalSession repo:termux/termux-app language:java'. Requires a qualifier that scopes the search.",
            jsonSchema {
                string("q", "Code search query including qualifiers.", required = true)
                integer("per_page", "Results per page.", min = 1, max = 100, default = 30)
                integer("page", "1-based page number.", min = 1, default = 1)
            },
        ),
    )

    override suspend fun invoke(name: String, args: JsonObject): JsonElement = when (name) {
        "github_list_issues" -> listIssues(args)
        "github_read_issue" -> readIssue(args)
        "github_create_issue" -> createIssue(args)
        "github_list_pull_requests" -> listPulls(args)
        "github_read_pull_request" -> readPull(args)
        "github_create_pull_request" -> createPull(args)
        "github_read_file" -> readFile(args)
        "github_list_commits" -> listCommits(args)
        "github_search_code" -> searchCode(args)
        else -> throw IllegalArgumentException("unknown tool '$name' for integration '$id'")
    }

    // -----------------------------------------------------------------------
    // Implementations
    // -----------------------------------------------------------------------

    private suspend fun listIssues(args: JsonObject): JsonElement {
        val owner = args.str("owner")
        val repo = args.str("repo")
        val result = call(
            "GET",
            listOf("repos", owner, repo, "issues"),
            query = mapOf(
                "state" to (args.strOrNull("state") ?: "open"),
                "labels" to args.stringsOrNull("labels")?.joinToString(","),
                "since" to args.strOrNull("since"),
                "per_page" to (args.intOrNull("per_page") ?: 30).toString(),
                "page" to (args.intOrNull("page") ?: 1).toString(),
            ),
        ).orThrow()
        val issues: List<GhIssue> = SororaJson.decodeFromString(result.body)
        // The issues endpoint also returns PRs; the agent has a separate tool for those.
        return SororaJson.encodeToJsonElement(issues.filter { it.pullRequest == null })
    }

    private suspend fun readIssue(args: JsonObject): JsonElement {
        val owner = args.str("owner")
        val repo = args.str("repo")
        val number = args.int("number")
        val issue: GhIssue = call("GET", listOf("repos", owner, repo, "issues", number.toString())).decode()
        if (!args.bool("include_comments", false)) return SororaJson.encodeToJsonElement(issue)

        val comments: List<GhComment> = call(
            "GET",
            listOf("repos", owner, repo, "issues", number.toString(), "comments"),
            query = mapOf("per_page" to "100"),
        ).decode()
        return buildJsonObject {
            put("issue", SororaJson.encodeToJsonElement(issue))
            put("comments", SororaJson.encodeToJsonElement(comments))
        }
    }

    private suspend fun createIssue(args: JsonObject): JsonElement {
        val body = buildJsonObject {
            put("title", args.str("title"))
            args.strOrNull("body")?.let { put("body", it) }
            args.stringsOrNull("labels")?.let { labels ->
                put("labels", buildJsonArray { labels.forEach { add(it) } })
            }
            args.stringsOrNull("assignees")?.let { assignees ->
                put("assignees", buildJsonArray { assignees.forEach { add(it) } })
            }
        }
        val issue: GhIssue = call(
            "POST",
            listOf("repos", args.str("owner"), args.str("repo"), "issues"),
            body = body,
        ).decode()
        return SororaJson.encodeToJsonElement(issue)
    }

    private suspend fun listPulls(args: JsonObject): JsonElement {
        val pulls: List<GhPull> = call(
            "GET",
            listOf("repos", args.str("owner"), args.str("repo"), "pulls"),
            query = mapOf(
                "state" to (args.strOrNull("state") ?: "open"),
                "head" to args.strOrNull("head"),
                "base" to args.strOrNull("base"),
                "per_page" to (args.intOrNull("per_page") ?: 30).toString(),
                "page" to (args.intOrNull("page") ?: 1).toString(),
            ),
        ).decode()
        return SororaJson.encodeToJsonElement(pulls)
    }

    private suspend fun readPull(args: JsonObject): JsonElement {
        val owner = args.str("owner")
        val repo = args.str("repo")
        val number = args.int("number").toString()
        val pull: GhPull = call("GET", listOf("repos", owner, repo, "pulls", number)).decode()
        if (!args.bool("include_files", false)) return SororaJson.encodeToJsonElement(pull)

        val files: List<GhPullFile> = call(
            "GET",
            listOf("repos", owner, repo, "pulls", number, "files"),
            query = mapOf("per_page" to "100"),
        ).decode()
        return buildJsonObject {
            put("pull_request", SororaJson.encodeToJsonElement(pull))
            put("files", SororaJson.encodeToJsonElement(files))
        }
    }

    private suspend fun createPull(args: JsonObject): JsonElement {
        val body = buildJsonObject {
            put("title", args.str("title"))
            put("head", args.str("head"))
            put("base", args.str("base"))
            args.strOrNull("body")?.let { put("body", it) }
            put("draft", args.bool("draft", false))
            put("maintainer_can_modify", args.bool("maintainer_can_modify", true))
        }
        val pull: GhPull = call(
            "POST",
            listOf("repos", args.str("owner"), args.str("repo"), "pulls"),
            body = body,
        ).decode()
        return SororaJson.encodeToJsonElement(pull)
    }

    private suspend fun readFile(args: JsonObject): JsonElement {
        val result = call(
            "GET",
            listOf("repos", args.str("owner"), args.str("repo"), "contents", args.str("path")),
            query = mapOf("ref" to args.strOrNull("ref")),
        ).orThrow()

        val parsed = result.json()
        if (parsed is JsonArray) {
            val entries: List<GhContent> = SororaJson.decodeFromString(result.body)
            return buildJsonObject {
                put("kind", "directory")
                put("entries", SororaJson.encodeToJsonElement(entries))
            }
        }

        val content: GhContent = SororaJson.decodeFromString(result.body)
        return buildJsonObject {
            put("kind", "file")
            put("path", content.path)
            put("sha", content.sha)
            put("size", content.size)
            content.htmlUrl?.let { put("html_url", it) }
            val raw = content.content
            if (raw == null) {
                put("note", "GitHub omitted inline content; the blob is too large for the contents API")
            } else {
                val bytes = decodeBase64(raw)
                if (bytes.any { it == 0.toByte() }) {
                    put("encoding", "base64")
                    put("content", raw.replace("\n", ""))
                } else {
                    put("encoding", "utf-8")
                    put("content", String(bytes, Charsets.UTF_8))
                }
            }
        }
    }

    private suspend fun listCommits(args: JsonObject): JsonElement {
        val commits: List<GhCommit> = call(
            "GET",
            listOf("repos", args.str("owner"), args.str("repo"), "commits"),
            query = mapOf(
                "sha" to args.strOrNull("sha"),
                "path" to args.strOrNull("path"),
                "author" to args.strOrNull("author"),
                "since" to args.strOrNull("since"),
                "until" to args.strOrNull("until"),
                "per_page" to (args.intOrNull("per_page") ?: 30).toString(),
                "page" to (args.intOrNull("page") ?: 1).toString(),
            ),
        ).decode()
        return SororaJson.encodeToJsonElement(commits)
    }

    private suspend fun searchCode(args: JsonObject): JsonElement {
        val results: GhCodeSearchResults = call(
            "GET",
            listOf("search", "code"),
            query = mapOf(
                "q" to args.str("q"),
                "per_page" to (args.intOrNull("per_page") ?: 30).toString(),
                "page" to (args.intOrNull("page") ?: 1).toString(),
            ),
            bucket = "search",
        ).decode()
        return SororaJson.encodeToJsonElement(results)
    }

    // -----------------------------------------------------------------------
    // Transport
    // -----------------------------------------------------------------------

    private suspend fun call(
        method: String,
        path: List<String>,
        query: Map<String, String?> = emptyMap(),
        body: JsonElement? = null,
        bucket: String = "core",
    ): HttpResult {
        val url = base.newBuilder().apply {
            path.forEach { addPathSegment(it) }
            query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()

        val request = withToken { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", userAgent)
                .method(method, body?.let { jsonBody(it) } ?: if (method == "GET") null else EmptyBody)
                .build()
        }
        // Search has its own, much smaller budget than the core API.
        val effective = if (bucket == "search") searchLimiter else limiter
        return client.exchange(request, effective)
    }

    private val searchLimiter = RateLimiter(minIntervalMillis = 2_000)

    /**
     * Borrows the token for exactly as long as it takes to build the request. The
     * token is never assigned to a field; only the finished [Request] escapes.
     */
    private suspend fun <T> withToken(block: suspend (String) -> T): T {
        val vault = vault ?: error("github integration is not connected")
        val grant = grant ?: error("github integration is not connected")
        require(grant.isValid()) { "grant for '${grant.capabilityId}' has expired" }
        return vault.withSecret(tokenKey, grant) { bytes -> block(String(bytes, Charsets.UTF_8)) }
    }
}

// ---------------------------------------------------------------------------
// Payloads
// ---------------------------------------------------------------------------

@Serializable
internal data class GhUser(
    val login: String,
    val id: Long? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    val type: String? = null,
)

@Serializable
internal data class GhLabel(
    val name: String,
    val color: String? = null,
    val description: String? = null,
)

@Serializable
internal data class GhIssue(
    val number: Int,
    val title: String,
    val state: String,
    val body: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    val user: GhUser? = null,
    val labels: List<GhLabel> = emptyList(),
    val assignees: List<GhUser> = emptyList(),
    val comments: Int = 0,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("closed_at") val closedAt: String? = null,
    @SerialName("pull_request") val pullRequest: GhIssuePullRef? = null,
)

@Serializable
internal data class GhIssuePullRef(@SerialName("html_url") val htmlUrl: String? = null)

@Serializable
internal data class GhComment(
    val id: Long,
    val body: String? = null,
    val user: GhUser? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
)

@Serializable
internal data class GhBranchRef(
    val ref: String,
    val sha: String,
    val label: String? = null,
)

@Serializable
internal data class GhPull(
    val number: Int,
    val title: String,
    val state: String,
    val body: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    val draft: Boolean = false,
    val merged: Boolean? = null,
    @SerialName("merged_at") val mergedAt: String? = null,
    @SerialName("mergeable_state") val mergeableState: String? = null,
    val head: GhBranchRef? = null,
    val base: GhBranchRef? = null,
    val user: GhUser? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
internal data class GhPullFile(
    val filename: String,
    val status: String,
    val additions: Int = 0,
    val deletions: Int = 0,
    val changes: Int = 0,
    val patch: String? = null,
)

@Serializable
internal data class GhContent(
    val type: String? = null,
    val name: String,
    val path: String,
    val sha: String,
    val size: Long = 0,
    val encoding: String? = null,
    val content: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    @SerialName("download_url") val downloadUrl: String? = null,
)

@Serializable
internal data class GhCommitAuthor(
    val name: String? = null,
    val email: String? = null,
    val date: String? = null,
)

@Serializable
internal data class GhCommitDetail(
    val message: String,
    val author: GhCommitAuthor? = null,
    val committer: GhCommitAuthor? = null,
)

@Serializable
internal data class GhCommit(
    val sha: String,
    val commit: GhCommitDetail,
    @SerialName("html_url") val htmlUrl: String? = null,
    val author: GhUser? = null,
)

@Serializable
internal data class GhRepoBrief(
    @SerialName("full_name") val fullName: String,
    @SerialName("html_url") val htmlUrl: String? = null,
    val private: Boolean = false,
)

@Serializable
internal data class GhCodeSearchItem(
    val name: String,
    val path: String,
    val sha: String,
    @SerialName("html_url") val htmlUrl: String? = null,
    val repository: GhRepoBrief? = null,
)

@Serializable
internal data class GhCodeSearchResults(
    @SerialName("total_count") val totalCount: Int = 0,
    @SerialName("incomplete_results") val incompleteResults: Boolean = false,
    val items: List<GhCodeSearchItem> = emptyList(),
)

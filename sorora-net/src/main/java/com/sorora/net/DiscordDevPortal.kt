package com.sorora.net

import com.sorora.core.Capability
import com.sorora.core.CostTier
import com.sorora.core.Grant
import com.sorora.core.Health
import com.sorora.core.Integration
import com.sorora.core.SecretVault
import com.sorora.core.ToolSpec
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * The developer-portal surface of a Discord application: the application record
 * itself, the bot user, slash-command registration, install parameters and
 * entitlements.
 *
 * This is separate from [DiscordIntegration] because it is a different job with a
 * different blast radius — [DiscordIntegration] operates a bot, this one
 * *administers* it, and the app gives it its own tab.
 *
 * Two credentials are involved. Everything below is bot-token work except
 * command-permission writes and application creation, which Discord only accepts
 * from an OAuth2 bearer token belonging to a human; supply that under
 * [userTokenKey] when you need those.
 */
class DiscordDevPortal(
    private val client: OkHttpClient = SororaHttp.shared,
    apiBaseUrl: String = "https://discord.com/api/v10",
    private val tokenKey: String = "discord.bot_token",
    private val userTokenKey: String? = null,
    private val userAgent: String = "DiscordBot (https://github.com/gravermistakes/sorora-mechanica, 1.0)",
    private val expectedCapability: String = Capability.NET_DISCORD.id,
) : Integration {

    override val id: String = "discord-dev"

    val costTier: CostTier = CostTier.FREE_API

    private val base: HttpUrl = apiBaseUrl.trimEnd('/').toHttpUrl()
    private val limiters = RateLimiterRegistry(globalMinIntervalMillis = 20)

    private var vault: SecretVault? = null
    private var grant: Grant? = null

    private val appIdMutex = Mutex()
    private var cachedApplicationId: String? = null

    override suspend fun connect(vault: SecretVault, grant: Grant) {
        require(grant.capabilityId == expectedCapability) {
            "expected capability '$expectedCapability', got '${grant.capabilityId}'"
        }
        this.vault = vault
        this.grant = grant
        appIdMutex.withLock { cachedApplicationId = null }
    }

    override suspend fun health(): Health = try {
        val result = call("GET", listOf("applications", "@me"), bucket = "GET /applications/@me")
        if (result.isSuccess) {
            val app: DiscordApplication = SororaJson.decodeFromString(result.body)
            Health(true, "application ${app.name} (${app.id}), ${if (app.botPublic) "public" else "private"} bot")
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
            "discord_dev_get_application",
            "Read the application record: name, description, flags, install params, owner, bot settings.",
            jsonSchema { },
        ),
        ToolSpec(
            "discord_dev_update_application",
            "Update the application record. Only the fields you pass are changed.",
            jsonSchema {
                string("description", "Application description shown in the App Directory.")
                string("interactions_endpoint_url", "HTTPS endpoint Discord posts interactions to. Must answer the PING handshake or Discord rejects the change.")
                string("custom_install_url", "URL used instead of Discord's generated install link.")
                string("icon", "Icon as a data URI, e.g. 'data:image/png;base64,...'.")
                string("cover_image", "Store cover image as a data URI.")
                integer("flags", "Application flags bitfield. Only the gateway-intent flags are settable here.")
                stringArray("tags", "Up to five descriptive tags.")
                obj("install_params", "Default install params: {\"scopes\":[...],\"permissions\":\"...\"}.")
                obj("integration_types_config", "Per-install-context configuration, keyed by integration type.")
                obj("extra", "Any further application fields, merged last and passed through verbatim.")
            },
        ),
        ToolSpec(
            "discord_dev_create_application",
            "Create a new application. Requires a user bearer token; Discord does not expose this to bot tokens.",
            jsonSchema {
                string("name", "Application name.", required = true)
                string("team_id", "Team to own the application; omit for a personal application.")
            },
        ),
        ToolSpec(
            "discord_dev_get_bot_user",
            "Read the bot user account attached to this application.",
            jsonSchema { },
        ),
        ToolSpec(
            "discord_dev_update_bot_user",
            "Rename the bot or change its avatar or banner.",
            jsonSchema {
                string("username", "New bot username.")
                string("avatar", "Avatar as a data URI; pass an empty string to clear it.")
                string("banner", "Banner as a data URI; pass an empty string to clear it.")
            },
        ),
        ToolSpec(
            "discord_dev_list_commands",
            "List registered application commands, globally or for one guild.",
            jsonSchema {
                string("guild_id", "List this guild's commands instead of the global set.")
                boolean("with_localizations", "Include full localisation dictionaries.", default = false)
                string("application_id", "Override the application id; defaults to the connected application.")
            },
        ),
        ToolSpec(
            "discord_dev_create_command",
            "Register a new application command. Global commands can take up to an hour to propagate; guild commands are immediate, which makes them the right choice while iterating.",
            commandSchema(includeCommandId = false),
        ),
        ToolSpec(
            "discord_dev_get_command",
            "Read one registered command.",
            jsonSchema {
                string("command_id", "Command snowflake.", required = true)
                string("guild_id", "Guild snowflake when the command is guild-scoped.")
                string("application_id", "Override the application id.")
            },
        ),
        ToolSpec(
            "discord_dev_update_command",
            "Update a registered command in place. Fields you omit keep their current value.",
            commandSchema(includeCommandId = true),
        ),
        ToolSpec(
            "discord_dev_delete_command",
            "Delete a registered command.",
            jsonSchema {
                string("command_id", "Command snowflake.", required = true)
                string("guild_id", "Guild snowflake when the command is guild-scoped.")
                string("application_id", "Override the application id.")
            },
        ),
        ToolSpec(
            "discord_dev_bulk_overwrite_commands",
            "Replace the whole command set in one call. Commands absent from the list are deleted.",
            jsonSchema {
                objArray("commands", "Full array of application command objects.", required = true)
                string("guild_id", "Replace this guild's set instead of the global set.")
                string("application_id", "Override the application id.")
            },
        ),
        ToolSpec(
            "discord_dev_list_command_permissions",
            "List per-command permission overrides for a guild.",
            jsonSchema {
                string("guild_id", "Guild snowflake.", required = true)
                string("command_id", "Restrict to one command; omit for every command in the guild.")
                string("application_id", "Override the application id.")
            },
        ),
        ToolSpec(
            "discord_dev_set_command_permissions",
            "Replace one command's permission overrides in a guild. Requires a user bearer token with applications.commands.permissions.update.",
            jsonSchema {
                string("guild_id", "Guild snowflake.", required = true)
                string("command_id", "Command snowflake.", required = true)
                objArray("permissions", "Array of {id, type, permission} objects, at most 100.", required = true)
                string("application_id", "Override the application id.")
            },
        ),
        ToolSpec(
            "discord_dev_set_install_params",
            "Set the default install scopes and permissions offered by the install link.",
            jsonSchema {
                stringArray("scopes", "OAuth2 scopes, e.g. ['bot','applications.commands'].", required = true)
                string("permissions", "Permission bitfield as a decimal string.", required = true)
            },
        ),
        ToolSpec(
            "discord_dev_build_install_url",
            "Build an OAuth2 authorize URL for installing this application. Computed locally; no request is made.",
            jsonSchema {
                stringArray("scopes", "OAuth2 scopes. Defaults to the application's install params.")
                string("permissions", "Permission bitfield as a decimal string.")
                string("guild_id", "Pre-select a guild in the install dialog.")
                boolean("disable_guild_select", "Lock the pre-selected guild.", default = false)
                string("application_id", "Override the application id.")
            },
        ),
        ToolSpec(
            "discord_dev_list_skus",
            "List the SKUs (premium products) defined for this application.",
            jsonSchema { string("application_id", "Override the application id.") },
        ),
        ToolSpec(
            "discord_dev_list_entitlements",
            "List entitlements — who owns what premium product.",
            jsonSchema {
                string("user_id", "Filter to one user.")
                string("guild_id", "Filter to one guild.")
                stringArray("sku_ids", "Filter to these SKU snowflakes.")
                boolean("exclude_ended", "Omit expired entitlements.", default = false)
                integer("limit", "Maximum entitlements to return.", min = 1, max = 100, default = 100)
                string("after", "Return entitlements after this snowflake.")
                string("application_id", "Override the application id.")
            },
        ),
        ToolSpec(
            "discord_dev_get_entitlement",
            "Read one entitlement.",
            jsonSchema {
                string("entitlement_id", "Entitlement snowflake.", required = true)
                string("application_id", "Override the application id.")
            },
        ),
        ToolSpec(
            "discord_dev_create_test_entitlement",
            "Grant a test entitlement to a user or guild, for exercising premium paths without a purchase.",
            jsonSchema {
                string("sku_id", "SKU snowflake to grant.", required = true)
                string("owner_id", "User or guild snowflake receiving it.", required = true)
                string("owner_type", "Owner kind.", enum = listOf("guild", "user"), required = true)
                string("application_id", "Override the application id.")
            },
        ),
        ToolSpec(
            "discord_dev_delete_test_entitlement",
            "Revoke a test entitlement.",
            jsonSchema {
                string("entitlement_id", "Entitlement snowflake.", required = true)
                string("application_id", "Override the application id.")
            },
        ),
    )

    override suspend fun invoke(name: String, args: JsonObject): JsonElement = when (name) {
        "discord_dev_get_application" -> getApplication()
        "discord_dev_update_application" -> updateApplication(args)
        "discord_dev_create_application" -> createApplication(args)
        "discord_dev_get_bot_user" -> getBotUser()
        "discord_dev_update_bot_user" -> updateBotUser(args)
        "discord_dev_list_commands" -> listCommands(args)
        "discord_dev_create_command" -> createCommand(args)
        "discord_dev_get_command" -> getCommand(args)
        "discord_dev_update_command" -> updateCommand(args)
        "discord_dev_delete_command" -> deleteCommand(args)
        "discord_dev_bulk_overwrite_commands" -> bulkOverwriteCommands(args)
        "discord_dev_list_command_permissions" -> listCommandPermissions(args)
        "discord_dev_set_command_permissions" -> setCommandPermissions(args)
        "discord_dev_set_install_params" -> setInstallParams(args)
        "discord_dev_build_install_url" -> buildInstallUrl(args)
        "discord_dev_list_skus" -> listSkus(args)
        "discord_dev_list_entitlements" -> listEntitlements(args)
        "discord_dev_get_entitlement" -> getEntitlement(args)
        "discord_dev_create_test_entitlement" -> createTestEntitlement(args)
        "discord_dev_delete_test_entitlement" -> deleteTestEntitlement(args)
        else -> throw IllegalArgumentException("unknown tool '$name' for integration '$id'")
    }

    // -----------------------------------------------------------------------
    // Application
    // -----------------------------------------------------------------------

    private suspend fun getApplication(): JsonElement {
        val app: DiscordApplication = call(
            "GET",
            listOf("applications", "@me"),
            bucket = "GET /applications/@me",
        ).decode()
        return SororaJson.encodeToJsonElement(app)
    }

    private suspend fun updateApplication(args: JsonObject): JsonElement {
        val patch = buildJsonObject {
            args.strOrNull("description")?.let { put("description", it) }
            args.strOrNull("interactions_endpoint_url")?.let { put("interactions_endpoint_url", it) }
            args.strOrNull("custom_install_url")?.let { put("custom_install_url", it) }
            args.strOrNull("icon")?.let { put("icon", it) }
            args.strOrNull("cover_image")?.let { put("cover_image", it) }
            args.intOrNull("flags")?.let { put("flags", it) }
            args.stringsOrNull("tags")?.let { tags ->
                put("tags", JsonArray(tags.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            }
            args.objOrNull("install_params")?.let { put("install_params", it) }
            args.objOrNull("integration_types_config")?.let { put("integration_types_config", it) }
            args.objOrNull("extra")?.forEach { (key, value) -> put(key, value) }
        }
        require(patch.isNotEmpty()) { "discord_dev_update_application needs at least one field to change" }

        val app: DiscordApplication = call(
            "PATCH",
            listOf("applications", "@me"),
            body = patch,
            bucket = "PATCH /applications/@me",
        ).decode()
        return SororaJson.encodeToJsonElement(app)
    }

    /**
     * Discord has no bot-token route for creating an application. This calls the
     * portal's own endpoint with a user bearer token, which is why [userTokenKey]
     * must be configured; with a bot token it would only ever return 401.
     */
    private suspend fun createApplication(args: JsonObject): JsonElement {
        checkNotNull(userTokenKey) {
            "creating an application needs a user OAuth2 token: construct DiscordDevPortal with userTokenKey, " +
                "or create the application at https://discord.com/developers/applications"
        }
        val app: DiscordApplication = call(
            "POST",
            listOf("applications"),
            body = buildJsonObject {
                put("name", args.str("name"))
                args.strOrNull("team_id")?.let { put("team_id", it) }
            },
            auth = Auth.BEARER,
            bucket = "POST /applications",
        ).decode()
        return SororaJson.encodeToJsonElement(app)
    }

    private suspend fun getBotUser(): JsonElement {
        val user: DiscordUser = call("GET", listOf("users", "@me"), bucket = "GET /users/@me").decode()
        return SororaJson.encodeToJsonElement(user)
    }

    private suspend fun updateBotUser(args: JsonObject): JsonElement {
        val patch = buildJsonObject {
            args.strOrNull("username")?.let { put("username", it) }
            args.strOrNull("avatar")?.let { put("avatar", it) }
            args.strOrNull("banner")?.let { put("banner", it) }
        }
        require(patch.isNotEmpty()) { "discord_dev_update_bot_user needs at least one field to change" }
        val user: DiscordUser = call(
            "PATCH",
            listOf("users", "@me"),
            body = patch,
            bucket = "PATCH /users/@me",
        ).decode()
        return SororaJson.encodeToJsonElement(user)
    }

    // -----------------------------------------------------------------------
    // Application commands
    // -----------------------------------------------------------------------

    private suspend fun listCommands(args: JsonObject): JsonElement {
        val commands: List<ApplicationCommand> = call(
            "GET",
            commandPath(args, applicationId(args)),
            query = mapOf("with_localizations" to args.bool("with_localizations", false).toString()),
            bucket = "GET /applications/{app}/commands",
        ).decode()
        return SororaJson.encodeToJsonElement(commands)
    }

    private suspend fun createCommand(args: JsonObject): JsonElement {
        val command: ApplicationCommand = call(
            "POST",
            commandPath(args, applicationId(args)),
            body = commandBody(args),
            bucket = "POST /applications/{app}/commands",
        ).decode()
        return SororaJson.encodeToJsonElement(command)
    }

    private suspend fun getCommand(args: JsonObject): JsonElement {
        val command: ApplicationCommand = call(
            "GET",
            commandPath(args, applicationId(args)) + args.str("command_id"),
            bucket = "GET /applications/{app}/commands/{id}",
        ).decode()
        return SororaJson.encodeToJsonElement(command)
    }

    private suspend fun updateCommand(args: JsonObject): JsonElement {
        val command: ApplicationCommand = call(
            "PATCH",
            commandPath(args, applicationId(args)) + args.str("command_id"),
            body = commandBody(args),
            bucket = "PATCH /applications/{app}/commands/{id}",
        ).decode()
        return SororaJson.encodeToJsonElement(command)
    }

    private suspend fun deleteCommand(args: JsonObject): JsonElement {
        call(
            "DELETE",
            commandPath(args, applicationId(args)) + args.str("command_id"),
            bucket = "DELETE /applications/{app}/commands/{id}",
        ).orThrow()
        return ok("command ${args.str("command_id")} deleted")
    }

    private suspend fun bulkOverwriteCommands(args: JsonObject): JsonElement {
        val commands = args["commands"] as? JsonArray
            ?: throw IllegalArgumentException("parameter 'commands' must be an array of command objects")
        val result: List<ApplicationCommand> = call(
            "PUT",
            commandPath(args, applicationId(args)),
            body = commands,
            bucket = "PUT /applications/{app}/commands",
        ).decode()
        return SororaJson.encodeToJsonElement(result)
    }

    private suspend fun listCommandPermissions(args: JsonObject): JsonElement {
        val appId = applicationId(args)
        val guildId = args.str("guild_id")
        val commandId = args.strOrNull("command_id")
        val path = listOf("applications", appId, "guilds", guildId, "commands") +
            (if (commandId != null) listOf(commandId, "permissions") else listOf("permissions"))
        val result = call("GET", path, bucket = "GET /applications/{app}/guilds/{guild}/commands/permissions").orThrow()
        return result.json()
    }

    private suspend fun setCommandPermissions(args: JsonObject): JsonElement {
        checkNotNull(userTokenKey) {
            "writing command permissions needs a user OAuth2 token with applications.commands.permissions.update: " +
                "construct DiscordDevPortal with userTokenKey"
        }
        val permissions = args["permissions"] as? JsonArray
            ?: throw IllegalArgumentException("parameter 'permissions' must be an array")
        val result = call(
            "PUT",
            listOf(
                "applications", applicationId(args), "guilds", args.str("guild_id"),
                "commands", args.str("command_id"), "permissions",
            ),
            body = buildJsonObject { put("permissions", permissions) },
            auth = Auth.BEARER,
            bucket = "PUT /applications/{app}/guilds/{guild}/commands/{id}/permissions",
        ).orThrow()
        return result.json()
    }

    // -----------------------------------------------------------------------
    // Install surface
    // -----------------------------------------------------------------------

    private suspend fun setInstallParams(args: JsonObject): JsonElement {
        val scopes = args.stringsOrNull("scopes")
            ?: throw IllegalArgumentException("missing required parameter 'scopes'")
        val app: DiscordApplication = call(
            "PATCH",
            listOf("applications", "@me"),
            body = buildJsonObject {
                put(
                    "install_params",
                    buildJsonObject {
                        put("scopes", JsonArray(scopes.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                        put("permissions", args.str("permissions"))
                    },
                )
            },
            bucket = "PATCH /applications/@me",
        ).decode()
        return SororaJson.encodeToJsonElement(app)
    }

    private suspend fun buildInstallUrl(args: JsonObject): JsonElement {
        val appId = applicationId(args)
        var scopes = args.stringsOrNull("scopes")
        var permissions = args.strOrNull("permissions")
        if (scopes == null || permissions == null) {
            val app: DiscordApplication = call(
                "GET",
                listOf("applications", "@me"),
                bucket = "GET /applications/@me",
            ).decode()
            scopes = scopes ?: app.installParams?.scopes ?: listOf("bot", "applications.commands")
            permissions = permissions ?: app.installParams?.permissions ?: "0"
        }

        val url = "https://discord.com/oauth2/authorize".toHttpUrl().newBuilder()
            .addQueryParameter("client_id", appId)
            .addQueryParameter("scope", scopes.joinToString(" "))
            .addQueryParameter("permissions", permissions)
            .apply {
                args.strOrNull("guild_id")?.let { addQueryParameter("guild_id", it) }
                if (args.bool("disable_guild_select", false)) {
                    addQueryParameter("disable_guild_select", "true")
                }
            }
            .build()

        return buildJsonObject {
            put("url", url.toString())
            put("scopes", JsonArray(scopes.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            put("permissions", permissions)
        }
    }

    // -----------------------------------------------------------------------
    // Monetisation
    // -----------------------------------------------------------------------

    private suspend fun listSkus(args: JsonObject): JsonElement {
        val skus: List<DiscordSku> = call(
            "GET",
            listOf("applications", applicationId(args), "skus"),
            bucket = "GET /applications/{app}/skus",
        ).decode()
        return SororaJson.encodeToJsonElement(skus)
    }

    private suspend fun listEntitlements(args: JsonObject): JsonElement {
        val entitlements: List<DiscordEntitlement> = call(
            "GET",
            listOf("applications", applicationId(args), "entitlements"),
            query = mapOf(
                "user_id" to args.strOrNull("user_id"),
                "guild_id" to args.strOrNull("guild_id"),
                "sku_ids" to args.stringsOrNull("sku_ids")?.joinToString(","),
                "exclude_ended" to args.bool("exclude_ended", false).toString(),
                "limit" to (args.intOrNull("limit") ?: 100).toString(),
                "after" to args.strOrNull("after"),
            ),
            bucket = "GET /applications/{app}/entitlements",
        ).decode()
        return SororaJson.encodeToJsonElement(entitlements)
    }

    private suspend fun getEntitlement(args: JsonObject): JsonElement {
        val entitlement: DiscordEntitlement = call(
            "GET",
            listOf("applications", applicationId(args), "entitlements", args.str("entitlement_id")),
            bucket = "GET /applications/{app}/entitlements/{id}",
        ).decode()
        return SororaJson.encodeToJsonElement(entitlement)
    }

    private suspend fun createTestEntitlement(args: JsonObject): JsonElement {
        val ownerType = when (args.str("owner_type")) {
            "guild" -> 1
            "user" -> 2
            else -> throw IllegalArgumentException("owner_type must be 'guild' or 'user'")
        }
        val result = call(
            "POST",
            listOf("applications", applicationId(args), "entitlements"),
            body = buildJsonObject {
                put("sku_id", args.str("sku_id"))
                put("owner_id", args.str("owner_id"))
                put("owner_type", ownerType)
            },
            bucket = "POST /applications/{app}/entitlements",
        ).orThrow()
        return result.json()
    }

    private suspend fun deleteTestEntitlement(args: JsonObject): JsonElement {
        call(
            "DELETE",
            listOf("applications", applicationId(args), "entitlements", args.str("entitlement_id")),
            bucket = "DELETE /applications/{app}/entitlements/{id}",
        ).orThrow()
        return ok("test entitlement ${args.str("entitlement_id")} revoked")
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private fun commandPath(args: JsonObject, appId: String): List<String> {
        val guildId = args.strOrNull("guild_id")
        return if (guildId == null) {
            listOf("applications", appId, "commands")
        } else {
            listOf("applications", appId, "guilds", guildId, "commands")
        }
    }

    private fun commandBody(args: JsonObject): JsonObject = buildJsonObject {
        args.strOrNull("name")?.let { put("name", it) }
        args.strOrNull("description")?.let { put("description", it) }
        args.intOrNull("type")?.let { put("type", it) }
        (args["options"] as? JsonArray)?.let { put("options", it) }
        args.strOrNull("default_member_permissions")?.let { put("default_member_permissions", it) }
        args.boolOrNull("dm_permission")?.let { put("dm_permission", it) }
        args.boolOrNull("nsfw")?.let { put("nsfw", it) }
        args.objOrNull("name_localizations")?.let { put("name_localizations", it) }
        args.objOrNull("description_localizations")?.let { put("description_localizations", it) }
        (args["contexts"] as? JsonArray)?.let { put("contexts", it) }
        (args["integration_types"] as? JsonArray)?.let { put("integration_types", it) }
        args.objOrNull("extra")?.forEach { (key, value) -> put(key, value) }
    }

    /** Resolves and caches the application id, so callers never have to know it. */
    private suspend fun applicationId(args: JsonObject): String {
        args.strOrNull("application_id")?.let { return it }
        cachedApplicationId?.let { return it }
        return appIdMutex.withLock {
            cachedApplicationId ?: run {
                val app: DiscordApplication = call(
                    "GET",
                    listOf("applications", "@me"),
                    bucket = "GET /applications/@me",
                ).decode()
                app.id.also { cachedApplicationId = it }
            }
        }
    }

    private enum class Auth { BOT, BEARER }

    private suspend fun call(
        method: String,
        path: List<String>,
        query: Map<String, String?> = emptyMap(),
        body: JsonElement? = null,
        auth: Auth = Auth.BOT,
        bucket: String,
    ): HttpResult {
        val url = base.newBuilder().apply {
            path.forEach { addPathSegment(it) }
            query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()

        val key = when (auth) {
            Auth.BOT -> tokenKey
            Auth.BEARER -> checkNotNull(userTokenKey) { "no user token key configured" }
        }
        val prefix = if (auth == Auth.BOT) "Bot" else "Bearer"

        val request = withSecret(key) { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "$prefix $token")
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .method(method, body?.let { jsonBody(it) } ?: if (method == "GET" || method == "DELETE") null else EmptyBody)
                .build()
        }
        return client.exchange(request, limiters.bucket(bucket))
    }

    private suspend fun <T> withSecret(key: String, block: suspend (String) -> T): T {
        val vault = vault ?: error("discord developer portal is not connected")
        val grant = grant ?: error("discord developer portal is not connected")
        require(grant.isValid()) { "grant for '${grant.capabilityId}' has expired" }
        return vault.withSecret(key, grant) { bytes -> block(String(bytes, Charsets.UTF_8)) }
    }
}

/** Shared schema for command create and update; update additionally needs the command id. */
private fun commandSchema(includeCommandId: Boolean): String = jsonSchema {
    if (includeCommandId) string("command_id", "Command snowflake to update.", required = true)
    string("name", "Command name; lowercase, 1-32 characters for chat-input commands.", required = !includeCommandId)
    string("description", "Description shown in the command picker. Required for chat-input commands.")
    integer("type", "1 chat input, 2 user context menu, 3 message context menu.", default = 1)
    objArray("options", "Command option objects, including nested subcommands and groups.")
    string("default_member_permissions", "Permission bitfield as a decimal string; '0' hides the command from everyone by default.")
    boolean("dm_permission", "Whether the command is usable in DMs. Global commands only.")
    boolean("nsfw", "Mark as age-restricted.")
    obj("name_localizations", "Locale to localised name.")
    obj("description_localizations", "Locale to localised description.")
    objArray("contexts", "Interaction contexts where the command is available.")
    objArray("integration_types", "Install contexts the command belongs to.")
    string("guild_id", "Register in this guild instead of globally. Guild commands appear immediately.")
    string("application_id", "Override the application id.")
    obj("extra", "Any further command fields, merged last and passed through verbatim.")
}

// ---------------------------------------------------------------------------
// Payloads
// ---------------------------------------------------------------------------

@Serializable
internal data class DiscordInstallParams(
    val scopes: List<String> = emptyList(),
    val permissions: String = "0",
)

@Serializable
internal data class DiscordApplication(
    val id: String,
    val name: String,
    val description: String = "",
    val icon: String? = null,
    @SerialName("bot_public") val botPublic: Boolean = false,
    @SerialName("bot_require_code_grant") val botRequireCodeGrant: Boolean = false,
    val flags: Long = 0,
    val tags: List<String> = emptyList(),
    @SerialName("install_params") val installParams: DiscordInstallParams? = null,
    @SerialName("custom_install_url") val customInstallUrl: String? = null,
    @SerialName("interactions_endpoint_url") val interactionsEndpointUrl: String? = null,
    @SerialName("privacy_policy_url") val privacyPolicyUrl: String? = null,
    @SerialName("terms_of_service_url") val termsOfServiceUrl: String? = null,
    val owner: DiscordUser? = null,
    val bot: DiscordUser? = null,
    @SerialName("guild_id") val guildId: String? = null,
    @SerialName("approximate_guild_count") val approximateGuildCount: Int? = null,
)

@Serializable
internal data class ApplicationCommand(
    val id: String,
    val type: Int = 1,
    @SerialName("application_id") val applicationId: String,
    @SerialName("guild_id") val guildId: String? = null,
    val name: String,
    val description: String = "",
    val options: List<JsonObject> = emptyList(),
    @SerialName("default_member_permissions") val defaultMemberPermissions: String? = null,
    @SerialName("dm_permission") val dmPermission: Boolean? = null,
    val nsfw: Boolean = false,
    val version: String? = null,
)

@Serializable
internal data class DiscordSku(
    val id: String,
    val type: Int,
    @SerialName("application_id") val applicationId: String,
    val name: String,
    val slug: String? = null,
    val flags: Long = 0,
)

@Serializable
internal data class DiscordEntitlement(
    val id: String,
    @SerialName("sku_id") val skuId: String,
    @SerialName("application_id") val applicationId: String,
    @SerialName("user_id") val userId: String? = null,
    @SerialName("guild_id") val guildId: String? = null,
    val type: Int = 0,
    val deleted: Boolean = false,
    @SerialName("starts_at") val startsAt: String? = null,
    @SerialName("ends_at") val endsAt: String? = null,
    val consumed: Boolean? = null,
)

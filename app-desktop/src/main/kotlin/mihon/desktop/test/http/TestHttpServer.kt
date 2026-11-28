package mihon.desktop.test.http

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import mihon.desktop.migration.BatchMigrationRequest
import mihon.desktop.migration.DesktopBatchMigrationController
import mihon.desktop.test.navigation.TestNavigationController
import mihon.desktop.test.state.applicationState
import mihon.desktop.test.state.downloadState
import mihon.desktop.test.state.historyState
import mihon.desktop.test.state.readerState
import mihon.desktop.test.state.updatesState
import mihon.desktop.tracking.TrackingTestFailureCode
import mihon.desktop.tracking.TrackingTestModeController
import mihon.desktop.tracking.TrackingTestState
import mihon.desktop.ui.browse.SourceBrowseTestFailureCode
import mihon.desktop.ui.browse.SourceBrowseTestModeBridge
import mihon.desktop.ui.browse.SourceBrowseTestSnapshot
import mihon.desktop.ui.settings.DesktopUpdateIntent
import mihon.desktop.ui.settings.DesktopUpdateScreenModel
import mihon.desktop.ui.settings.presentation
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

object MigrationBatchTestBridge {
    @Volatile
    var controller: DesktopBatchMigrationController? = null
}

object TrackingTestBridge {
    private val value = AtomicReference<TrackingTestModeController?>()
    var controller: TrackingTestModeController?
        get() = value.get()
        set(controller) {
            value.set(controller)
        }

    fun install(controller: TrackingTestModeController) {
        value.set(controller)
    }

    fun clear(expected: TrackingTestModeController): Boolean = value.compareAndSet(expected, null)
}

private fun parseJsonBody(body: String): Map<String, String> {
    if (body.isBlank()) return emptyMap()
    return try {
        Json.parseToJsonElement(body).jsonObject.mapValues { (_, value) ->
            when (value) {
                is JsonPrimitive -> value.contentOrNull ?: value.toString()
                is JsonObject -> value.toString()
                else -> value.toString()
            }
        }
    } catch (_: Exception) {
        emptyMap()
    }
}

private fun parseReaderFixtureSpec(params: Map<String, String>): ReaderTestFixtureSpec {
    fun integerParameter(name: String, default: Int): Int {
        val raw = params[name] ?: return default
        return raw.toIntOrNull() ?: throw IllegalArgumentException("$name must be an integer")
    }

    val sourceValue = params["readerFixture"] ?: ReaderTestFixtureSource.DOWNLOADED_DIRECTORY.wireName
    val source = ReaderTestFixtureSource.fromWireName(sourceValue)
        ?: throw IllegalArgumentException("Unknown readerFixture: $sourceValue")
    val formatValue = params["format"] ?: ReaderTestImageFormat.JPEG.wireName
    val format = ReaderTestImageFormat.fromWireName(formatValue)
        ?: throw IllegalArgumentException("Unsupported reader fixture format: $formatValue")
    val partialPageCount = params["partialPageCount"]?.toIntOrNull()
        ?: if (params.containsKey(
                "partialPageCount",
            )
        ) {
            throw IllegalArgumentException("partialPageCount must be an integer")
        } else {
            null
        }
    val offline = params["offline"]?.let { raw ->
        raw.toBooleanStrictOrNull() ?: throw IllegalArgumentException("offline must be true or false")
    } ?: false
    return ReaderTestFixtureSpec(
        source = source,
        pageCount = integerParameter("pageCount", 3),
        width = integerParameter("width", 16),
        height = integerParameter("height", 24),
        format = format,
        partialPageCount = partialPageCount,
        offline = offline,
        widePageIndex = params["widePageIndex"]?.let {
            it.toIntOrNull() ?: throw IllegalArgumentException("widePageIndex must be an integer")
        },
    )
}

private fun ReaderTestFixtureDescriptor.toJson(): JsonObject = buildJsonObject {
    put("source", JsonPrimitive(spec.source.wireName))
    put("pageCount", JsonPrimitive(spec.pageCount))
    put("width", JsonPrimitive(spec.width))
    put("height", JsonPrimitive(spec.height))
    put("format", JsonPrimitive(spec.format.wireName))
    put("partialPageCount", spec.partialPageCount?.let(::JsonPrimitive) ?: JsonNull)
    put("offline", JsonPrimitive(spec.offline))
    spec.widePageIndex?.let { put("widePageIndex", JsonPrimitive(it)) }
}

internal fun actionHistoryParams(
    action: String,
    params: Map<String, String>,
): Map<String, String> {
    val sensitiveKeys = when (action) {
        "setting_security_enable" -> setOf("passphrase", "confirmation")
        "setting_security_disable", "setting_security_delay" -> setOf("currentPassphrase")
        "setting_security_change_passphrase" -> setOf("currentPassphrase", "replacement", "confirmation")
        "setting_import_cloudflare_cookie" -> setOf("value")
        "source_login_complete" -> setOf("cookieHeader")
        "tracking_login" -> setOf("password", "apiKey", "code")
        else -> emptySet()
    }
    return params.mapValues { (key, value) -> if (key in sensitiveKeys) "<redacted>" else value }
}

private fun jsonText(value: JsonObject) = Json.encodeToString(JsonObject.serializer(), value)

private val nestedScreenActions = mapOf(
    "SettingsScreen" to "open_settings",
    "GeneralSettingsScreen" to "open_general_settings",
    "DownloadSettingsScreen" to "open_download_settings",
    "BackupSettingsScreen" to "open_backup_settings",
    "ExtensionListScreen" to "open_extensions",
    "MigrationSearchScreen" to "open_migration",
    "TrackingSettingsScreen" to "open_tracking",
    "SecuritySettingsScreen" to "open_security_settings",
)

internal fun nestedTestScreenAction(screenId: String): String? = nestedScreenActions[screenId]

internal fun currentTestStateJson(updateModel: DesktopUpdateScreenModel? = null): String {
    val state = applicationState
    val dlState = downloadState
    val upState = updatesState
    val histState = historyState
    val migrationQueues = MigrationBatchTestBridge.controller?.queues?.value?.size ?: 0
    val downloads = DownloadTestModeBridge.controller?.snapshot()
    val updates = UpdatesTestModeBridge.controller?.snapshot()
    val history = HistoryTestModeBridge.controller?.snapshot()
    val backup = BackupTestModeBridge.controller?.snapshot()
    val settings = SettingsTestModeBridge.controller?.snapshot()
    val tracking = TrackingTestBridge.controller?.snapshot()
    val authors = AuthorArchiveTestModeBridge.controller?.snapshot()
    return jsonText(
        buildJsonObject {
            put("currentScreen", JsonPrimitive(state.currentScreen.value ?: "HomeScreen"))
            put("isLoading", JsonPrimitive(state.isLoading.value))
            put("appLocked", JsonPrimitive(state.appLocked.value))
            put("notifications", JsonArray(emptyList()))
            put("screens", JsonArray(state.screens.value.map(::JsonPrimitive)))
            put("actions", JsonArray(state.actions.value.map(::JsonPrimitive)))
            put("testMode", JsonPrimitive(state.testMode))
            put("downloadQueueSize", JsonPrimitive(downloads?.rows?.size ?: dlState.queueSize))
            put("downloadsPaused", JsonPrimitive(downloads?.paused ?: dlState.isPaused))
            put("updateCount", JsonPrimitive(updates?.rows?.size ?: upState.count))
            put("hasUnreadUpdates", JsonPrimitive(updates?.rows?.any { !it.read } ?: upState.hasUnread))
            put("historyCount", JsonPrimitive(history?.rows?.size ?: histState.count))
            put("migrationQueueCount", JsonPrimitive(migrationQueues))
            val update = updateModel?.state?.value?.presentation()
            put("updateStatus", update?.status?.let(::JsonPrimitive) ?: JsonNull)
            put("updateProgress", update?.progress?.let(::JsonPrimitive) ?: JsonNull)
            put("updateReleasePage", update?.releasePage?.let(::JsonPrimitive) ?: JsonNull)
            put("timestamp", JsonPrimitive(Instant.now().toString()))
            put(
                "updates",
                updates?.let {
                    Json.encodeToJsonElement(UpdatesTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "downloads",
                downloads?.let {
                    Json.encodeToJsonElement(DownloadTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "history",
                history?.let {
                    Json.encodeToJsonElement(HistoryTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "backup",
                backup?.let {
                    Json.encodeToJsonElement(BackupTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "settings",
                settings?.let {
                    Json.encodeToJsonElement(SettingsTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "tracking",
                tracking?.let {
                    Json.encodeToJsonElement(TrackingTestState.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "authors",
                authors?.let {
                    Json.encodeToJsonElement(AuthorArchiveTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "extension",
                SourceExtensionTestModeBridge.controller?.snapshot()?.let {
                    Json.encodeToJsonElement(SourceExtensionTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "browse",
                BrowseSearchTestModeBridge.controller?.snapshot()?.let {
                    Json.encodeToJsonElement(BrowseSearchTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "source",
                SourceBrowseTestModeBridge.port?.snapshot()?.let {
                    Json.encodeToJsonElement(SourceBrowseTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "library",
                LibraryMangaTestModeBridge.controller?.snapshot()?.let {
                    Json.encodeToJsonElement(LibraryTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
            put(
                "detail",
                LibraryMangaTestModeBridge.controller?.detailSnapshot()?.let {
                    Json.encodeToJsonElement(MangaDetailTestSnapshot.serializer(), it)
                } ?: JsonNull,
            )
        },
    )
}

private fun actionJson(
    action: String,
    success: Boolean,
    error: String? = null,
    settings: kotlinx.serialization.json.JsonElement = JsonNull,
    backup: kotlinx.serialization.json.JsonElement = JsonNull,
    history: kotlinx.serialization.json.JsonElement = JsonNull,
    updates: kotlinx.serialization.json.JsonElement = JsonNull,
    downloads: kotlinx.serialization.json.JsonElement = JsonNull,
    extension: kotlinx.serialization.json.JsonElement = JsonNull,
    browse: kotlinx.serialization.json.JsonElement = JsonNull,
    source: kotlinx.serialization.json.JsonElement = JsonNull,
    library: kotlinx.serialization.json.JsonElement = JsonNull,
    detail: kotlinx.serialization.json.JsonElement = JsonNull,
    tracking: kotlinx.serialization.json.JsonElement = JsonNull,
    authors: kotlinx.serialization.json.JsonElement = JsonNull,
) = buildJsonObject {
    put("success", JsonPrimitive(success))
    put("action", JsonPrimitive(action))
    put("error", error?.let(::JsonPrimitive) ?: JsonNull)
    put("timestamp", JsonPrimitive(Instant.now().toString()))
    put("settings", settings)
    put("backup", backup)
    put("history", history)
    put("updates", updates)
    put("downloads", downloads)
    put("extension", extension)
    put("browse", browse)
    put("source", source)
    put("library", library)
    put("detail", detail)
    put("tracking", tracking)
    put("authors", authors)
}

/**
 * Configure HTTP test routes.
 */
internal fun Application.testHttpServer(
    updateModel: DesktopUpdateScreenModel? = runCatching { Injekt.get<DesktopUpdateScreenModel>() }.getOrNull(),
    platformAcceptanceController: DesktopPlatformAcceptanceController? = null,
    syncPanel: mihon.data.sync.runtime.SyncPanel? = null,
    syncSecureStore: mihon.domain.sync.security.SyncSecureStore? = null,
    onShutdownRequested: () -> Unit = {},
    sourceBrowserFixture: () -> SourceBrowserTestFixture? = { null },
) {
    routing {
        syncTestRoutes(syncPanel, syncSecureStore)
        historyCatalogTestRoutes()
        sourceBrowserTestRoutes(sourceBrowserFixture)
        // Health check
        get("/test/health") {
            call.respondText(
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            ) {
                """{"status": "ok", "timestamp": "${Instant.now()}"}"""
            }
        }

        post("/test/shutdown") {
            call.respondText(
                text = """{"success":true}""",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.Accepted,
            )
            onShutdownRequested()
        }

        get("/test/reader/fixture-content/{token}/{page}") {
            val token = call.parameters["token"]
            val page = call.parameters["page"]
            val pageIndex = page
                ?.takeIf { it.endsWith(".jpg", ignoreCase = true) }
                ?.substringBeforeLast('.')
                ?.toIntOrNull()
            val bytes = if (token != null && pageIndex != null) {
                ReaderIoTestModeBridge.controller?.onlineImage(token, pageIndex)
            } else {
                null
            }
            if (bytes == null) {
                call.respondText(
                    """{"success":false,"error":"READER_FIXTURE_PAGE_NOT_FOUND"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.NotFound,
                )
                return@get
            }
            call.respondBytes(bytes, ContentType.Image.JPEG, HttpStatusCode.OK)
        }

        // Get current application state
        get("/test/state") {
            call.respondText(
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            ) { currentTestStateJson(updateModel) }
        }

        platformAcceptanceController?.let { controller ->
            post("/test/platform-acceptance/share/{kind}") {
                val kind = when (call.parameters["kind"]?.lowercase()) {
                    "text" -> PlatformShareKind.TEXT
                    "file" -> PlatformShareKind.FILE
                    else -> {
                        call.respondText(
                            """{"accepted":false,"failure":"INVALID_KIND"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.BadRequest,
                        )
                        return@post
                    }
                }
                val result = controller.share(
                    call.request.headers[PLATFORM_ACCEPTANCE_TOKEN_HEADER],
                    kind,
                )
                val status = when (result.failure) {
                    null -> HttpStatusCode.OK
                    PlatformAcceptanceFailure.MISSING_TOKEN -> HttpStatusCode.Unauthorized
                    PlatformAcceptanceFailure.INVALID_TOKEN -> HttpStatusCode.Forbidden
                    PlatformAcceptanceFailure.TOKEN_ALREADY_USED -> HttpStatusCode.Conflict
                    PlatformAcceptanceFailure.TERMINAL_TIMEOUT -> HttpStatusCode.GatewayTimeout
                }
                call.respondText(
                    Json.encodeToString(PlatformShareAcceptanceResult.serializer(), result),
                    ContentType.Application.Json,
                    status,
                )
            }
        }

        // Get list of available screens
        get("/test/screens") {
            call.respondText(
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            ) {
                val screens = TestNavigationController.getAvailableScreens().map { screen ->
                    """{"id":"$screen","name":"$screen"}"""
                }
                "[${screens.joinToString(",")}]"
            }
        }

        // Navigate to a screen (triggers actual UI navigation)
        post("/test/navigate/{screen}") {
            val screenId = call.parameters["screen"] ?: "HomeScreen"

            // First try to get a tab for this screenId
            val tab = TestNavigationController.getTabOrNull(screenId)

            if (tab != null) {
                // This is a tab - navigate to it
                TestNavigationController.navigateToTab(screenId)
                applicationState.setCurrentScreen(screenId)
                applicationState.recordAction(
                    "navigate",
                    mapOf("screen" to screenId, "type" to "tab", "success" to true),
                )
                call.respondText(
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.OK,
                ) {
                    """{"success":true,"newScreen":"$screenId","type":"tab","tabFound":true""" +
                        ""","timestamp":"${Instant.now()}"}"""
                }
            } else {
                // Check if this is a known screen that needs special navigation
                // DEBUG: Record in action history
                applicationState.recordAction(
                    "DEBUG_screenMapCheck",
                    mapOf(
                        "screenId" to screenId,
                        "inMap" to (nestedTestScreenAction(screenId) != null).toString(),
                    ),
                )

                val action = nestedTestScreenAction(screenId)
                if (action != null) {
                    // First navigate to MoreTab
                    TestNavigationController.navigateToTab("MoreTab")
                    // Then trigger the screen navigation via shared state
                    applicationState.setCurrentScreen(screenId)
                    applicationState.recordAction(
                        "navigate",
                        mapOf("screen" to screenId, "type" to "nested", "action" to action),
                    )
                    // Set the pending screen navigation for MoreRootScreen to pick up
                    mihon.desktop.ui.settings.TestScreenNavigator.navigateTo(action)
                    call.respondText(
                        contentType = ContentType.Application.Json,
                        status = HttpStatusCode.OK,
                    ) {
                        """{"success":true,"newScreen":"$screenId","type":"nested"""" +
                            ""","note":"Navigate to MoreTab first, then trigger action"""" +
                            ""","timestamp":"${Instant.now()}"}"""
                    }
                } else {
                    // Unknown screen
                    applicationState.recordAction(
                        "navigate",
                        mapOf("screen" to screenId, "success" to false, "error" to "Unknown screen: $screenId"),
                    )
                    call.respondText(
                        contentType = ContentType.Application.Json,
                        status = HttpStatusCode.OK,
                    ) {
                        """{"success":false,"newScreen":"$screenId","error":"Unknown screen: $screenId"""" +
                            ""","timestamp":"${Instant.now()}"}"""
                    }
                }
            }
        }

        // Execute a test action
        post("/test/action/{action}") {
            val action = call.parameters["action"] ?: ""
            val body = try {
                call.receiveText()
            } catch (e: Exception) {
                "{}"
            }

            val params = parseJsonBody(body)

            applicationState.recordAction(action, actionHistoryParams(action, params))

            if (action == "authors_state" || action.startsWith("author_")) {
                val controller = AuthorArchiveTestModeBridge.controller
                if (controller == null) {
                    call.respondText(
                        jsonText(actionJson(action, false, "AUTHOR_ARCHIVE_OWNER_UNAVAILABLE")),
                        ContentType.Application.Json,
                        HttpStatusCode.ServiceUnavailable,
                    )
                    return@post
                }
                val result = controller.execute(action, params)
                val status = when (result.failureCode) {
                    null -> HttpStatusCode.OK
                    AuthorArchiveTestFailureCode.MISSING_PARAMETER,
                    AuthorArchiveTestFailureCode.INVALID_PARAMETER,
                    AuthorArchiveTestFailureCode.UNSUPPORTED_ACTION,
                    -> HttpStatusCode.BadRequest
                    AuthorArchiveTestFailureCode.ROW_NOT_FOUND -> HttpStatusCode.NotFound
                    AuthorArchiveTestFailureCode.OPERATION_REJECTED -> HttpStatusCode.Conflict
                    AuthorArchiveTestFailureCode.OWNER_CLOSED -> HttpStatusCode.ServiceUnavailable
                }
                call.respondText(
                    jsonText(
                        actionJson(
                            action = action,
                            success = result.success,
                            error = result.failureCode?.name,
                            authors = Json.encodeToJsonElement(AuthorArchiveTestSnapshot.serializer(), result.snapshot),
                        ),
                    ),
                    ContentType.Application.Json,
                    status,
                )
                return@post
            }

            if (action.startsWith("update_")) {
                val intent = when (action) {
                    "update_check" -> DesktopUpdateIntent.CHECK
                    "update_download" -> DesktopUpdateIntent.DOWNLOAD
                    "update_retry" -> DesktopUpdateIntent.RETRY
                    "update_confirm" -> DesktopUpdateIntent.CONFIRM
                    "update_decline" -> DesktopUpdateIntent.DECLINE
                    "update_cancel" -> DesktopUpdateIntent.CANCEL
                    else -> null
                }
                if (intent == null) {
                    call.respondText(
                        jsonText(actionJson(action, false, "UNKNOWN_UPDATE_ACTION")),
                        ContentType.Application.Json,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }
                if (updateModel == null) {
                    call.respondText(
                        jsonText(actionJson(action, false, "UPDATE_CONTROLLER_UNAVAILABLE")),
                        ContentType.Application.Json,
                        HttpStatusCode.ServiceUnavailable,
                    )
                    return@post
                }
                val accepted = updateModel.intent(intent)
                val status = if (accepted) HttpStatusCode.OK else HttpStatusCode.Conflict
                call.respondText(
                    jsonText(
                        actionJson(
                            action,
                            accepted == true,
                            if (accepted ==
                                true
                            ) {
                                null
                            } else {
                                "UPDATE_ACTION_REJECTED"
                            },
                        ),
                    ),
                    ContentType.Application.Json,
                    status,
                )
                return@post
            }

            val isBrowseAction =
                action == "browse_search" ||
                    action == "browse_select" ||
                    action == "source_login_start"
            val browseController = if (isBrowseAction) BrowseSearchTestModeBridge.controller else null
            if (isBrowseAction && browseController == null) {
                val error =
                    if (action == "source_login_start") {
                        "SOURCE_BROWSE_UNAVAILABLE"
                    } else {
                        "BROWSE_OWNER_UNAVAILABLE"
                    }
                call.respondText(
                    jsonText(actionJson(action, false, error)),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val browseResult = browseController?.execute(action, params)

            val isSourceLoginAction =
                action == "source_login_complete" ||
                    action == "source_login_cancel"
            val sourcePort = if (isSourceLoginAction) SourceBrowseTestModeBridge.port else null
            val browseSourceController =
                if (isSourceLoginAction) BrowseSearchTestModeBridge.controller else null
            if (isSourceLoginAction && sourcePort == null && browseSourceController == null) {
                call.respondText(
                    jsonText(actionJson(action, false, "SOURCE_BROWSE_UNAVAILABLE")),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val browseSourceResult = browseSourceController?.executeSourceLogin(action, params)
            val sourceResult =
                browseSourceResult ?: when {
                    sourcePort == null -> null
                    action == "source_login_complete" ->
                        sourcePort.submit(
                            attemptToken = params["attemptToken"],
                            cookieHeader = params["cookieHeader"],
                        )
                    else -> sourcePort.cancel(params["attemptToken"])
                }
            if (isSourceLoginAction && sourceResult == null) {
                call.respondText(
                    jsonText(actionJson(action, false, "SOURCE_BROWSE_UNAVAILABLE")),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }

            val isExtensionAction = action.startsWith("extension_")
            val extensionController = if (isExtensionAction) SourceExtensionTestModeBridge.controller else null
            if (isExtensionAction && extensionController == null) {
                call.respondText(
                    jsonText(actionJson(action, false, "Extension controller unavailable")),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val extensionResult = extensionController?.execute(action, params) { url ->
                platformAcceptanceController?.openWebsite(call.request.headers[PLATFORM_ACCEPTANCE_TOKEN_HEADER], url)
                    ?: mihon.desktop.platform.DesktopUrlOpener.open(url)
            }
            val isLibraryAction = action in setOf(
                "search", "filter", "sort", "select", "open_manga_detail",
                "addToLibrary", "removeFromLibrary", "detail_categories", "detail_chapter", "detail_cover", "download",
            )
            val libraryController = if (isLibraryAction) LibraryMangaTestModeBridge.controller else null
            if (isLibraryAction && libraryController == null) {
                call.respondText(
                    jsonText(actionJson(action, false, "LIBRARY_OWNER_UNAVAILABLE")),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val libraryResult = libraryController?.execute(action, params)
            val isDownloadAction = action.startsWith("downloads_")
            val downloadController = if (isDownloadAction) DownloadTestModeBridge.controller else null
            if (isDownloadAction && downloadController == null) {
                call.respondText(
                    jsonText(actionJson(action, false, "DOWNLOAD_OWNER_UNAVAILABLE")),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val downloadResult = downloadController?.execute(action, params)
            val isUpdatesAction = action.startsWith("updates_")
            val updatesController = if (isUpdatesAction) UpdatesTestModeBridge.controller else null
            if (isUpdatesAction && updatesController == null) {
                call.respondText(
                    jsonText(actionJson(action, false, "UPDATES_OWNER_UNAVAILABLE")),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val updatesResult = updatesController?.execute(action, params)
            val isHistoryAction = action.startsWith("history_")
            val historyController = if (isHistoryAction) HistoryTestModeBridge.controller else null
            if (isHistoryAction && historyController == null) {
                call.respondText(
                    jsonText(actionJson(action, false, "HISTORY_OWNER_UNAVAILABLE")),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val historyResult = historyController?.execute(action, params)
            val isBackupAction = action in setOf("backup_create", "backup_restore", "backup_cancel")
            val backupController = if (isBackupAction) BackupTestModeBridge.controller else null
            if (isBackupAction && backupController == null) {
                call.respondText(
                    jsonText(actionJson(action, false, "BACKUP_OWNER_UNAVAILABLE")),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val backupResult = backupController?.execute(action, params)
            val isSettingsAction = action.startsWith("setting_")
            val settingsController = if (isSettingsAction) SettingsTestModeBridge.controller else null
            if (isSettingsAction && settingsController == null) {
                call.respondText(
                    jsonText(actionJson(action, false, "SETTINGS_OWNER_UNAVAILABLE")),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val settingsResult = settingsController?.execute(action, params)
            val isTrackingAction = action.startsWith("tracking_")
            val trackingController = if (isTrackingAction) TrackingTestBridge.controller else null
            if (isTrackingAction && trackingController == null) {
                call.respondText(
                    jsonText(actionJson(action, false, "TRACKING_OWNER_UNAVAILABLE")),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val trackingResult = trackingController?.execute(action, params)

            // Process actions
            if (!isExtensionAction && !isLibraryAction && !isBrowseAction && !isSourceLoginAction &&
                !isDownloadAction && !isUpdatesAction && !isHistoryAction && !isBackupAction &&
                !isSettingsAction && !isTrackingAction
            ) {
                when (action) {
                    // Read chapter - open reader
                    "read_chapter", "start_reading" -> {
                        val mangaId = params["mangaId"]?.toLongOrNull()
                            ?: params["mangaIndex"]?.toLongOrNull()
                            ?: params["chapterId"]?.toLongOrNull()
                            ?: 0L
                        if (mangaId > 0) {
                            val chapterId = params["chapterId"]?.toLongOrNull() ?: mangaId
                            val chapterTitle = params["chapterTitle"] ?: "Chapter ${params["chapterIndex"] ?: 0}"
                            val dualPage = params["dualPage"]?.toBooleanStrictOrNull()
                            if (params.containsKey("dualPage") && dualPage == null) {
                                call.respondText(
                                    jsonText(actionJson(action, false, "INVALID_DUAL_PAGE")),
                                    ContentType.Application.Json,
                                    HttpStatusCode.BadRequest,
                                )
                                return@post
                            }
                            val fixtureController = ReaderIoTestModeBridge.controller
                            val fixture = if (fixtureController != null) {
                                val spec = try {
                                    parseReaderFixtureSpec(params)
                                } catch (error: IllegalArgumentException) {
                                    call.respondText(
                                        jsonText(actionJson(action, false, "INVALID_READER_FIXTURE: ${error.message}")),
                                        ContentType.Application.Json,
                                        HttpStatusCode.BadRequest,
                                    )
                                    return@post
                                }
                                fixtureController.prepareFixtureAwait(
                                    spec = spec,
                                    mangaId = mangaId,
                                    chapterId = chapterId,
                                    chapterTitle = chapterTitle,
                                )
                            } else {
                                null
                            }
                            TestNavigationController.openReader(
                                mangaId = mangaId,
                                chapterId = chapterId,
                                chapterTitle = fixture?.chapterTitle ?: chapterTitle,
                                mangaTitle = fixture?.mangaTitle ?: "Manga",
                                chapterUrl = fixture?.chapterUrl.orEmpty(),
                                sourceId = fixture?.sourceId ?: 0L,
                                initialPage = params["chapterIndex"]?.toIntOrNull() ?: 0,
                                pageCount = fixture?.spec?.pageCount ?: params["pageCount"]?.toIntOrNull() ?: 20,
                                localChapterPath = fixture?.localChapterPath,
                                dualPage = dualPage ?: false,
                            )

                            applicationState.setCurrentScreen("ReaderScreen")
                            applicationState.recordAction(action, mapOf("mangaId" to mangaId, "chapterId" to chapterId))
                        }
                    }

                    // Reader actions
                    "reader_next_page", "reader_prev_page", "reader_next_chapter", "reader_prev_chapter" ->
                        readerState.perform(action.removePrefix("reader_"))
                    "reader_mode", "reader_zoom" -> { }
                    // Browse actions
                    // Migration actions
                    "migration_search", "migration_select" -> { }
                    "migration_submit" -> {
                        val mangaId = params["mangaId"]?.toLongOrNull() ?: 0L
                        if (mangaId > 0) {
                            MigrationBatchTestBridge.controller?.submit(
                                listOf(BatchMigrationRequest(mangaId, params["title"] ?: "Manga $mangaId")),
                            )
                        }
                    }
                    "migration_pause" -> params["queueId"]?.let { MigrationBatchTestBridge.controller?.pause(it) }
                    "migration_resume" -> params["queueId"]?.let { MigrationBatchTestBridge.controller?.resume(it) }
                    "migration_cancel_all" -> params["queueId"]?.let {
                        MigrationBatchTestBridge.controller?.cancelAll(it)
                    }
                    "migration_cancel_item" -> {
                        val mangaId = params["mangaId"]?.toLongOrNull()
                        val queueId = params["queueId"]
                        if (mangaId != null &&
                            queueId != null
                        ) {
                            MigrationBatchTestBridge.controller?.cancelItem(queueId, mangaId)
                        }
                    }
                    "migration_retry" -> {
                        val mangaId = params["mangaId"]?.toLongOrNull()
                        val queueId = params["queueId"]
                        if (mangaId != null &&
                            queueId != null
                        ) {
                            MigrationBatchTestBridge.controller?.retryItem(queueId, mangaId)
                        }
                    }
                }
            }

            call.respondText(
                contentType = ContentType.Application.Json,
                status = when (trackingResult?.failureCode) {
                    TrackingTestFailureCode.INVALID_PARAMETER,
                    TrackingTestFailureCode.UNSUPPORTED_ACTION,
                    -> HttpStatusCode.BadRequest
                    TrackingTestFailureCode.OPERATION_IN_PROGRESS,
                    TrackingTestFailureCode.OPERATION_REJECTED,
                    -> HttpStatusCode.Conflict
                    TrackingTestFailureCode.SERVICE_UNAVAILABLE,
                    TrackingTestFailureCode.OWNER_CLOSED,
                    -> HttpStatusCode.ServiceUnavailable
                    null -> when (settingsResult?.failureCode) {
                        SettingsTestFailureCode.MISSING_PARAMETER,
                        SettingsTestFailureCode.INVALID_PARAMETER,
                        SettingsTestFailureCode.UNSUPPORTED_ACTION,
                        -> HttpStatusCode.BadRequest
                        SettingsTestFailureCode.ROW_NOT_FOUND -> HttpStatusCode.NotFound
                        SettingsTestFailureCode.CONFIRMATION_REQUIRED,
                        SettingsTestFailureCode.AUTHENTICATION_FAILED,
                        SettingsTestFailureCode.OPERATION_IN_PROGRESS,
                        SettingsTestFailureCode.OPERATION_REJECTED,
                        SettingsTestFailureCode.NAVIGATION_REJECTED,
                        -> HttpStatusCode.Conflict
                        SettingsTestFailureCode.BACKEND_UNAVAILABLE,
                        SettingsTestFailureCode.PORT_FAILURE,
                        SettingsTestFailureCode.OWNER_CLOSED,
                        -> HttpStatusCode.ServiceUnavailable
                        null -> when (backupResult?.failureCode) {
                            BackupTestFailureCode.MISSING_PARAMETER,
                            BackupTestFailureCode.INVALID_PARAMETER,
                            BackupTestFailureCode.UNSUPPORTED_ACTION,
                            -> HttpStatusCode.BadRequest
                            BackupTestFailureCode.CONFIRMATION_REQUIRED,
                            BackupTestFailureCode.OPERATION_IN_PROGRESS,
                            BackupTestFailureCode.OPERATION_REJECTED,
                            BackupTestFailureCode.WORKFLOW_FAILED,
                            BackupTestFailureCode.PARTIAL_FAILURE,
                            -> HttpStatusCode.Conflict
                            BackupTestFailureCode.OWNER_CLOSED -> HttpStatusCode.ServiceUnavailable
                            null -> when (historyResult?.failureCode) {
                                TimelineTestFailureCode.MISSING_PARAMETER,
                                TimelineTestFailureCode.INVALID_PARAMETER,
                                TimelineTestFailureCode.UNSUPPORTED_ACTION,
                                -> HttpStatusCode.BadRequest
                                TimelineTestFailureCode.ROW_NOT_FOUND -> HttpStatusCode.NotFound
                                TimelineTestFailureCode.OPERATION_REJECTED,
                                TimelineTestFailureCode.PARTIAL_FAILURE,
                                -> HttpStatusCode.Conflict
                                TimelineTestFailureCode.OWNER_CLOSED -> HttpStatusCode.ServiceUnavailable
                                null -> when (updatesResult?.failureCode) {
                                    TimelineTestFailureCode.MISSING_PARAMETER,
                                    TimelineTestFailureCode.INVALID_PARAMETER,
                                    TimelineTestFailureCode.UNSUPPORTED_ACTION,
                                    -> HttpStatusCode.BadRequest
                                    TimelineTestFailureCode.ROW_NOT_FOUND -> HttpStatusCode.NotFound
                                    TimelineTestFailureCode.OPERATION_REJECTED,
                                    TimelineTestFailureCode.PARTIAL_FAILURE,
                                    -> HttpStatusCode.Conflict
                                    TimelineTestFailureCode.OWNER_CLOSED -> HttpStatusCode.ServiceUnavailable
                                    null -> when (downloadResult?.failureCode) {
                                        DownloadTestFailureCode.MISSING_PARAMETER,
                                        DownloadTestFailureCode.INVALID_PARAMETER,
                                        DownloadTestFailureCode.UNSUPPORTED_ACTION,
                                        -> HttpStatusCode.BadRequest
                                        DownloadTestFailureCode.ROW_NOT_FOUND -> HttpStatusCode.NotFound
                                        DownloadTestFailureCode.OPERATION_REJECTED,
                                        DownloadTestFailureCode.PARTIAL_FAILURE,
                                        -> HttpStatusCode.Conflict
                                        DownloadTestFailureCode.OWNER_CLOSED -> HttpStatusCode.ServiceUnavailable
                                        null -> when (browseResult?.failureCode) {
                                            BrowseSearchTestFailureCode.MISSING_PARAMETER,
                                            BrowseSearchTestFailureCode.BLANK_QUERY,
                                            BrowseSearchTestFailureCode.UNSUPPORTED_ACTION,
                                            -> HttpStatusCode.BadRequest
                                            BrowseSearchTestFailureCode.SOURCE_NOT_FOUND,
                                            BrowseSearchTestFailureCode.ROW_NOT_FOUND,
                                            -> HttpStatusCode.NotFound
                                            BrowseSearchTestFailureCode.OWNER_CLOSED ->
                                                HttpStatusCode.ServiceUnavailable
                                            BrowseSearchTestFailureCode.STALE_GENERATION,
                                            BrowseSearchTestFailureCode.RECOVERY_UNAVAILABLE,
                                            BrowseSearchTestFailureCode.OPERATION_REJECTED,
                                            -> HttpStatusCode.Conflict
                                            null -> when (sourceResult?.failureCode) {
                                                SourceBrowseTestFailureCode.MISSING_TOKEN,
                                                SourceBrowseTestFailureCode.MISSING_HEADER,
                                                -> HttpStatusCode.BadRequest
                                                SourceBrowseTestFailureCode.STALE_GENERATION,
                                                SourceBrowseTestFailureCode.NO_ACTIVE_LOGIN,
                                                SourceBrowseTestFailureCode.ATTEMPT_MISMATCH,
                                                SourceBrowseTestFailureCode.TERMINAL,
                                                SourceBrowseTestFailureCode.OPERATION_REJECTED,
                                                SourceBrowseTestFailureCode.PORT_CLOSED,
                                                -> HttpStatusCode.Conflict
                                                null -> when (extensionResult?.failureCode) {
                                                    SourceExtensionActionFailureCode.MISSING_PARAMETER,
                                                    SourceExtensionActionFailureCode.UNSUPPORTED_ACTION,
                                                    -> HttpStatusCode.BadRequest
                                                    SourceExtensionActionFailureCode.UNKNOWN_PACKAGE ->
                                                        HttpStatusCode.NotFound
                                                    SourceExtensionActionFailureCode.ACTION_UNAVAILABLE,
                                                    SourceExtensionActionFailureCode.NO_PENDING_TRUST,
                                                    SourceExtensionActionFailureCode.TRUST_PACKAGE_MISMATCH,
                                                    SourceExtensionActionFailureCode.OPERATION_REJECTED,
                                                    -> HttpStatusCode.Conflict
                                                    null -> when (libraryResult?.failureCode) {
                                                        LibraryMangaActionFailureCode.MISSING_PARAMETER,
                                                        LibraryMangaActionFailureCode.INVALID_PARAMETER,
                                                        LibraryMangaActionFailureCode.UNSUPPORTED_ACTION,
                                                        -> HttpStatusCode.BadRequest
                                                        LibraryMangaActionFailureCode.ROW_NOT_FOUND,
                                                        LibraryMangaActionFailureCode.DETAIL_NOT_FOUND,
                                                        -> HttpStatusCode.NotFound
                                                        LibraryMangaActionFailureCode.DETAIL_NOT_OPEN,
                                                        LibraryMangaActionFailureCode.ACTION_UNAVAILABLE,
                                                        LibraryMangaActionFailureCode.OPERATION_REJECTED,
                                                        LibraryMangaActionFailureCode.PARTIAL_FAILURE,
                                                        LibraryMangaActionFailureCode.LIBRARY_LOADING,
                                                        LibraryMangaActionFailureCode.DETAIL_LOADING,
                                                        -> HttpStatusCode.Conflict
                                                        LibraryMangaActionFailureCode.LIBRARY_UNAVAILABLE,
                                                        LibraryMangaActionFailureCode.DETAIL_LOAD_FAILED,
                                                        LibraryMangaActionFailureCode.PORT_CLOSED,
                                                        -> HttpStatusCode.ServiceUnavailable
                                                        null -> HttpStatusCode.OK
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
            ) {
                jsonText(
                    actionJson(
                        action = action,
                        success = trackingResult?.success
                            ?: settingsResult?.success
                            ?: backupResult?.success
                            ?: historyResult?.success
                            ?: updatesResult?.success
                            ?: downloadResult?.success
                            ?: browseResult?.success
                            ?: sourceResult?.success
                            ?: extensionResult?.success
                            ?: libraryResult?.success
                            ?: true,
                        error = trackingResult?.failureCode?.name
                            ?: settingsResult?.failureCode?.name
                            ?: backupResult?.failureCode?.name
                            ?: historyResult?.failureCode?.name
                            ?: updatesResult?.failureCode?.name
                            ?: downloadResult?.failureCode?.name
                            ?: browseResult?.failureCode?.name
                            ?: sourceResult?.failureCode?.name
                            ?: extensionResult?.failureCode?.name
                            ?: libraryResult?.failureCode?.name,
                        settings = settingsResult?.let {
                            Json.encodeToJsonElement(SettingsTestSnapshot.serializer(), it.snapshot)
                        } ?: JsonNull,
                        backup = backupResult?.let {
                            Json.encodeToJsonElement(BackupTestSnapshot.serializer(), it.snapshot)
                        } ?: JsonNull,
                        history = historyResult?.let {
                            Json.encodeToJsonElement(HistoryTestSnapshot.serializer(), it.snapshot)
                        } ?: JsonNull,
                        updates = updatesResult?.let {
                            Json.encodeToJsonElement(UpdatesTestSnapshot.serializer(), it.snapshot)
                        } ?: JsonNull,
                        downloads = downloadResult?.let {
                            Json.encodeToJsonElement(DownloadTestSnapshot.serializer(), it.snapshot)
                        } ?: JsonNull,
                        extension = extensionResult?.let {
                            Json.encodeToJsonElement(SourceExtensionTestSnapshot.serializer(), it.snapshot)
                        } ?: JsonNull,
                        browse = browseResult?.let {
                            Json.encodeToJsonElement(BrowseSearchTestSnapshot.serializer(), it.snapshot)
                        } ?: JsonNull,
                        source = sourceResult?.let {
                            Json.encodeToJsonElement(SourceBrowseTestSnapshot.serializer(), it.snapshot)
                        } ?: JsonNull,
                        library = libraryResult?.let {
                            Json.encodeToJsonElement(LibraryTestSnapshot.serializer(), it.snapshot)
                        } ?: JsonNull,
                        detail = libraryController?.detailSnapshot()?.let {
                            Json.encodeToJsonElement(MangaDetailTestSnapshot.serializer(), it)
                        } ?: JsonNull,
                        tracking = trackingResult?.let {
                            Json.encodeToJsonElement(TrackingTestState.serializer(), it.snapshot)
                        } ?: JsonNull,
                    ),
                )
            }
        }

        // Reader actions consume the actual mounted model on its UI thread.
        suspend fun io.ktor.server.application.ApplicationCall.readerAction(action: String, page: Int? = null) {
            val binding = ProductionReaderTestModeBridge.binding
            val success = if (readerState.mountedSnapshot() != null || binding == null) {
                readerState.perform(action, page)
            } else {
                when (action) {
                    "next_page" -> binding.page(binding.snapshot().currentPage + 1)
                    "prev_page" -> binding.page(binding.snapshot().currentPage - 1)
                    "go_to_page" -> page?.let { binding.page(it) } ?: false
                    "next_chapter" -> binding.adjacent(mihon.domain.reader.ReaderTransitionDirection.NEXT)
                    "prev_chapter" -> binding.adjacent(mihon.domain.reader.ReaderTransitionDirection.PREVIOUS)
                    else -> false
                }
            }
            val production = binding?.snapshot()
            val currentPage = production?.currentPage ?: readerState.currentPage
            val totalPages = production?.totalPages ?: readerState.totalPages
            if (success) applicationState.recordAction("reader_$action", mapOf("page" to currentPage))
            respondText(
                contentType = ContentType.Application.Json,
                status = if (action == "go_to_page" && !success) HttpStatusCode.BadRequest else HttpStatusCode.OK,
            ) {
                buildJsonObject {
                    put("success", JsonPrimitive(success))
                    put("action", JsonPrimitive(action))
                    put("page", JsonPrimitive(currentPage))
                    put("totalPages", JsonPrimitive(totalPages))
                    put("inputKind", JsonPrimitive("application_action"))
                    put("production", JsonPrimitive(production != null))
                    if (!success) put("error", JsonPrimitive("Reader is not mounted or target is unavailable"))
                }.toString()
            }
        }
        post("/test/reader/next_page") { call.readerAction("next_page") }
        post("/test/reader/prev_page") { call.readerAction("prev_page") }
        post("/test/reader/go_to_page") {
            val params = parseJsonBody(call.receiveText())
            call.readerAction("go_to_page", params["page"]?.toIntOrNull())
        }
        post("/test/reader/next_chapter") { call.readerAction("next_chapter") }
        post("/test/reader/prev_chapter") { call.readerAction("prev_chapter") }

        post("/test/reader/io_control/arm") {
            val params = parseJsonBody(call.receiveText())
            val chapter = params["chapterId"]?.toLongOrNull()
            val page = params["pageIndex"]?.toIntOrNull()
            val generation = params["generation"]?.toLongOrNull()
            val range = params["range"]
            val limit = if (range == "prefix") params["maxBytes"]?.toIntOrNull() else null
            val timeout = params["timeoutMillis"]?.toLongOrNull()
            if (chapter == null || page == null || page < 0 || generation == null || generation < 0 ||
                range !in listOf("full", "prefix") || (range == "prefix" && (limit == null || limit <= 0)) ||
                timeout == null || timeout !in 1..30_000
            ) {
                call.respondText("Invalid read control", status = HttpStatusCode.BadRequest)
            } else {
                val owner = readerState.controlledContentOwner(chapter, generation)
                val controller = ReaderIoTestModeBridge.controller
                val id = if (owner == null || controller == null) {
                    null
                } else {
                    runCatching { controller.armRead(owner, chapter, page, generation, limit, timeout) }.getOrNull()
                }
                if (id == null) {
                    call.respondText("Reader content owner unavailable", status = HttpStatusCode.Conflict)
                } else {
                    call.respondText("{\"id\":$id}", ContentType.Application.Json)
                }
            }
        }
        get("/test/reader/io_control/state") {
            val rules = ReaderIoTestModeBridge.controller?.readControlSnapshot().orEmpty()
            call.respondText("{\"rules\":${Json.encodeToJsonElement(rules)}}", ContentType.Application.Json)
        }
        post("/test/reader/io_control/{id}/{action}") {
            val id = call.parameters["id"]?.toLongOrNull()
            val action = call.parameters["action"]
            val resolved = applicationState.testMode && id != null && action in listOf("release", "fail") &&
                ReaderIoTestModeBridge.controller?.resolveRead(id, action == "fail") == true
            call.respondText(
                "{\"success\":$resolved}",
                ContentType.Application.Json,
                if (resolved) HttpStatusCode.OK else HttpStatusCode.Conflict,
            )
        }

        post("/test/reader/draw_observation/start") {
            val rawCapacity = call.request.queryParameters["capacity"]
            val capacity = if (rawCapacity == null) 120 else rawCapacity.toIntOrNull()
            if (capacity == null || capacity !in 1..512) {
                call.respondText("Invalid draw observation capacity", status = HttpStatusCode.BadRequest)
            } else {
                val started = ReaderIoTestModeBridge.startDrawObservation(capacity)
                call.respondText(
                    Json.encodeToJsonElement(readerState.slotDrawSnapshot()).toString(),
                    ContentType.Application.Json,
                    if (started) HttpStatusCode.OK else HttpStatusCode.Conflict,
                )
            }
        }
        post("/test/reader/draw_observation/stop") {
            ReaderIoTestModeBridge.stopDrawObservation()
            call.respondText(
                Json.encodeToJsonElement(readerState.slotDrawSnapshot()).toString(),
                ContentType.Application.Json,
            )
        }

        post("/test/reader/close") {
            ProductionReaderTestModeBridge.binding?.let { binding ->
                binding.close()
                call.respondText("""{"success":true,"production":true}""", ContentType.Application.Json)
                return@post
            }
            readerState.requestClose()
            applicationState.recordAction("reader_close", emptyMap())
            TestNavigationController.navigateBack()
            call.respondText(
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            ) {
                """{"success":true,"action":"close_reader","timestamp":"${Instant.now()}"}"""
            }
        }

        get("/test/reader/state") {
            call.respondText(
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            ) {
                val production = ProductionReaderTestModeBridge.snapshot()
                val events = ReaderIoTestModeBridge.controller?.snapshot().orEmpty()
                val fixtureController = ReaderIoTestModeBridge.controller
                val mounted = readerState.mountedSnapshot()
                val imageAttempts = readerState.mountedImageAttempts()
                buildJsonObject {
                    put("production", JsonPrimitive(production != null))
                    put("activeChapterId", production?.activeChapterId?.let(::JsonPrimitive) ?: JsonNull)
                    put("loadState", production?.loadState?.let(::JsonPrimitive) ?: JsonNull)
                    put(
                        "chapterIds",
                        kotlinx.serialization.json.buildJsonArray {
                            production?.chapterIds?.forEach { add(JsonPrimitive(it)) }
                        },
                    )
                    put("currentChapterIndex", production?.currentChapterIndex?.let(::JsonPrimitive) ?: JsonNull)
                    put("initialPage", production?.initialPage?.let(::JsonPrimitive) ?: JsonNull)
                    put(
                        "resumeHeadIds",
                        kotlinx.serialization.json.buildJsonArray {
                            production?.resumeHeadIds?.forEach { add(JsonPrimitive(it)) }
                        },
                    )
                    put(
                        "mountedReader",
                        mounted?.let { actual ->
                            buildJsonObject {
                                put("chapterId", JsonPrimitive(actual.context.chapterId))
                                put("generation", JsonPrimitive(actual.session.generation))
                                put("layoutRevision", JsonPrimitive(actual.dualPageLayoutRevision))
                                put(
                                    "locationSequence",
                                    actual.dualPageLocation?.sequence?.let(::JsonPrimitive) ?: JsonNull,
                                )
                                put(
                                    "pairingStatus",
                                    actual.dualPairingState?.status?.name?.let(::JsonPrimitive) ?: JsonNull,
                                )
                                put(
                                    "imageAttempts",
                                    imageAttempts?.let { attempts ->
                                        kotlinx.serialization.json.buildJsonArray {
                                            attempts.forEach { attempt ->
                                                add(
                                                    buildJsonObject {
                                                        val modelAttempt = attempt.modelAttemptGeneration
                                                        val runtimeAttempt = attempt.runtimeAttemptGeneration
                                                        val modelLoad = attempt.modelLoadState
                                                        val runtimeLoad = attempt.runtimeLoadState
                                                        put("sourcePageIndex", JsonPrimitive(attempt.sourcePageIndex))
                                                        put(
                                                            "modelAttemptGeneration",
                                                            modelAttempt?.let(::JsonPrimitive) ?: JsonNull,
                                                        )
                                                        put(
                                                            "runtimeAttemptGeneration",
                                                            runtimeAttempt?.let(::JsonPrimitive) ?: JsonNull,
                                                        )
                                                        put(
                                                            "modelLoadState",
                                                            modelLoad?.let(::JsonPrimitive) ?: JsonNull,
                                                        )
                                                        put(
                                                            "runtimeLoadState",
                                                            runtimeLoad?.let(::JsonPrimitive) ?: JsonNull,
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                    } ?: JsonNull,
                                )
                                put("readingMode", JsonPrimitive(actual.readingMode.name))
                                put("dualPageMode", JsonPrimitive(actual.dualPageMode))
                                put("autoSpreadMatching", JsonPrimitive(actual.autoSpreadMatching))
                                put(
                                    "currentDisplayPageIndices",
                                    kotlinx.serialization.json.JsonArray(
                                        actual.currentDisplayUnitId?.slots.orEmpty().mapNotNull {
                                            it.pageId?.sourcePageIndex
                                        }.map(::JsonPrimitive),
                                    ),
                                )
                                put(
                                    "visiblePageIndices",
                                    kotlinx.serialization.json.JsonArray(
                                        actual.visiblePageIds.map {
                                            JsonPrimitive(it.sourcePageIndex)
                                        },
                                    ),
                                )
                            }
                        } ?: JsonNull,
                    )
                    put(
                        "sharedUnits",
                        kotlinx.serialization.json.JsonArray(
                            mounted?.dualPageUnits.orEmpty().map { unit ->
                                kotlinx.serialization.json.JsonArray(
                                    unit.pageIds.map {
                                        JsonPrimitive(it.sourcePageIndex)
                                    },
                                )
                            },
                        ),
                    )
                    put("nativeInput", readerMountedNativeInput())
                    put("slotDrawObservation", Json.encodeToJsonElement(readerState.slotDrawSnapshot()))
                    put("isOpen", JsonPrimitive(production?.isOpen ?: readerState.isOpen))
                    put("closeRequested", JsonPrimitive(readerState.closeRequested))
                    put("productionClosed", JsonPrimitive(production?.productionClosed ?: readerState.productionClosed))
                    put("currentPage", JsonPrimitive(production?.currentPage ?: readerState.currentPage))
                    put("totalPages", JsonPrimitive(production?.totalPages ?: readerState.totalPages))
                    put("currentChapterId", JsonPrimitive(production?.currentChapterId ?: readerState.currentChapterId))
                    put("isWebtoon", JsonPrimitive(readerState.isWebtoon))
                    put("mangaTitle", JsonPrimitive(production?.mangaTitle ?: readerState.mangaTitle))
                    put("chapterTitle", JsonPrimitive(production?.chapterTitle ?: readerState.chapterTitle))
                    put("hasNextChapter", JsonPrimitive(production?.hasNextChapter ?: readerState.hasNextChapter))
                    put("hasPrevChapter", JsonPrimitive(production?.hasPrevChapter ?: readerState.hasPrevChapter))
                    fixtureController?.startupObservation?.snapshot()?.let {
                        put("startupObservation", Json.encodeToJsonElement(it))
                    }
                    put("productionEvents", Json.encodeToJsonElement(events))
                    put(
                        "detailChapterClicks",
                        Json.encodeToJsonElement(fixtureController?.detailChapterClicks().orEmpty()),
                    )
                    put("firstPagePresented", JsonPrimitive(events.any { it.type == "FIRST_PAGE_PRESENTED" }))
                    put("readerFixture", fixtureController?.fixtureDescriptor()?.toJson() ?: JsonNull)
                    put("sourcePageListCalls", JsonPrimitive(fixtureController?.sourcePageListCallCount() ?: 0))
                    put("onlineImageRequests", JsonPrimitive(fixtureController?.onlineImageRequestCount() ?: 0))
                    put("route", fixtureController?.partialRoute()?.let(::JsonPrimitive) ?: JsonNull)
                    put("currentPageIndex", JsonPrimitive(fixtureController?.currentPageIndex() ?: 0))
                    put(
                        "snapshotGeneration",
                        fixtureController?.partialSnapshotGeneration()?.let(::JsonPrimitive) ?: JsonNull,
                    )
                    put("localHits", JsonPrimitive(fixtureController?.partialLocalHitCount() ?: 0))
                    put("networkFallbacks", JsonPrimitive(fixtureController?.partialNetworkFallbackCount() ?: 0))
                    put("partialPageProbes", JsonPrimitive(fixtureController?.partialPageProbeCount() ?: 0))
                    put("partialPageOpens", JsonPrimitive(fixtureController?.partialPageOpenCount() ?: 0))
                    put("partialPageCopies", JsonPrimitive(fixtureController?.partialPageCopyCount() ?: 0))
                    put("imageRequests", JsonPrimitive(fixtureController?.rawOnlineImageRequestCount() ?: 0))
                    put(
                        "scenarioPartialPageCopies",
                        JsonPrimitive(fixtureController?.scenarioPartialPageCopyCount() ?: 0),
                    )
                    put(
                        "scenarioImageRequests",
                        JsonPrimitive(fixtureController?.scenarioOnlineImageRequestCount() ?: 0),
                    )
                    put(
                        "downloadIoLockViolations",
                        JsonPrimitive(fixtureController?.downloadIoLockViolationCount() ?: 0),
                    )
                    put("timestamp", JsonPrimitive(Instant.now().toString()))
                }.toString()
            }
        }

        // Reset test state
        post("/test/reset") {
            applicationState.reset()
            applicationState.testMode = true
            TestNavigationController.reset()
            downloadState.reset()
            updatesState.reset()
            historyState.reset()
            readerState.reset()
            ReaderIoTestModeBridge.controller?.clearFixtureDescriptor()
            ReaderIoTestModeBridge.beginScenario()
            call.respondText(
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            ) {
                """{"success": true, "timestamp": "${Instant.now()}"}"""
            }
        }

        // Get action history
        get("/test/history") {
            call.respondText(
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            ) {
                buildJsonArray {
                    applicationState.actionHistory.value.forEach { record ->
                        add(
                            buildJsonObject {
                                put("action", JsonPrimitive(record.action))
                                put(
                                    "params",
                                    buildJsonObject {
                                        record.params.forEach { (key, value) ->
                                            put(key, JsonPrimitive(value.toString()))
                                        }
                                    },
                                )
                                put("timestamp", JsonPrimitive(record.timestamp.toString()))
                            },
                        )
                    }
                }.toString()
            }
        }

        // Data management endpoints
        post("/test/data/manga") {
            call.respondText(
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            ) {
                """{"success":true,"operation":"processed","timestamp":"${Instant.now()}"}"""
            }
        }

        post("/test/data/category") {
            call.respondText(
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            ) {
                """{"success":true,"operation":"processed","timestamp":"${Instant.now()}"}"""
            }
        }

        post("/test/data/setting") {
            call.respondText(
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            ) {
                """{"success":true,"operation":"processed","timestamp":"${Instant.now()}"}"""
            }
        }
    }
}

/** Read-only coordinates from the mounted pager and its actual window, with no screen capture. */
private fun readerMountedNativeInput(): kotlinx.serialization.json.JsonObject {
    val actual = readerState.mountedSnapshot()
    val geometry = readerState.geometry
    val bounds = geometry?.bounds
    val hasGeometry = bounds != null && bounds.width > 0 && bounds.height > 0 && geometry.density > 0
    val window = geometry?.window
    val showing = window?.isShowing == true
    val focused = window?.isFocused == true && readerState.composeWindowFocused
    val origin = if (showing) {
        runCatching {
            (window as? javax.swing.RootPaneContainer)?.contentPane?.locationOnScreen ?: window?.locationOnScreen
        }.getOrNull()
    } else {
        null
    }
    val available = hasGeometry && origin != null && focused && readerState.ownerFocused &&
        actual != null && !actual.showSettings && actual.currentDisplayUnitId != null
    return buildJsonObject {
        put("available", JsonPrimitive(available))
        put("geometryAvailable", JsonPrimitive(hasGeometry))
        put("windowPresent", JsonPrimitive(window != null))
        put("windowShowing", JsonPrimitive(showing))
        put("windowFocused", JsonPrimitive(focused))
        put("ownerFocused", JsonPrimitive(readerState.ownerFocused))
        put(
            "reason",
            JsonPrimitive(
                when {
                    actual == null -> "reader_not_mounted"
                    !hasGeometry -> "pager_geometry_unavailable"
                    origin == null -> "window_geometry_unavailable"
                    !focused || !readerState.ownerFocused -> "reader_not_focused"
                    actual.showSettings -> "reader_settings_open"
                    actual.currentDisplayUnitId == null -> "presentation_not_selected"
                    else -> "ready"
                },
            ),
        )
        put("density", geometry?.density?.let(::JsonPrimitive) ?: JsonNull)
        put("coordinateSpace", JsonPrimitive("awt_screen_points"))
        put(
            "viewportPixels",
            bounds?.let { rect ->
                buildJsonObject {
                    put("left", JsonPrimitive(rect.left))
                    put("top", JsonPrimitive(rect.top))
                    put("width", JsonPrimitive(rect.width))
                    put("height", JsonPrimitive(rect.height))
                }
            } ?: JsonNull,
        )
        put(
            "viewportScreenPoints",
            if (hasGeometry && origin != null) {
                buildJsonObject {
                    put("left", JsonPrimitive(origin.x + bounds.left / geometry.density))
                    put("top", JsonPrimitive(origin.y + bounds.top / geometry.density))
                    put("width", JsonPrimitive(bounds.width / geometry.density))
                    put("height", JsonPrimitive(bounds.height / geometry.density))
                }
            } else {
                JsonNull
            },
        )
        put(
            "tapPoints",
            kotlinx.serialization.json.JsonArray(
                if (!hasGeometry || origin == null || actual == null) {
                    emptyList()
                } else {
                    listOf(0.15f, 0.5f, 0.85f).flatMap { y ->
                        listOf(0.1f, 0.5f, 0.9f).map { x ->
                            buildJsonObject {
                                put("x", JsonPrimitive(origin.x + (bounds.left + bounds.width * x) / geometry.density))
                                put("y", JsonPrimitive(origin.y + (bounds.top + bounds.height * y) / geometry.density))
                                put(
                                    "action",
                                    JsonPrimitive(
                                        mihon.desktop.ui.reader.tapNavRegion(
                                            x,
                                            y,
                                            1f,
                                            1f,
                                            actual.navigationMode,
                                            actual.readingMode == mihon.desktop.reader.ReadingMode.RTL,
                                        ).name,
                                    ),
                                )
                            }
                        }
                    }
                },
            ),
        )
    }
}

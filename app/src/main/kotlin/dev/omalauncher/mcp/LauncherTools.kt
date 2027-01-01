package dev.omalauncher.mcp

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.omalauncher.R
import dev.omalauncher.Runtime
import dev.omalauncher.linux.Proot
import dev.omalauncher.linux.UiControlSession
import dev.omalauncher.storage.LauncherData
import dev.omalauncher.system.postNotification
import dev.omalauncher.theme.StyleFile
import dev.omalauncher.theme.StyleStore
import dev.omalauncher.theme.Toml
import dev.omalauncher.ui.home.allApps
import dev.omalauncher.ui.home.open
import dev.omalauncher.upgrade.writeAtomically
import dev.omalauncher.widgets.AndroidWidget
import dev.omalauncher.widgets.Folder
import dev.omalauncher.widgets.HomeFile
import dev.omalauncher.widgets.HomeStore
import dev.omalauncher.widgets.Shortcut
import dev.omalauncher.widgets.WidgetEngine
import dev.omalauncher.widgets.WidgetItem
import dev.omalauncher.widgets.lang.Compiler
import dev.omalauncher.widgets.lang.WidgetError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class LauncherTools(
    private val context: Context,
    private val runtime: Runtime,
) {
    private val engine get() = runtime.widgets
    private val widgetsDir = LauncherData.widgetsDir(context)
    private val layoutFile = File(LauncherData.homeDir(context), HomeStore.FILE)
    private val styleFile = File(LauncherData.styleDir(context), StyleStore.FILE)

    private fun <T> main(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.Main) { block() } }

    fun all(): List<McpTool> =
        listOf(
            McpTool(
                "list_widgets",
                "Lists all .owl files in ~/${WidgetEngine.GUEST_DIR} with kind, page, and compile errors.",
                schema(),
                readOnly = true,
            ) { listWidgets() },
            McpTool(
                "read_widget",
                "Reads an .owl widget file and its current compile/runtime errors.",
                schema("file" to prop("string", "File name like 20-fetch.owl or drawer.owl"), required = listOf("file")),
                readOnly = true,
            ) { readWidget(widgetFile(it.getString("file"), allowHidden = true)) },
            McpTool(
                "write_widget",
                "Compiles and saves an .owl file atomically; refuses invalid OWL with exact error.",
                schema(
                    "file" to prop("string", "File name like weather.owl"),
                    "source" to prop("string", "Full OWL source"),
                    required = listOf("file", "source"),
                ),
            ) { writeWidget(widgetFile(it.getString("file"), allowHidden = false), it.getString("source")) },
            McpTool(
                "check_owl",
                "Compiles OWL source or inspects errors and preview path of an existing .owl file.",
                schema(
                    "file" to prop("string", "Existing .owl file name"),
                    "source" to prop("string", "OWL source to compile without saving"),
                ),
                readOnly = true,
            ) { args ->
                when {
                    args.has("source") == args.has("file") -> throw ToolError("provide exactly one of 'file' or 'source'")
                    args.has("source") -> compileCheck(args.getString("source"))
                    else -> checkSavedFile(widgetFile(args.getString("file"), allowHidden = true))
                }
            },
            McpTool(
                "get_home_layout",
                "Returns ~/${HomeStore.GUEST_DIR}/${HomeStore.FILE} and any layout errors.",
                schema(),
                readOnly = true,
            ) { getHomeLayout() },
            McpTool(
                "set_home_layout",
                "Validates and replaces ${HomeStore.FILE}.",
                schema("toml" to prop("string", "Full layout.toml contents"), required = listOf("toml")),
            ) { setHomeLayout(it.getString("toml")) },
            McpTool(
                "list_pages",
                "Lists home pages and their tiles.",
                schema(),
                readOnly = true,
            ) { listPages() },
            McpTool(
                "get_style",
                "Returns ~/${StyleStore.GUEST_DIR}/${StyleStore.FILE} and any style errors.",
                schema(),
                readOnly = true,
            ) { getStyle() },
            McpTool(
                "set_style",
                "Validates and replaces ${StyleStore.FILE}.",
                schema("toml" to prop("string", "Full style.toml contents"), required = listOf("toml")),
            ) { setStyle(it.getString("toml")) },
            McpTool(
                "list_themes",
                "Lists installed Omarchy themes and the active theme.",
                schema(),
                readOnly = true,
            ) { listThemes() },
            McpTool(
                "set_theme",
                "Applies an installed Omarchy theme by name.",
                schema("name" to prop("string", "Theme directory name"), required = listOf("name")),
            ) { setTheme(it.getString("name")) },
            McpTool(
                "list_apps",
                "Lists launchable Android, Linux, and OWL apps.",
                schema("query" to prop("string", "Optional filter text")),
                readOnly = true,
            ) { listApps(it.optString("query")) },
            McpTool(
                "launch_app",
                "Launches an app by key or package name.",
                schema("key" to prop("string", "App key from list_apps or package name"), required = listOf("key")),
            ) { launchApp(it.getString("key")) },
            McpTool(
                "open_uri",
                "Opens an Android deep link or URI directly.",
                schema(
                    "uri" to prop("string", "URI or deep link to open"),
                    "package" to prop("string", "Optional target Android package name"),
                    required = listOf("uri"),
                ),
            ) { args -> openUri(args.getString("uri"), args.optString("package").ifBlank { null }) },
            McpTool(
                "notify",
                "Posts an Android notification from the launcher.",
                schema(
                    "title" to prop("string", "Notification title"),
                    "text" to prop("string", "Optional body text"),
                    required = listOf("title"),
                ),
            ) { args ->
                val ok = context.postNotification("widgets", context.getString(R.string.widgets_notify_channel), args.getString("title"), args.optString("text").ifEmpty { null })
                JSONObject().put("posted", ok)
            },
        )

    private fun widgetFile(
        name: String,
        allowHidden: Boolean,
    ): File {
        val clean = name.trim()
        if (clean.isEmpty() || '/' in clean || '\\' in clean || ".." in clean || !clean.endsWith(".owl")) {
            throw ToolError("invalid widget file name: $name")
        }
        if (!allowHidden && clean.startsWith(".")) throw ToolError("cannot overwrite hidden stock file $clean")
        return File(widgetsDir, clean)
    }

    private fun listWidgets(): JSONObject {
        val specs = main { engine.specs.toList() }
        val arr = JSONArray()
        for (s in specs) {
            arr.put(
                JSONObject()
                    .put("file", s.file.name)
                    .put("name", s.name)
                    .put("kind", s.kind.name.lowercase())
                    .put("page", s.page)
                    .put("ok", s.program != null && s.error == null)
                    .putOpt("error", s.error?.lineSequence()?.firstOrNull()),
            )
        }
        return JSONObject().put("widgets", arr)
    }

    private fun readWidget(file: File): JSONObject {
        if (!file.isFile) throw ToolError("widget not found: ${file.name}")
        val errFile = File(File(widgetsDir, ".errors"), "${file.name}.txt")
        val errors = if (errFile.isFile) errFile.readText().trim() else ""
        return JSONObject()
            .put("file", file.name)
            .put("path", "${Proot.GUEST_HOME}/${WidgetEngine.GUEST_DIR}/${file.name}")
            .put("source", file.readText())
            .put("errors", errors)
    }

    private fun writeWidget(
        file: File,
        source: String,
    ): JSONObject {
        val check = compileCheck(source)
        if (!check.getBoolean("ok")) throw ToolError(check.getString("error"))
        file.parentFile?.mkdirs()
        writeAtomically(file, source.toByteArray())
        return JSONObject()
            .put("written", file.name)
            .put("path", "${Proot.GUEST_HOME}/${WidgetEngine.GUEST_DIR}/${file.name}")
            .put("warnings", check.getJSONArray("warnings"))
    }

    private fun compileCheck(source: String): JSONObject =
        try {
            val program = Compiler.compile(source)
            JSONObject()
                .put("ok", true)
                .put("kind", program.kind.name.lowercase())
                .put("name", program.name)
                .put("warnings", JSONArray(program.warnings))
        } catch (e: WidgetError) {
            JSONObject().put("ok", false).put("error", e.message ?: "compile error")
        }

    private fun checkSavedFile(file: File): JSONObject {
        if (!file.isFile) throw ToolError("widget not found: ${file.name}")
        val compiled = compileCheck(file.readText())
        val errFile = File(File(widgetsDir, ".errors"), "${file.name}.txt")
        val preview = File(File(widgetsDir, ".preview"), "${file.name}.png")
        compiled.put("file", file.name)
        compiled.put("runtimeErrors", if (errFile.isFile) errFile.readText().trim() else "")
        if (preview.isFile) compiled.put("preview", "${Proot.GUEST_HOME}/${WidgetEngine.GUEST_DIR}/.preview/${file.name}.png")
        return compiled
    }

    private fun getHomeLayout(): JSONObject {
        val text = if (layoutFile.isFile) layoutFile.readText() else ""
        val errors = main { engine.home.errors }
        return JSONObject().put("toml", text).put("errors", JSONArray(errors))
    }

    private fun setHomeLayout(toml: String): JSONObject {
        val parsed =
            try {
                Toml.parse(toml)
            } catch (e: Toml.Error) {
                throw ToolError("invalid TOML: ${e.message}")
            }
        val decoded = HomeFile.decode(parsed, main { engine.layout.columns })
        layoutFile.parentFile?.mkdirs()
        writeAtomically(layoutFile, toml.toByteArray())
        return JSONObject().put("saved", true).put("problems", JSONArray(decoded.problems))
    }

    private fun listPages(): JSONObject {
        val pages =
            main {
                engine.pages.map { p ->
                    val tiles =
                        engine.itemsOn(p).map { item ->
                            val o = JSONObject().put("key", item.key)
                            when (item) {
                                is WidgetItem -> o.put("type", if (item.isFace) "face" else "widget").put("name", item.spec.name)
                                is Shortcut -> o.put("type", "app").put("name", item.label)
                                is Folder -> o.put("type", "folder").put("name", item.name.orEmpty()).put("count", item.apps.size)
                                is AndroidWidget -> o.put("type", "android_widget").put("name", item.label).put("id", item.id)
                            }
                        }
                    JSONObject().put("page", p).put("tiles", JSONArray(tiles))
                }
            }
        return JSONObject().put("pages", JSONArray(pages))
    }

    private fun getStyle(): JSONObject {
        val text = if (styleFile.isFile) styleFile.readText() else ""
        val errors = main { runtime.style.errors }
        return JSONObject().put("toml", text).put("errors", JSONArray(errors))
    }

    private fun setStyle(toml: String): JSONObject {
        val parsed =
            try {
                Toml.parse(toml)
            } catch (e: Toml.Error) {
                throw ToolError("invalid TOML: ${e.message}")
            }
        val decoded = StyleFile.decode(parsed, main { runtime.style.style })
        styleFile.parentFile?.mkdirs()
        writeAtomically(styleFile, toml.toByteArray())
        return JSONObject().put("saved", true).put("problems", JSONArray(decoded.problems))
    }

    private fun listThemes(): JSONObject =
        main {
            val current = runtime.themes.current?.name
            val arr = JSONArray(runtime.themes.themes.map { JSONObject().put("name", it.name).put("title", it.title) })
            JSONObject().putOpt("current", current).put("themes", arr)
        }

    private fun setTheme(name: String): JSONObject {
        val theme = main { runtime.themes.themes.firstOrNull { it.name.equals(name, ignoreCase = true) } } ?: throw ToolError("theme not found: $name")
        main { runtime.themes.apply(theme) }
        return JSONObject().put("applied", theme.name)
    }

    private fun listApps(query: String): JSONObject {
        val q = query.trim().lowercase()
        val hits = main { allApps(runtime) }
        val filtered = if (q.isEmpty()) hits else hits.filter { q in it.label.lowercase() || q in it.key.lowercase() }
        val arr = JSONArray(filtered.take(200).map { JSONObject().put("key", it.key).put("name", it.label) })
        return JSONObject().put("apps", arr)
    }

    private fun launchApp(key: String): JSONObject {
        val target =
            main {
                val all = allApps(runtime)
                all.firstOrNull { it.key == key || it.key == "a:$key" || it.key.startsWith("a:$key/") }
            } ?: throw ToolError("app not found: $key")
        val targetPkg = target.key.removePrefix("a:").substringBefore('/')
        val decision =
            runBlocking {
                runtime.authorizeUiInteraction(
                    openingApp = true,
                    action = "open",
                    source = "mcp",
                    targetPkg = targetPkg,
                    summary = "launch ${target.label}",
                )
            }
        if (decision == UiControlSession.PermissionChoice.CANCEL) {
            throw ToolError("user declined opening app: ${target.label}")
        }
        main { target.open(runtime) }
        return JSONObject().put("launched", key)
    }

    private fun openUri(
        rawUri: String,
        pkg: String?,
    ): JSONObject {
        val clean = rawUri.trim()
        if (clean.isEmpty()) throw ToolError("empty uri")
        val uri = runCatching { Uri.parse(clean) }.getOrElse { throw ToolError("invalid uri: $clean") }
        if (uri.scheme.isNullOrBlank()) throw ToolError("uri missing scheme: $clean")
        val targetPkg = pkg?.trim().orEmpty().ifEmpty { uri.host.orEmpty() }
        val decision =
            runBlocking {
                runtime.authorizeUiInteraction(
                    openingApp = true,
                    action = "open",
                    source = "mcp",
                    targetPkg = targetPkg,
                    summary = "open $clean",
                )
            }
        if (decision == UiControlSession.PermissionChoice.CANCEL) {
            throw ToolError("user declined opening uri: $clean")
        }
        val intent =
            Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (!pkg.isNullOrBlank()) setPackage(pkg.trim())
            }
        val ok =
            main {
                runCatching {
                    context.startActivity(intent)
                    true
                }.getOrDefault(false)
            }
        if (!ok) throw ToolError("no app handled uri: $clean")
        return JSONObject().put("opened", clean).apply {
            if (!pkg.isNullOrBlank()) put("package", pkg.trim())
        }
    }

    private fun prop(
        type: String,
        description: String,
    ) = JSONObject().put("type", type).put("description", description)

    private fun schema(
        vararg props: Pair<String, JSONObject>,
        required: List<String> = emptyList(),
    ): JSONObject {
        val p = JSONObject()
        for ((k, v) in props) p.put(k, v)
        return JSONObject().put("type", "object").put("properties", p).apply {
            if (required.isNotEmpty()) put("required", JSONArray(required))
        }
    }
}

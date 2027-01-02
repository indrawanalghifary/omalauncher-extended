package dev.omalauncher.linux

import android.Manifest
import android.content.Context
import android.os.FileObserver
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import dev.omalauncher.HostBridgeConfirmActivity
import dev.omalauncher.theme.Style
import dev.omalauncher.theme.StyleStore
import dev.omalauncher.ui.UiControlOverlay
import dev.omalauncher.wayland.Native
import java.io.EOFException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import androidx.annotation.AnyThread
import dev.omalauncher.BuildConfig
import dev.omalauncher.storage.PhoneFolders
import dev.omalauncher.PickActivity
import dev.omalauncher.R
import dev.omalauncher.ui.files.mimeOf
import dev.omalauncher.ui.voice.VoiceOverlay
import dev.omalauncher.widgets.lang.Str
import dev.omalauncher.widgets.runtime.battery
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.omalauncher.system.declares
import dev.omalauncher.system.postLinuxNotification
import dev.omalauncher.upgrade.Managed
import dev.omalauncher.upgrade.Policy
import dev.omalauncher.upgrade.writeAtomically
import dev.omalauncher.widgets.lang.Bool
import dev.omalauncher.widgets.lang.Json
import dev.omalauncher.widgets.lang.Lst
import dev.omalauncher.widgets.lang.Null
import dev.omalauncher.widgets.lang.Num
import dev.omalauncher.widgets.lang.Obj
import dev.omalauncher.widgets.lang.Value
import dev.omalauncher.widgets.lang.bool
import dev.omalauncher.widgets.runtime.Aap
import dev.omalauncher.widgets.runtime.AirPods
import dev.omalauncher.widgets.runtime.PhoneCalendar
import dev.omalauncher.widgets.runtime.PhoneLocation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

private const val TAG = "phone"

/**
 * Only what the launcher was already allowed: nothing here asks for a permission; a widget's tap does that. A
 * request is a file in the runtime dir's phone/ (<id>.req, the command and its arguments, each ended by a NUL, so a
 * text can span lines), the answer <id>.done: `ok` and then the JSON, or `usage: ...`, `denied: ...` or `error: ...`,
 * which the script tells apart by exit code; like owl-send's inbox. <id>.ack, made as soon as a request is seen,
 * tells the script the launcher is listening, so it waits longer for a slow answer.
 */
class PhoneBridge(
    private val context: Context,
    private val proot: Proot,
    private val style: StyleStore,
    private val location: PhoneLocation,
    private val calendar: PhoneCalendar,
    private val airpods: () -> AirPods,
    private val folders: PhoneFolders,
    private val link: () -> ComputerLink,
    private val deviceSync: () -> DeviceSync,
    private val desktop: () -> DesktopManager,
    private val scope: CoroutineScope,
    private val openSpotlight: () -> Unit = {},
    private val shouldKeepAwake: () -> Boolean = { false },
    private val onUiInteraction: suspend (openingApp: Boolean, action: String, source: String, targetPkg: String, summary: String) -> UiControlSession.PermissionChoice = { _, _, _, _, _ -> UiControlSession.PermissionChoice.ALLOW_ONCE },
    private val onSetCaptureHidden: (hidden: Boolean) -> Unit = {},
    private val onStopUiControl: () -> Unit = {},
    private val onReturnToSource: () -> Unit = {},
) {
    private val inbox = File(proot.runtimeDir, "phone")
    private val socketFile = File(proot.runtimeDir, "phone.sock")
    private var observer: FileObserver? = null

    @Volatile private var listenFd = -1

    @Volatile private var socketStarted = false

    fun managed(): List<Managed> {
        val bin = File(proot.rootfs, "usr/local/bin")
        return listOf(
            Managed.asset(context, SCRIPT, File(bin, COMMAND), Policy.Owned, executable = true),
            // Agents told about `phone` in 0.20, and AGENTS.md files edited since, still call it that.
            Managed.text(File(bin, OLD_COMMAND), Policy.Owned, executable = true) {
                "#!/bin/sh\n# omalauncher: phone was the name of omalauncher until 0.20\nexec $COMMAND \"$@\"\n"
            },
        )
    }

    @AnyThread
    fun start() {
        if (!socketStarted) {
            socketStarted = true
            kotlin.concurrent.thread(name = "phone-bridge-sock", isDaemon = true) { acceptLoop() }
        }
        if (observer != null) return
        inbox.mkdirs()
        runCatching { Os.chmod(inbox.path, "700".toInt(8)) }
        inbox.listFiles()?.forEach { it.delete() }
        observer =
            object : FileObserver(inbox, CLOSE_WRITE or MOVED_TO) {
                override fun onEvent(
                    event: Int,
                    path: String?,
                ) {
                    if (path == null || !path.endsWith(".req") || '/' in path) return
                    val id = path.removeSuffix(".req")
                    runCatching { File(inbox, "$id.ack").createNewFile() }
                    scope.launch { receive(id) }
                }
            }.also { it.startWatching() }
    }

    private fun acceptLoop() {
        socketFile.parentFile?.mkdirs()
        val fd = Native.listen(socketFile.path)
        if (fd < 0) {
            Log.w(TAG, "listen failed on ${socketFile.path}: ${-fd}")
            return
        }
        listenFd = fd
        runCatching { Os.chmod(socketFile.path, "666".toInt(8)) }
        while (true) {
            val cfd = Native.accept(fd)
            if (cfd < 0) {
                Log.w(TAG, "accept failed on ${socketFile.path}: ${-cfd}")
                Thread.sleep(200)
                continue
            }
            val clientPfd = ParcelFileDescriptor.adoptFd(cfd)
            scope.launch(Dispatchers.IO) {
                clientPfd.use { pfd ->
                    runCatching {
                        Native.setSocketTimeout(pfd.fd, 10_000)
                        val peerUid = Native.peerUid(pfd.fd).takeIf { it >= 0 }
                        val input = FileInputStream(pfd.fileDescriptor)
                        val lenBytes = readExact(input, 4) ?: return@runCatching
                        val len =
                            (lenBytes[0].toInt() and 0xFF) or
                                ((lenBytes[1].toInt() and 0xFF) shl 8) or
                                ((lenBytes[2].toInt() and 0xFF) shl 16) or
                                ((lenBytes[3].toInt() and 0xFF) shl 24)
                        if (len <= 0 || len > MAX_SOCKET_REQ) return@runCatching
                        val raw = readExact(input, len) ?: return@runCatching
                        val args = String(raw, Charsets.UTF_8).removeSuffix("\u0000").split('\u0000')
                        val reply = handleArgs(args, peerUid)
                        FileOutputStream(pfd.fileDescriptor).apply {
                            write((reply.text + "\n").toByteArray(Charsets.UTF_8))
                            flush()
                        }
                    }.onFailure { Log.w(TAG, "socket client error", it) }
                }
            }
        }
    }

    private fun readExact(
        input: InputStream,
        n: Int,
    ): ByteArray? {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r =
                try {
                    input.read(buf, off, n - off)
                } catch (_: EOFException) {
                    return null
                }
            if (r <= 0) return null
            off += r
        }
        return buf
    }

    private suspend fun receive(id: String) {
        val request = File(inbox, "$id.req")
        val args = withContext(Dispatchers.IO) { runCatching { request.readText() }.getOrNull().also { request.delete() } }?.removeSuffix("\u0000")?.split('\u0000') ?: return
        val reply = handleArgs(args, peerUid = null)
        val text = reply.text
        withContext(Dispatchers.IO) {
            if (File(inbox, "$id.ack").exists()) runCatching { writeAtomically(File(inbox, "$id.done"), (text + "\n").toByteArray()) }
        }
    }

    private suspend fun authorizePrivileged(
        args: List<String>,
        peerUid: Int?,
    ): Answer? {
        val decision = decideHostBridge(style.style[Style.LINUX_HOST_BRIDGE_POLICY], proot.ksuActive, peerUid)
        return when (decision) {
            is HostBridgeDecision.Allow -> null
            is HostBridgeDecision.Deny -> Answer.Denied(decision.reason)
            is HostBridgeDecision.Confirm -> {
                val summary = args.joinToString(" ").take(200)
                if (HostBridgeConfirmActivity.request(context, summary)) null else Answer.Denied("user declined host action")
            }
        }
    }

    private suspend fun handleArgs(
        args: List<String>,
        peerUid: Int?,
    ): Answer {
        if (isPrivilegedCommand(args)) {
            authorizePrivileged(args, peerUid)?.let { return it }
        }
        return try {
            when (args[0]) {
                "location" -> location()
                "calendar" -> calendar(args.getOrNull(1))
                "battery" -> battery()
                "share" -> share(args.drop(1).filter { it.isNotEmpty() })
                "version" -> Answer.Ok(Obj(mapOf("version" to Str(BuildConfig.VERSION_NAME), "versionCode" to Num(BuildConfig.VERSION_CODE.toDouble()), "commands" to Lst(COMMANDS.map(::Str)))))
                "notify" -> notify(args.getOrNull(1).orEmpty(), args.getOrNull(2)?.takeIf { it.isNotEmpty() })
                "airpods" -> airpods(args.getOrNull(1)?.takeIf { it.isNotEmpty() }, args.getOrNull(2))
                "folders" -> withContext(Dispatchers.IO) { folders() }
                "ls" -> withContext(Dispatchers.IO) { ls(args.getOrNull(1).orEmpty()) }
                "get" -> withContext(Dispatchers.IO) { get(args.drop(1)) }
                "put" -> withContext(Dispatchers.IO) { put(args.drop(1)) }
                "pick" -> pick(args.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: Proot.GUEST_DOWNLOADS)
                "link" -> link().handle(args.drop(1), deviceSync())
                "devices" -> link().devices(args.drop(1), deviceSync())
                "install" -> withContext(Dispatchers.IO) { installApk(args.drop(1)) }
                "uninstall" -> withContext(Dispatchers.IO) { uninstallPkg(args.getOrNull(1)) }
                "forcestop" -> withContext(Dispatchers.IO) { forceStopPkg(args.getOrNull(1)) }
                "freeze" -> withContext(Dispatchers.IO) { setFrozen(args.getOrNull(1), frozen = true) }
                "unfreeze" -> withContext(Dispatchers.IO) { setFrozen(args.getOrNull(1), frozen = false) }
                "toggle" -> withContext(Dispatchers.IO) { toggleSystem(args.getOrNull(1), args.getOrNull(2)) }
                "root" -> withContext(Dispatchers.IO) { rootStatus(args.getOrNull(1)) }
                "desktop" -> desktopCommand(args.getOrNull(1), args.getOrNull(2))
                "ui" -> uiCommand(args.drop(1))
                else -> Answer.Usage("unknown command '${args[0]}'")
            }
        } catch (e: Exception) {
            Log.w(TAG, "phone ${args[0]} failed", e)
            Answer.Error("${args[0]} failed: ${e.message}")
        }
    }

    private suspend fun location(): Answer {
        location.recheck()
        val v = location.updates().settle(LOCATION_MS) { !it.flag("granted") || it.flag("available") }
        return when {
            v == null || !v.flag("granted") -> Answer.Denied(NOT_ALLOWED.format("location"))
            !v.flag("available") -> Answer.Error("no location yet; is location on, and the launcher in front?")
            else -> Answer.Ok(v.without("granted", "available"))
        }
    }

    private suspend fun calendar(days: String?): Answer {
        val n = if (days.isNullOrEmpty()) DAYS else days.toIntOrNull()?.takeIf { it in 1..MAX_DAYS } ?: return Answer.Usage("days: 1 to $MAX_DAYS")
        val events = calendar.read(n, MAX_EVENTS) ?: return Answer.Denied(NOT_ALLOWED.format("calendar"))
        return Answer.Ok(Lst(events))
    }

    private fun notify(
        title: String,
        text: String?,
    ): Answer {
        if (title.isBlank()) return Answer.Usage("notify: a title")
        val posted = context.postLinuxNotification(title, text)
        return if (posted) Answer.Ok(null) else Answer.Denied(NO_NOTIFICATIONS)
    }

    private fun battery(): Answer {
        val saver = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        val v = battery(context) as Obj
        return Answer.Ok(Obj(v.fields + ("saver" to bool(saver))))
    }

    /** Only files Linux sees, through the launcher's FileProvider, which can't reach the launcher's own. */
    private suspend fun share(paths: List<String>): Answer {
        if (paths.isEmpty()) return Answer.Usage("share: one or more files")
        val uris = ArrayList<Uri>()
        val mimes = HashSet<String>()
        for (path in paths) {
            val file = withContext(Dispatchers.IO) { proot.guestFile(path)?.takeIf { it.isFile } }
            val uri = file?.let { runCatching { FileProvider.getUriForFile(context, context.packageName + ".files", it) }.getOrNull() } ?: return Answer.Error("share: $path can't be handed to Android")
            uris += uri
            mimes += mimeOf(file.name) ?: "*/*"
        }
        val mime = mimes.singleOrNull() ?: mimes.map { it.substringBefore('/') }.toSet().singleOrNull()?.let { "$it/*" } ?: "*/*"
        val send =
            if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }.setType(mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                // The apps in the sheet read the uris through the clip, which the chooser passes on.
                .apply { clipData = ClipData.newUri(context.contentResolver, "", uris[0]).also { c -> uris.drop(1).forEach { c.addItem(ClipData.Item(it)) } } }
        return try {
            context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
            Answer.Ok(null)
        } catch (e: ActivityNotFoundException) {
            Answer.Error("share: no app to share with")
        }
    }

    private fun folders(): Answer = Answer.Ok(Lst(folders.folders().map { Obj(mapOf("name" to Str(it.name))) }))

    private fun ls(path: String): Answer {
        if (path.isEmpty()) return folders()
        val doc = folders.find(path) ?: return noSuch(path)
        val docs = if (doc.isDir) folders.list(doc) else listOf(doc)
        return Answer.Ok(
            Lst(
                docs.map {
                    Obj(mapOf("name" to Str(it.name), "dir" to bool(it.isDir), "size" to Num(it.size.toDouble()), "modified" to Num((it.modified / 1000).toDouble())))
                },
            ),
        )
    }

    private fun get(args: List<String>): Answer {
        if (args.size < 2) return Answer.Usage("get: <folder>/<path>... <linux path>")
        val all = folders.folders()
        val docs = args.dropLast(1).map { folders.find(it, all) ?: return noSuch(it) }
        val dest = proot.guestFs.normalize(args.last())
        val destFile = proot.guestFile(dest) ?: return Answer.Error("get: $dest is out of Linux")
        val into = destFile.isDirectory
        if (docs.size > 1 && !into) return Answer.Usage("get: $dest isn't a folder")
        val written = ArrayList<Value>()
        for (doc in docs) {
            val (file, path) = if (into) File(destFile, doc.name) to proot.guestFs.child(dest, doc.name) else destFile to dest
            if (file.parentFile?.isDirectory != true) return Answer.Error("get: no folder ${dest.substringBeforeLast('/')}")
            folders.copyIn(doc, file)
            written += Str(path)
        }
        return Answer.Ok(Lst(written))
    }

    private fun put(args: List<String>): Answer {
        if (args.size < 2) return Answer.Usage("put: <linux path>... <folder>[/path]")
        val sources = args.dropLast(1).map { p -> (proot.guestFile(p)?.takeIf { it.exists() } ?: return Answer.Error("put: $p can't be read from Linux")) }
        val dest = args.last().trim('/')
        val all = folders.folders()
        val there = folders.find(dest, all)
        val written = ArrayList<Value>()
        if (there?.isDir == true) {
            for (src in sources) written += Str(folders.copyOut(src, there).path)
        } else {
            val parent = dest.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { folders.find(it, all) }
            if (sources.size > 1 || parent == null || !parent.isDir) return noSuch(dest)
            written += Str(folders.copyOut(sources[0], parent, dest.substringAfterLast('/')).path)
        }
        return Answer.Ok(Lst(written))
    }

    private suspend fun pick(dir: String): Answer {
        val into = withContext(Dispatchers.IO) { proot.guestFile(dir)?.takeIf { it.isDirectory || (dir == Proot.GUEST_DOWNLOADS && it.mkdirs()) } } ?: return Answer.Usage("pick: $dir isn't a folder")
        val picked = PickActivity.picked()
        try {
            context.startActivity(Intent(context, PickActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            return Answer.Error("pick: no file picker")
        }
        val uris = withTimeoutOrNull(PICK_MS) { picked.await() } ?: emptyList()
        if (uris.isEmpty()) return Answer.Error("nothing picked")
        val paths = withContext(Dispatchers.IO) { uris.map { Str(proot.guestFs.child(dir, folders.copyIn(it, into).name)) } }
        return Answer.Ok(Lst(paths))
    }

    private fun noSuch(path: String): Answer {
        val name = path.trim('/').substringBefore('/')
        return if (folders.folders().none { it.name == name }) {
            Answer.Denied("no phone folder '$name'; `omalauncher folders` lists them, and the launcher's settings (permissions) add one")
        } else {
            Answer.Error("no $path")
        }
    }

    private suspend fun airpods(
        word: String?,
        arg: String?,
    ): Answer {
        if (word != null && word !in CONTROLS) return Answer.Usage("airpods: one of ${CONTROLS.joinToString(", ")}")
        val pods = airpods()
        pods.recheck()
        if (!pods.supported) return Answer.Error("this phone can't link to AirPods (Android 16 QPR3 or later)")
        if (!pods.granted) return Answer.Denied(NOT_ALLOWED.format("Bluetooth"))
        if (!pods.enabled) return Answer.Error("Bluetooth is off")
        val updates = pods.updates()
        val v = updates.settle(AIRPODS_MS) { it.flag("connected") && (it.has("left") || it.has("right") || it.has("headset")) }
        if (v == null || !v.flag("connected")) return Answer.Error("no AirPods connected")
        if (word == null) return Answer.Ok(v.without("supported", "granted"))
        pods.control(word, arg?.takeIf { it.isNotEmpty() }?.let(::argument))
        // A listening mode comes back from the AirPods; the other settings stand as sent at once.
        val after = updates.settle(CONTROL_MS) { it != v } ?: v
        return Answer.Ok(after.without("supported", "granted"))
    }

    private fun rootStatus(mode: String?): Answer {
        val avail = KernelSu.available(force = true)
        val capable = KernelSu.chrootCapable()
        if (mode == null) {
            return Answer.Ok(
                Obj(
                    mapOf(
                        "available" to bool(avail),
                        "chrootCapable" to bool(capable),
                        "chroot" to bool(proot.ksuActive),
                    ),
                ),
            )
        }
        if (mode != "diag") return Answer.Usage("root: no argument, or 'diag'")
        if (!avail) {
            return Answer.Ok(
                Obj(
                    mapOf(
                        "available" to bool(false),
                        "chrootCapable" to bool(false),
                        "chroot" to bool(false),
                        "suBinary" to Str(KernelSu.suBinary()),
                    ),
                ),
            )
        }
        proot.ensureChrootScript()
        val suId = runCatching { KernelSu.exec("id", timeoutSeconds = 5) }.getOrNull()
        val rootCanon = runCatching { proot.rootfs.canonicalPath }.getOrDefault(proot.rootfs.absolutePath).trimEnd('/')
        val rootAbs = proot.rootfs.absolutePath.trimEnd('/')
        val mm =
            runCatching {
                val r1 = shellQuote(rootCanon)
                val r2 = shellQuote(rootAbs)
                KernelSu.exec(
                    "id; command -v chroot realpath mount grep sort unshare nsenter; " +
                        "cnt=0; while read -r _i _p _d _rt m _rs; do case \"\$m\" in $r1|$r1/*|$r2|$r2/*) cnt=\$((cnt+1));; esac; done </proc/self/mountinfo; " +
                        "echo init_mounts=\$cnt; ls -ld /storage/emulated/0 /mnt/user/0/emulated/0 /data/media/0 2>&1",
                    timeoutSeconds = 5,
                    mountMaster = true,
                )
            }.getOrNull()
        val chrootTest =
            runCatching {
                val cmd = proot.ksuCommand("id; uname -r; echo PULSE_SERVER=\$PULSE_SERVER; mnt_self=\$(readlink /proc/self/ns/mnt 2>/dev/null); mnt_init=\$(readlink /proc/1/ns/mnt 2>/dev/null); echo mnt_self=\$mnt_self mnt_init=\$mnt_init storage=\$(cat /dev/.omalauncher-storage-mode 2>/dev/null || echo none); ls -ld /dev/null /dev/ptmx /dev/pts /tmp /run/user/0 /sdcard 2>&1; dd if=/dev/urandom bs=4 count=1 2>/dev/null | wc -c")
                val proc =
                    ProcessBuilder(cmd).apply {
                        environment().apply {
                            clear()
                            put("PATH", KernelSu.ROOT_PATH)
                            put("ANDROID_ROOT", "/system")
                            put("ANDROID_DATA", "/data")
                        }
                        redirectErrorStream(true)
                    }.start()
                val out = StringBuilder()
                val reader =
                    Thread {
                        runCatching {
                            proc.inputStream.bufferedReader().use { r ->
                                val buf = CharArray(2048)
                                while (true) {
                                    val n = r.read(buf)
                                    if (n < 0) break
                                    if (out.length < 32_000) out.append(buf, 0, n)
                                }
                            }
                        }
                    }.apply { start() }
                val done = proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
                if (!done) {
                    proc.destroyForcibly()
                    reader.join(500)
                    RootResult(124, out.toString().trim())
                } else {
                    reader.join(1000)
                    RootResult(proc.exitValue(), out.toString().trim())
                }
            }.getOrElse { RootResult(-1, it.toString()) }
        if (!proot.ksuActive) proot.ksuUnmountAll()
        val chrootLog = runCatching { File(proot.chrootStateDir, "chroot-err.log").takeIf { it.isFile }?.readText()?.takeLast(4000) }.getOrNull().orEmpty()
        val nsHolder = runCatching { File(proot.chrootStateDir, "ns-holder.info").takeIf { it.isFile }?.readText()?.trim() }.getOrNull().orEmpty()
        val initMountCount =
            Regex("""init_mounts=(\d+)""")
                .find(mm?.output.orEmpty())
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?: -1
        val launchErr = runCatching { File(proot.tmpDir, "last-launch-err.log").takeIf { it.isFile }?.readText()?.takeLast(4000) }.getOrNull().orEmpty()
        val logcat =
            runCatching {
                KernelSu.exec(
                    "logcat -d -t 500 | grep -iE 'omalauncher|proot|chroot|wl\\.server|terminal|avc.*omalauncher' | tail -n 40",
                    timeoutSeconds = 5,
                ).output
            }.getOrDefault("")
        return Answer.Ok(
            Obj(
                mapOf(
                    "available" to bool(avail),
                    "chrootCapable" to bool(capable),
                    "capEff" to Str(KernelSu.capEff()),
                    "chroot" to bool(proot.ksuActive),
                    "storageMode" to Str(proot.storageMode),
                    "initMountCount" to Num(initMountCount.toDouble()),
                    "nsHolder" to Str(nsHolder),
                    "suBinary" to Str(KernelSu.suBinary()),
                    "suId" to Str(suId?.output.orEmpty()),
                    "mountMasterExit" to Num((mm?.exitCode ?: -1).toDouble()),
                    "mountMaster" to Str(mm?.output.orEmpty()),
                    "chrootExit" to Num(chrootTest.exitCode.toDouble()),
                    "chrootOut" to Str(chrootTest.output),
                    "chrootLog" to Str(chrootLog),
                    "lastLaunchErr" to Str(launchErr),
                    "logcat" to Str(logcat),
                ),
            ),
        )
    }

    private fun installApk(args: List<String>): Answer {
        var grant = false
        var path: String? = null
        for (arg in args) {
            when {
                arg == "--grant" && !grant -> grant = true
                path == null -> path = arg
                else -> return Answer.Usage("install: [--grant] <apk>")
            }
        }
        if (path.isNullOrBlank()) return Answer.Usage("install: [--grant] <apk>")
        if (!KernelSu.available()) return Answer.Denied("KernelSU root is not granted for this launcher")
        val file = proot.guestFile(path)?.takeIf { it.isFile } ?: return Answer.Error("install: no file $path")
        val res = KernelSu.pmInstall(file, grantPermissions = grant)
        return if (res.ok) Answer.Ok(Obj(mapOf("installed" to Str(file.name), "output" to Str(res.output)))) else Answer.Error("install failed: ${res.output}")
    }

    private fun uninstallPkg(pkg: String?): Answer {
        if (pkg.isNullOrBlank()) return Answer.Usage("uninstall: a package name")
        if (!KernelSu.available()) return Answer.Denied("KernelSU root is not granted for this launcher")
        val res = KernelSu.pmUninstall(pkg)
        return if (res.ok) Answer.Ok(Obj(mapOf("uninstalled" to Str(pkg), "output" to Str(res.output)))) else Answer.Error("uninstall failed: ${res.output}")
    }

    private fun forceStopPkg(pkg: String?): Answer {
        if (pkg.isNullOrBlank()) return Answer.Usage("forcestop: a package name")
        if (!KernelSu.available()) return Answer.Denied("KernelSU root is not granted for this launcher")
        val res = KernelSu.forceStop(pkg)
        return if (res.ok) Answer.Ok(Obj(mapOf("stopped" to Str(pkg)))) else Answer.Error("forcestop failed: ${res.output}")
    }

    private fun setFrozen(
        pkg: String?,
        frozen: Boolean,
    ): Answer {
        val name = if (frozen) "freeze" else "unfreeze"
        if (pkg.isNullOrBlank()) return Answer.Usage("$name: a package name")
        if (!KernelSu.available()) return Answer.Denied("KernelSU root is not granted for this launcher")
        val res = if (frozen) KernelSu.freezeApp(pkg) else KernelSu.unfreezeApp(pkg)
        return if (res.ok) Answer.Ok(Obj(mapOf("package" to Str(pkg), "frozen" to bool(frozen)))) else Answer.Error("$name failed: ${res.output}")
    }

    private fun toggleSystem(
        kind: String?,
        stateArg: String?,
    ): Answer {
        if (kind == null || kind !in TOGGLES) return Answer.Usage("toggle: one of ${TOGGLES.joinToString(", ")} [on|off]")
        if (!KernelSu.available()) return Answer.Denied("KernelSU root is not granted for this launcher")
        val enable =
            when (stateArg?.lowercase()) {
                null, "" -> !currentToggleState(kind)
                "on", "true", "1" -> true
                "off", "false", "0" -> false
                else -> return Answer.Usage("toggle $kind: on or off")
            }
        val res = KernelSu.toggleRadio(kind, enable)
        return if (res.ok) Answer.Ok(Obj(mapOf("kind" to Str(kind), "on" to bool(enable)))) else Answer.Error("toggle $kind failed: ${res.output}")
    }

    private fun currentToggleState(kind: String): Boolean {
        val resolver = context.contentResolver
        return when (kind) {
            "wifi" -> runCatching { Settings.Global.getInt(resolver, Settings.Global.WIFI_ON) }.getOrDefault(0).let { it == 1 || it == 2 }
            "bluetooth" -> runCatching { Settings.Global.getInt(resolver, Settings.Global.BLUETOOTH_ON) }.getOrDefault(0) == 1
            "data" -> runCatching { Settings.Global.getInt(resolver, "mobile_data") }.getOrDefault(0) == 1
            "airplane" -> runCatching { Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON) }.getOrDefault(0) == 1
            "saver" -> context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
            "nfc" -> runCatching { KernelSu.exec("dumpsys nfc 2>/dev/null | grep -q 'mState=on'", timeoutSeconds = 3).ok }.getOrDefault(false)
            else -> false
        }
    }

    private suspend fun desktopCommand(
        action: String?,
        arg: String?,
    ): Answer {
        val mgr = desktop()
        return when (action?.lowercase()) {
            null, "", "status" -> Answer.Ok(mgr.statusJson())
            "start" -> {
                val ok = withContext(Dispatchers.Main) { mgr.start() }
                if (ok) Answer.Ok(mgr.statusJson()) else Answer.Error(mgr.lastError ?: "desktop failed to start")
            }
            "stop" -> {
                withContext(Dispatchers.Main) { mgr.stop() }
                Answer.Ok(mgr.statusJson())
            }
            "spotlight" -> {
                withContext(Dispatchers.Main) { openSpotlight() }
                Answer.Ok(mgr.statusJson())
            }
            "max-tasks" -> {
                val parsed =
                    when (arg?.lowercase()) {
                        "auto", "0" -> 0
                        else -> arg?.toIntOrNull()?.takeIf { it in 1..20 }
                    } ?: return Answer.Usage("desktop max-tasks: auto or 1 to 20")
                withContext(Dispatchers.Main) { mgr.setMaxTasks(parsed) }
                Answer.Ok(mgr.statusJson())
            }
            "launch" -> {
                val pkg = arg?.trim()?.takeIf { it.isNotEmpty() } ?: return Answer.Usage("desktop launch <package>")
                val ok = withContext(Dispatchers.Main) { mgr.launchPackageOnExternal(pkg) }
                if (ok) Answer.Ok(mgr.statusJson()) else Answer.Error("cannot launch $pkg on external display")
            }
            "scale" -> {
                val parsed =
                    when (arg?.lowercase()) {
                        "auto", "0" -> 0.0
                        else -> arg?.toDoubleOrNull()?.takeIf { it in 0.5..3.0 }
                    } ?: return Answer.Usage("desktop scale: auto or 0.5 to 3.0")
                withContext(Dispatchers.Main) { mgr.setScale(parsed) }
                Answer.Ok(mgr.statusJson())
            }
            else -> Answer.Usage("desktop: start, stop, spotlight, status, scale <val>, max-tasks <n>, or launch <pkg>")
        }
    }

    @Volatile private var uiWakeLock: PowerManager.WakeLock? = null

    @Volatile private var explicitUiAwake = false

    @Suppress("DEPRECATION")
    internal fun setUiAwake(
        on: Boolean,
        seconds: Int = DEFAULT_UI_AWAKE_SECONDS,
        explicit: Boolean = true,
    ): Boolean {
        if (!on) {
            explicitUiAwake = false
            runCatching { uiWakeLock?.takeIf { it.isHeld }?.release() }
            return false
        }
        if (!context.declares(Manifest.permission.WAKE_LOCK)) return false
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        val lock =
            uiWakeLock
                ?: pm
                    .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "omalauncher:ui_awake")
                    .apply { setReferenceCounted(false) }
                    .also { uiWakeLock = it }
        val timeoutMs = seconds.coerceIn(10, MAX_UI_AWAKE_SECONDS) * 1000L
        return runCatching {
            lock.acquire(timeoutMs)
            if (explicit) explicitUiAwake = true
            true
        }.getOrDefault(false)
    }

    internal fun releaseAutoUiAwake() {
        if (explicitUiAwake) return
        runCatching { uiWakeLock?.takeIf { it.isHeld }?.release() }
    }

    private suspend fun uiCommand(args: List<String>): Answer =
        when (args.firstOrNull()?.lowercase()) {
            "policy" ->
                Answer.Ok(
                    Obj(
                        mapOf(
                            "allowSecureCapture" to bool(style.style[Style.LINUX_ALLOW_SECURE_CAPTURE]),
                            "keepScreenOn" to bool(style.style[Style.LINUX_UI_KEEP_SCREEN_ON]),
                            "uiConfirm" to Str(style.style[Style.LINUX_UI_CONFIRM]),
                            "uiOverlay" to bool(style.style[Style.LINUX_UI_OVERLAY]),
                            "awake" to bool(uiWakeLock?.isHeld == true),
                        ),
                    ),
                )
            "stop" -> {
                withContext(Dispatchers.Main) { onStopUiControl() }
                Answer.Ok(Obj(mapOf("stopped" to bool(true))))
            }
            "return", "done" -> {
                withContext(Dispatchers.Main) { onReturnToSource() }
                Answer.Ok(Obj(mapOf("returned" to bool(true))))
            }
            "interact" -> {
                val action = args.getOrNull(1).orEmpty().ifEmpty { "action" }
                val openingApp = action.equals("open", ignoreCase = true)
                val source = args.getOrNull(2).orEmpty().ifEmpty { "terminal" }
                val targetPkg = args.getOrNull(3).orEmpty()
                val summary = args.drop(4).joinToString(" ").trim()
                val choice = onUiInteraction(openingApp, action, source, targetPkg, summary)
                if (choice == UiControlSession.PermissionChoice.CANCEL) {
                    Answer.Denied("user declined UI control")
                } else {
                    val keepSetting = style.style[Style.LINUX_UI_KEEP_SCREEN_ON]
                    val held =
                        if (explicitUiAwake && uiWakeLock?.isHeld == true) {
                            true
                        } else if (keepSetting || shouldKeepAwake() || style.style[Style.LINUX_UI_OVERLAY]) {
                            setUiAwake(true, DEFAULT_UI_AWAKE_SECONDS, explicit = false)
                        } else {
                            uiWakeLock?.isHeld == true
                        }
                    Answer.Ok(
                        Obj(
                            mapOf(
                                "allowed" to bool(true),
                                "choice" to Str(choice.name.lowercase()),
                                "allowSecureCapture" to bool(style.style[Style.LINUX_ALLOW_SECURE_CAPTURE]),
                                "keepScreenOn" to bool(keepSetting),
                                "uiConfirm" to Str(style.style[Style.LINUX_UI_CONFIRM]),
                                "uiOverlay" to bool(style.style[Style.LINUX_UI_OVERLAY]),
                                "awake" to bool(held),
                                "overlay" to bool(VoiceOverlay.isShowing || UiControlOverlay.isShowing || style.style[Style.LINUX_UI_OVERLAY]),
                            ),
                        ),
                    )
                }
            }
            "awake" ->
                when (args.getOrNull(1)?.lowercase()) {
                    "on", "pulse" -> {
                        val secs = args.getOrNull(2)?.toIntOrNull() ?: DEFAULT_UI_AWAKE_SECONDS
                        val isExplicit = args.getOrNull(1)?.equals("on", ignoreCase = true) == true
                        val held = setUiAwake(true, secs, explicit = isExplicit)
                        Answer.Ok(Obj(mapOf("awake" to bool(held), "keepScreenOn" to bool(style.style[Style.LINUX_UI_KEEP_SCREEN_ON]))))
                    }
                    "off" -> {
                        setUiAwake(false)
                        Answer.Ok(Obj(mapOf("awake" to bool(false), "keepScreenOn" to bool(style.style[Style.LINUX_UI_KEEP_SCREEN_ON]))))
                    }
                    null, "", "status" -> Answer.Ok(Obj(mapOf("awake" to bool(uiWakeLock?.isHeld == true), "keepScreenOn" to bool(style.style[Style.LINUX_UI_KEEP_SCREEN_ON]))))
                    else -> Answer.Usage("ui awake: on [seconds], off, pulse, or status")
                }
            "overlay" ->
                when (args.getOrNull(1)?.lowercase()) {
                    "hide" -> {
                        withContext(Dispatchers.Main) {
                            VoiceOverlay.setOverlayHidden(true)
                            UiControlOverlay.applyCaptureHidden(true)
                            onSetCaptureHidden(true)
                        }
                        Answer.Ok(Obj(mapOf("showing" to bool(VoiceOverlay.isShowing || UiControlOverlay.isShowing), "hidden" to bool(true))))
                    }
                    "show" -> {
                        withContext(Dispatchers.Main) {
                            VoiceOverlay.setOverlayHidden(false)
                            UiControlOverlay.applyCaptureHidden(false)
                            onSetCaptureHidden(false)
                        }
                        Answer.Ok(Obj(mapOf("showing" to bool(VoiceOverlay.isShowing || UiControlOverlay.isShowing), "hidden" to bool(false))))
                    }
                    null, "", "status" -> Answer.Ok(Obj(mapOf("showing" to bool(VoiceOverlay.isShowing || UiControlOverlay.isShowing), "hidden" to bool(VoiceOverlay.isHidden))))
                    else -> Answer.Usage("ui overlay: hide, show, or status")
                }
            else -> Answer.Usage("ui: overlay <hide|show|status>, awake <on|off|pulse|status>, interact [open|action|wait] [source] [pkg] [summary], return, stop, policy, or run via omalauncher ui <open-uri|resume|tap|swipe|text|key|shot|ocr|dump|wait-focus>")
        }

    internal sealed class Answer(
        val text: String,
    ) {
        class Ok(
            value: Value?,
        ) : Answer("ok" + (value?.let { "\n" + (Json.write(it) ?: "null") } ?: ""))

        /** Nothing to say: exit code 1. */
        class Error(
            message: String,
        ) : Answer("error: $message")

        /** Wrong arguments: exit code 2. */
        class Usage(
            message: String,
        ) : Answer("usage: $message")

        /** Not allowed: exit code 3. */
        class Denied(
            message: String,
        ) : Answer("denied: $message")
    }

    internal sealed interface HostBridgeDecision {
        data object Allow : HostBridgeDecision

        data object Confirm : HostBridgeDecision

        data class Deny(
            val reason: String,
        ) : HostBridgeDecision
    }

    companion object {
        private const val TAG = "phone"
        private const val MAX_SOCKET_REQ = 1024 * 1024
        private const val DEFAULT_UI_AWAKE_SECONDS = 120
        private const val MAX_UI_AWAKE_SECONDS = 1800
        const val COMMAND = "omalauncher"
        const val OLD_COMMAND = "phone"
        const val SCRIPT = "$COMMAND.sh"
        val COMMANDS = listOf("location", "calendar", "airpods", "battery", "notify", "share", "folders", "ls", "get", "put", "pick", "devices", "install", "uninstall", "forcestop", "freeze", "unfreeze", "toggle", "root", "desktop", "ui", "version")
        val TOGGLES = listOf("wifi", "bluetooth", "data", "airplane", "saver", "nfc")
        private val PRIVILEGED_COMMANDS = setOf("install", "uninstall", "forcestop", "freeze", "unfreeze", "toggle")

        internal fun isPrivilegedCommand(args: List<String>): Boolean =
            when (val cmd = args.firstOrNull()) {
                in PRIVILEGED_COMMANDS -> true
                "root" -> args.getOrNull(1) == "diag"
                else -> false
            }

        internal fun decideHostBridge(
            policy: String,
            ksuActive: Boolean,
            peerUid: Int?,
        ): HostBridgeDecision =
            when (policy) {
                "open" -> HostBridgeDecision.Allow
                "root-only" ->
                    when {
                        !ksuActive -> HostBridgeDecision.Deny("host-bridge-policy is root-only, which requires KernelSU chroot (PRoot has no kernel UID boundary); switch to confirm or open")
                        peerUid == 0 -> HostBridgeDecision.Allow
                        else -> HostBridgeDecision.Deny("requires root (uid 0); run via sudo or change linux.host-bridge-policy")
                    }
                else -> if (ksuActive && peerUid == 0) HostBridgeDecision.Allow else HostBridgeDecision.Confirm
            }

        const val NO_NOTIFICATIONS = "the launcher may not post notifications; turn them on in its settings (permissions), or the \"agents and scripts\" ones in Android's"
        const val NOT_ALLOWED = "the launcher isn't allowed the %s; a widget that shows it asks, or Android's settings for the app"
        const val LOCATION_MS = 10_000L
        const val AIRPODS_MS = 12_000L
        const val CONTROL_MS = 2_000L
        /** Under the script's 2 minutes, so a picker left open says nothing was picked. */
        const val PICK_MS = 110_000L
        const val DAYS = 14
        const val MAX_DAYS = 366
        const val MAX_EVENTS = 1000
        val CONTROLS = Aap.MODES + listOf("next", "conversation", "oneBud", "earDetection", "adaptiveLevel")

        fun argument(text: String): Value =
            when (text) {
                "on" -> bool(true)
                "off" -> bool(false)
                else -> Json.parseOrText(text)
            }

        fun Value.flag(key: String) = ((this as? Obj)?.fields?.get(key) as? Bool)?.v == true

        fun Value.has(key: String) = (this as? Obj)?.fields?.get(key).let { it != null && it != Null && !(it is Num && it.v.isNaN()) }

        fun Value.without(vararg keys: String): Value = (this as? Obj)?.let { o -> Obj(o.fields - keys.toSet()) } ?: this

        suspend fun <T> Flow<T>.settle(
            ms: Long,
            done: (T) -> Boolean,
        ): T? {
            var last: T? = null
            return withTimeoutOrNull(ms) { onEach { last = it }.first(done) } ?: last
        }
    }
}

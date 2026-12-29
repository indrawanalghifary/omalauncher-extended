package dev.omalauncher.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

class KernelSuTest {
    @Test
    fun suBinaryIsAbsoluteAndMountMasterIsOptIn() {
        assertTrue(KernelSu.suBinary().startsWith("/"))
        val plain = KernelSu.suCommand("id -u")
        assertFalse(plain.contains("--mount-master"))
        assertEquals(listOf(KernelSu.suBinary(), "-c", "id -u"), plain)
        val master = KernelSu.suCommand("sh enter_chroot.sh", mountMaster = true)
        assertEquals(listOf(KernelSu.suBinary(), "--mount-master", "-c", "sh enter_chroot.sh"), master)
    }

    @Test
    fun parsesProbeOutputAndChrootCapabilities() {
        val full = KernelSu.parseProbeOutput("0\nCapEff:\t000001ffffffffff\n")
        assertTrue(full.first)
        assertTrue(full.second)
        assertEquals("000001ffffffffff", full.third)

        val emptyCaps = KernelSu.parseProbeOutput("0\nCapEff:\t0000000000000000\n")
        assertTrue(emptyCaps.first)
        assertFalse(emptyCaps.second)
        assertEquals("0000000000000000", emptyCaps.third)

        val minimal = KernelSu.parseProbeOutput("0\nCapEff:\t0000000000240002\n")
        assertTrue(minimal.first)
        assertTrue(minimal.second)

        assertFalse(KernelSu.parseCapEffHasChroot("0000000000200002"))
        assertFalse(KernelSu.parseCapEffHasChroot("0000000000040002"))
        assertFalse(KernelSu.parseCapEffHasChroot("0000000000240000"))
        assertFalse(KernelSu.parseCapEffHasChroot("not-hex"))

        val nonRoot = KernelSu.parseProbeOutput("10609\nCapEff:\t000001ffffffffff\n")
        assertFalse(nonRoot.first)
        assertFalse(nonRoot.second)

        val empty = KernelSu.parseProbeOutput("")
        assertFalse(empty.first)
        assertFalse(empty.second)
    }

    @Test
    fun parsesSeccompModeAndBuildsProviderCommands() {
        assertEquals(0, KernelSu.parseSeccomp("Seccomp:\t0\n"))
        assertEquals(2, KernelSu.parseSeccomp("Name:\tsh\nSeccomp:\t2\n"))
        assertNull(KernelSu.parseSeccomp("Name:\tsh\n"))

        assertEquals(RootProvider.SU, KernelSu.provider())
        assertEquals(KernelSu.suCommand("id -u"), KernelSu.rootCommand("id -u"))

        val fake = kotlin.io.path.createTempFile("libsroot", ".so").toFile().apply { setExecutable(true) }
        try {
            KernelSu.configureSroot(fake)
            assertEquals(
                listOf(fake.absolutePath, "/system/bin/sh", "-c", "id -u"),
                KernelSu.rootCommand("id -u", mountMaster = true, provider = RootProvider.SROOT),
            )
            assertEquals(
                KernelSu.suCommand("id -u", mountMaster = true),
                KernelSu.rootCommand("id -u", mountMaster = true, provider = RootProvider.SU),
            )
        } finally {
            KernelSu.configureSroot(File("/nonexistent/libsroot.so"))
            fake.delete()
        }
    }

    @Test
    fun shellScriptsPassSyntaxAndAndroidSuCliChecks() {
        for (rel in listOf("src/main/assets/enter_chroot.sh", "src/main/assets/android-su.sh", "src/main/assets/user/oma-term")) {
            val script = File(rel)
            assertTrue("missing $rel", script.isFile)
            val check = ProcessBuilder("/bin/sh", "-n", script.absolutePath).redirectErrorStream(true).start()
            assertTrue(check.waitFor(10, TimeUnit.SECONDS))
            assertEquals(check.inputStream.bufferedReader().readText(), 0, check.exitValue())
        }

        val enterChroot = File("src/main/assets/enter_chroot.sh").readText()
        assertTrue(enterChroot.contains("ensure_wayland_sepolicy"))
        assertTrue(enterChroot.contains("wl-sepolicy-v5"))
        assertFalse(enterChroot.contains("wl-sepolicy-v4"))
        assertTrue(enterChroot.contains("allow untrusted_app tmpfs file"))
        assertTrue(enterChroot.contains("ksu magisk apatch"))
        assertTrue(enterChroot.contains("magiskpolicy"))
        assertTrue(enterChroot.contains("/data/adb/ap/bin/apd"))
        assertTrue(enterChroot.contains("apd) _out=\$(\"\$_tool\" sepolicy --live \"\$_rule\" 2>&1) ;;"))
        assertTrue(enterChroot.contains("ksud) _out=\$(\"\$_tool\" sepolicy patch \"\$_rule\" 2>&1) ;;"))
        assertTrue(enterChroot.contains("Syntax error"))
        assertTrue(enterChroot.contains("Unknown action"))
        assertTrue(enterChroot.contains("/proc/self/attr/current"))
        assertTrue(enterChroot.contains(".local/share/pki"))
        assertTrue(enterChroot.contains("ensure_root_home_perms"))
        assertTrue(enterChroot.contains("voice-images"))
        assertTrue(enterChroot.contains("omalauncher-uid-fixed-v8"))
        assertTrue(enterChroot.contains("chown \"\$owner_uid:\$owner_uid\" \"\$ROOTFS/root\""))
        assertTrue(enterChroot.contains("verify_private_mount_ns"))
        assertTrue(enterChroot.contains("ns-holder.info"))
        assertTrue(enterChroot.contains("OMALAUNCHER_STORAGE_MODE"))
        assertTrue(enterChroot.contains("remount,ro,bind"))
        assertTrue(enterChroot.contains("is_mount_readonly"))

        val omaTerm = File("src/main/assets/user/oma-term").readText()
        assertTrue(omaTerm.contains("chown \"\$owner_uid:\$owner_uid\" /root"))

        val androidSu = File("src/main/assets/android-su.sh")
        val androidSuText = androidSu.readText()
        assertTrue(androidSuText.contains("FIX_NULL_FDS"))
        assertTrue(androidSuText.contains("nsenter"))
        assertTrue(androidSuText.contains("/data/adb/ksu/bin"))
        assertTrue(androidSuText.contains("/data/adb/magisk"))
        assertTrue(androidSuText.contains("/data/adb/ap/bin"))
        assertTrue(KernelSu.ROOT_PATH.contains("/data/adb/ksu/bin"))
        assertTrue(KernelSu.ROOT_PATH.contains("/data/adb/magisk"))
        assertTrue(KernelSu.ROOT_PATH.contains("/data/adb/ap/bin"))
        val help = ProcessBuilder("/bin/sh", androidSu.absolutePath, "--help").redirectErrorStream(true).start()
        assertTrue(help.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, help.exitValue())
        assertTrue(help.inputStream.bufferedReader().readText().contains("usage: android-su"))

        val missing =
            ProcessBuilder("/bin/sh", androidSu.absolutePath, "id")
                .apply { environment()["ANDROID_SU_ROOT"] = "/nonexistent-android-host-root" }
                .redirectErrorStream(true)
                .start()
        assertTrue(missing.waitFor(10, TimeUnit.SECONDS))
        assertEquals(1, missing.exitValue())
        assertTrue(missing.inputStream.bufferedReader().readText().contains("root chroot"))

        val fakeRoot = createTempDirectory("fake-android-root").toFile()
        try {
            val bin = File(fakeRoot, "system/bin").apply { mkdirs() }
            File(bin, "sh").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
            File(bin, "env").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
            val missingCmd =
                ProcessBuilder("/bin/sh", androidSu.absolutePath, "-c")
                    .apply { environment()["ANDROID_SU_ROOT"] = fakeRoot.absolutePath }
                    .redirectErrorStream(true)
                    .start()
            assertTrue(missingCmd.waitFor(10, TimeUnit.SECONDS))
            assertEquals(2, missingCmd.exitValue())
        } finally {
            fakeRoot.deleteRecursively()
        }
    }

    @Test
    fun parsesThermalZones() {
        val sample =
            """
            BIG=44100
            MID=41200
            G3D=39500
            battery=34800
            virtual-skin=35100
            invalid=abc
            """.trimIndent()
        val temps = KernelSu.parseThermalOutput(sample)
        assertEquals(44.1, temps["cpu"]!!, 0.01)
        assertEquals(39.5, temps["gpu"]!!, 0.01)
        assertEquals(35.1, temps["skin"]!!, 0.01)
        assertEquals(34.8, temps["battery"]!!, 0.01)
    }

    @Test
    fun parsesWifiStatus() {
        val sample =
            """
            Wifi is enabled
            Wifi is connected to "Home5G"
            SSID: "Home5G", BSSID: aa:bb:cc:dd:ee:ff, RSSI: -54, Link speed: 866Mbps, Frequency: 5180MHz
            """.trimIndent()
        val wifi = KernelSu.parseWifiOutput(sample)
        assertNotNull(wifi)
        assertEquals(-54, wifi?.rssi)
        assertEquals(866, wifi?.linkSpeedMbps)
        assertEquals(5180, wifi?.frequencyMhz)
        assertEquals("Home5G", wifi?.ssid)
    }

    @Test
    fun parsesTelephonySignal() {
        val lteSample = "mSignalStrength=SignalStrength:{mLte=CellSignalStrengthLte: rssi=-65 rsrp=-93 rsrq=-9 rssnr=14}"
        val lte = KernelSu.parseTelephonyOutput(lteSample)
        assertEquals(-93, lte?.dbm)
        assertEquals(-9, lte?.rsrq)
        assertEquals(14, lte?.sinr)
        assertEquals("LTE", lte?.type)

        val nrSample = "mSignalStrength=SignalStrength:{mNr=CellSignalStrengthNr:{ ssRsrp = -87 ssRsrq = -11 ssSinr = 18 }}"
        val nr = KernelSu.parseTelephonyOutput(nrSample)
        assertEquals(-87, nr?.dbm)
        assertEquals(-11, nr?.rsrq)
        assertEquals(18, nr?.sinr)
        assertEquals("5G", nr?.type)
    }

    @Test
    fun execReturnsResultWithoutThrowingWhenSuMissing() {
        val res = KernelSu.exec("true", timeoutSeconds = 1)
        assertTrue(res.exitCode >= 0)
    }

    @Test
    fun grantAppPrivilegesScriptDisablesPhantomProcessKillerNonFatally() {
        val script = KernelSu.grantAppPrivilegesScript("dev.omalauncher")
        assertTrue(script.contains("appops set 'dev.omalauncher' MANAGE_EXTERNAL_STORAGE allow 2>/dev/null || true"))
        assertTrue(script.contains("settings put global settings_enable_monitor_phantom_procs false 2>/dev/null || true"))
        assertTrue(script.contains("device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null || true"))
        val commands = script.split("; ")
        assertEquals(8, commands.size)
        assertTrue(commands.all { it.endsWith("2>/dev/null || true") })
        val syntax = ProcessBuilder("/bin/sh", "-n", "-c", script).redirectErrorStream(true).start()
        assertTrue(syntax.waitFor(10, TimeUnit.SECONDS))
        assertEquals(syntax.inputStream.bufferedReader().readText(), 0, syntax.exitValue())
    }

    @Test
    fun sessionBusLocalConfigAllowsAllUsers() {
        assertTrue(SessionBus.LOCAL_CONFIG.contains("<allow user=\"*\"/>"))
    }

    @Test
    fun pmInstallDefaultsWithoutAutoGrantAndSupportsExplicitGrant() {
        val defScript = KernelSu.pmInstallScript("/tmp/app.apk", "/data/local/tmp/out.apk", grantPermissions = false)
        assertTrue(defScript.contains("pm install -r '/data/local/tmp/out.apk'"))
        assertFalse(defScript.contains(" -g "))

        val grantScript = KernelSu.pmInstallScript("/tmp/app.apk", "/data/local/tmp/out.apk", grantPermissions = true)
        assertTrue(grantScript.contains("pm install -r -g '/data/local/tmp/out.apk'"))
    }

    @Test
    fun fixAppAccessScriptKeepsRootHome0700AndProtectsSymlinksAndShellMetachars() {
        val sandbox = createTempDirectory("fix-app-access").toFile()
        try {
            val workDir = File(sandbox, "work").apply { mkdirs() }
            val rootfs = File(sandbox, "arch").apply { mkdirs() }
            val rootHome = File(rootfs, "root").apply { mkdirs() }
            val miseDir = File(rootHome, ".config/mise").apply { mkdirs() }
            val configFile = File(miseDir, "config.toml").apply { writeText("[tools]\n") }
            val metaFile = File(rootHome, ".config/a'b \$(touch pwned) c").apply { writeText("ok\n") }
            val outsideDir = File(sandbox, "outside").apply { mkdirs() }
            val outsideFile = File(outsideDir, "secret").apply { writeText("stay-locked\n") }
            val outsideLink = File(miseDir, "outside-link")
            Files.createSymbolicLink(outsideLink.toPath(), outsideFile.toPath())

            val readOnly = setOf(PosixFilePermission.OWNER_READ)
            val broadDir =
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.OTHERS_EXECUTE,
                )
            Files.setPosixFilePermissions(rootHome.toPath(), broadDir)
            Files.setPosixFilePermissions(configFile.toPath(), readOnly)
            Files.setPosixFilePermissions(metaFile.toPath(), readOnly)
            Files.setPosixFilePermissions(outsideFile.toPath(), readOnly)

            val idProc = ProcessBuilder("id", "-u").redirectErrorStream(true).start()
            assertTrue(idProc.waitFor(5, TimeUnit.SECONDS))
            val uid = idProc.inputStream.bufferedReader().readText().trim().toIntOrNull()?.takeIf { it > 0 } ?: 10001

            val script =
                KernelSu.fixAppAccessScript(
                    uid = uid,
                    rootfsPath = rootfs.absolutePath,
                    rootHomePath = rootHome.absolutePath,
                    contextRefPath = "",
                    paths =
                        listOf(
                            configFile.absolutePath,
                            metaFile.absolutePath,
                            outsideLink.absolutePath,
                            outsideFile.absolutePath,
                            "${rootfs.absolutePath}/root/../${outsideDir.name}/${outsideFile.name}",
                        ),
                )

            val syntax = ProcessBuilder("/bin/sh", "-n", "-c", script).redirectErrorStream(true).start()
            assertTrue(syntax.waitFor(10, TimeUnit.SECONDS))
            assertEquals(syntax.inputStream.bufferedReader().readText(), 0, syntax.exitValue())

            val exec =
                ProcessBuilder("/bin/sh", "-c", script)
                    .directory(workDir)
                    .redirectErrorStream(true)
                    .start()
            assertTrue(exec.waitFor(10, TimeUnit.SECONDS))
            assertEquals(exec.inputStream.bufferedReader().readText(), 0, exec.exitValue())

            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
                Files.getPosixFilePermissions(rootHome.toPath()),
            )
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(configFile.toPath()),
            )
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(metaFile.toPath()),
            )
            assertEquals(readOnly, Files.getPosixFilePermissions(outsideFile.toPath()))
            assertFalse(File(workDir, "pwned").exists())
            assertFalse(File(rootfs, "pwned").exists())
        } finally {
            sandbox.deleteRecursively()
        }
    }

    @Test
    fun normalizeUnderRootfsConfinesPathsAndRejectsTraversal() {
        val rootAbs = "/data/user/0/dev.omalauncher/files/arch"
        val rootCanon = "/data/data/dev.omalauncher/files/arch"

        assertEquals(
            "$rootCanon/root/.config/mise/config.toml",
            Proot.normalizeUnderRootfs(File("$rootAbs/root/.config/mise/config.toml"), rootAbs, rootCanon),
        )
        assertEquals(
            "$rootCanon/etc/pacman.conf",
            Proot.normalizeUnderRootfs(File("$rootCanon/etc/pacman.conf"), rootAbs, rootCanon),
        )
        assertEquals(
            "$rootCanon/root/.config/mise/config.toml",
            Proot.normalizeUnderRootfs(File("$rootAbs/./root/./.config/mise/config.toml"), rootAbs, rootCanon),
        )
        assertNull(Proot.normalizeUnderRootfs(File("$rootAbs/root/../../etc/passwd"), rootAbs, rootCanon))
        assertNull(Proot.normalizeUnderRootfs(File(rootAbs), rootAbs, rootCanon))
        assertNull(Proot.normalizeUnderRootfs(File("/etc/passwd"), rootAbs, rootCanon))
        assertNull(Proot.normalizeUnderRootfs(File("${rootAbs}2/root/file"), rootAbs, rootCanon))
    }

    @Test
    fun enterChrootFailsClosedWithoutPrivateMountNamespace() {
        val sandbox = createTempDirectory("enter-chroot-guard").toFile()
        try {
            val rootfs = File(sandbox, "arch").apply { mkdirs() }
            val tmpDir = File(sandbox, "tmp").apply { mkdirs() }
            val runDir = File(sandbox, "xdg").apply { mkdirs() }
            val stateDir = File(sandbox, "chroot-state").apply { mkdirs() }
            val script = File("src/main/assets/enter_chroot.sh")
            val proc =
                ProcessBuilder(
                    "/bin/sh",
                    script.absolutePath,
                    rootfs.absolutePath,
                    tmpDir.absolutePath,
                    runDir.absolutePath,
                    "0",
                    "",
                    "",
                    "",
                    "true",
                ).apply {
                    environment()["OMALAUNCHER_IN_NS"] = "1"
                    environment()["OMALAUNCHER_CHROOT_STATE_DIR"] = stateDir.absolutePath
                    redirectErrorStream(true)
                }.start()
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS))
            val out = proc.inputStream.bufferedReader().readText()
            assertFalse("expected fail-closed non-zero exit, got 0: $out", proc.exitValue() == 0)
            val errLog = File(stateDir, "chroot-err.log").takeIf { it.isFile }?.readText().orEmpty()
            assertTrue("expected mount guard log, got out=$out log=$errLog", out.contains("mount guard:") || errLog.contains("mount guard:"))
        } finally {
            sandbox.deleteRecursively()
        }
    }

    @Test
    fun generatedUnmountAndVerifyScriptsPassShellSyntax() {
        val unmount = Proot.unmountAllUnderScript("/data/data/dev.omalauncher/files/arch", "/data/user/0/dev.omalauncher/files/arch", "/data/user/0/dev.omalauncher/files/chroot-state", true)
        val verify = Proot.verifyCleanMountStateScript(listOf("/data/user/0/dev.omalauncher/files/arch", "/data/data/dev.omalauncher/files/arch"), "/data/user/0/dev.omalauncher/files/chroot-state", true)
        for (s in listOf(unmount, verify)) {
            assertTrue(s.contains("/proc/self/mountinfo"))
            assertTrue(s.contains("ns-holder.info"))
            assertTrue(s.contains("/ns/mnt"))
            val check = ProcessBuilder("/bin/sh", "-n", "-c", s).redirectErrorStream(true).start()
            assertTrue(check.waitFor(10, TimeUnit.SECONDS))
            assertEquals(check.inputStream.bufferedReader().readText(), 0, check.exitValue())
        }
    }

    @Test
    fun enterChrootMountinfoReadersGuardIfsAndTmpfilesPreservesRootOwner() {
        val lines = File("src/main/assets/enter_chroot.sh").readLines()
        val stack = ArrayDeque<String>()
        var checkedLoops = 0
        for ((idx, line) in lines.withIndex()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("while ")) {
                stack.addLast(trimmed)
            } else if (trimmed.startsWith("done") && stack.isNotEmpty()) {
                val opener = stack.removeLast()
                if (trimmed.contains("/proc/self/mountinfo")) {
                    checkedLoops++
                    assertTrue(
                        "enter_chroot.sh:${idx + 1} mountinfo loop missing IFS= on '$opener'",
                        opener.contains("IFS="),
                    )
                }
            }
        }
        assertTrue("expected mountinfo loops in enter_chroot.sh", checkedLoops >= 6)
        val scriptText = lines.joinToString("\n")
        assertTrue(scriptText.contains("while IFS= read -r pair; do"))
        assertFalse(scriptText.contains("old_ifs=\$IFS\n    IFS='\n'\n    for pair in \$DATA_BINDS"))
        assertTrue(Proot.TMPFILES_PROVISION_CONF.contains("d- /root :0700 :root :root -"))
        assertTrue(Proot.TMPFILES_PROVISION_CONF.contains("d- /root/.ssh :0700 :root :root -"))
    }
}

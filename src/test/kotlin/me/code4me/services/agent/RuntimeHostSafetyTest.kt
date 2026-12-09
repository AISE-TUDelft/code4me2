package me.code4me.services.agent

import me.code4me.research.proxy.HostPlatform
import me.code4me.research.proxy.writeOwnerOnlyFileAtomically
import me.code4me.research.session.ResearchSessionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.FileInputStream
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Windows safeguards shared by the agent installer, the proxy cache and the registry writers: the
 * bounded retry on locked files, and the Windows-on-Arm platform mapping used everywhere the
 * runtime platform is derived or reported.
 */
class RuntimeHostSafetyTest {
    @Test
    fun `a locked file is retried with the bounded backoff and then succeeds`() {
        val sleeps = mutableListOf<Long>()
        var attempts = 0

        val result =
            LockedFileRetry.run(LockedFileRetry.WINDOWS_DELAYS_MS, sleep = { sleeps += it }) {
                attempts++
                when (attempts) {
                    1 -> throw AccessDeniedException("acp.json")
                    2 -> throw FileSystemException("acp.json", null, "The process cannot access the file because it is being used by another process")
                    else -> "moved"
                }
            }

        assertEquals("moved", result)
        assertEquals(3, attempts)
        assertEquals(listOf(50L, 100L), sleeps)
    }

    @Test
    fun `a file that stays locked fails with the original error after the last delay`() {
        val sleeps = mutableListOf<Long>()
        val error = AccessDeniedException("runtime")

        val thrown =
            assertThrows(AccessDeniedException::class.java) {
                LockedFileRetry.run(LockedFileRetry.WINDOWS_DELAYS_MS, sleep = { sleeps += it }) { throw error }
            }

        assertSame(error, thrown, "callers keep their existing error handling")
        assertEquals(LockedFileRetry.WINDOWS_DELAYS_MS, sleeps)
        assertTrue(LockedFileRetry.WINDOWS_DELAYS_MS.sum() <= 2_000L, "the backoff stays short")
    }

    @Test
    fun `deterministic file errors are not retried`() {
        for (failure in listOf(
            FileAlreadyExistsException("target"),
            NoSuchFileException("source"),
            AtomicMoveNotSupportedException("a", "b", "cross-device"),
        )) {
            var attempts = 0
            assertThrows(failure.javaClass) {
                LockedFileRetry.run(LockedFileRetry.WINDOWS_DELAYS_MS, sleep = { error("must not sleep") }) {
                    attempts++
                    throw failure
                }
            }
            assertEquals(1, attempts, failure.javaClass.simpleName)
        }
    }

    @Test
    fun `without delays the action runs exactly once as before`() {
        var attempts = 0
        assertThrows(AccessDeniedException::class.java) {
            LockedFileRetry.run(emptyList()) {
                attempts++
                throw AccessDeniedException("file")
            }
        }
        assertEquals(1, attempts)
        assertEquals(isWindowsHost(), LockedFileRetry.defaultDelays().isNotEmpty(), "only Windows retries by default")
    }

    /**
     * The real Windows case: a reader (here a [FileInputStream], which like Python's `open()` does
     * not share delete access) holds the capability file and the ACP registry open while the plugin
     * replaces them. Without the retry the replace fails at once.
     */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `an atomic replace waits for a reader that holds the file open on Windows`() {
        val directory = Files.createTempDirectory("locked-replace")
        val capability = directory.resolve("capability.txt")
        Files.writeString(capability, "old")
        val registryPath = directory.resolve("acp.json")
        val registry = AcpRegistryWriter(registryPath)
        registry.registerProxyEntry("Code4Me Research Proxy", "proxy.exe", listOf("--help"), emptyMap()).getOrThrow()

        val replacements: List<Pair<java.nio.file.Path, () -> Unit>> =
            listOf(
                capability to { writeOwnerOnlyFileAtomically(capability, "new") },
                registryPath to {
                    registry.registerProxyEntry("Code4Me Research Proxy", "proxy.exe", listOf("--version"), emptyMap()).getOrThrow()
                },
            )
        for ((target, replace) in replacements) {
            val opened = CountDownLatch(1)
            val reader =
                Thread {
                    FileInputStream(target.toFile()).use {
                        opened.countDown()
                        Thread.sleep(300)
                    }
                }
            reader.start()
            assertTrue(opened.await(5, TimeUnit.SECONDS))

            replace()

            reader.join(5_000)
        }
        assertEquals("new", Files.readString(capability))
        assertTrue(Files.readString(registryPath).contains("--version"))
    }

    @Test
    fun `Windows on Arm maps to the x64 runtime everywhere the platform is derived`() {
        assertTrue(runsX64Emulated("Windows 11", "aarch64"))
        assertTrue(runsX64Emulated("Windows 11", "ARM64"))
        assertFalse(runsX64Emulated("Windows 11", "amd64"))
        assertFalse(runsX64Emulated("Mac OS X", "aarch64"))
        assertFalse(runsX64Emulated("Linux", "aarch64"))

        // The artifact the plugin requests, the proxy platform it selects, and the (os, arch)
        // the server is told all agree for a Windows on Arm host.
        assertEquals("x64", ManagedRuntimeInstaller.architectureId("Windows 11", "aarch64"))
        assertEquals("x64", HostPlatform.arch("Windows 11", "aarch64"))
        assertEquals("x64", ResearchSessionService.canonicalArch("Windows 11", "aarch64"))
        // Native arm64 hosts are unchanged.
        assertEquals("arm64", ManagedRuntimeInstaller.architectureId("Mac OS X", "aarch64"))
        assertEquals("aarch64", HostPlatform.arch("Mac OS X", "aarch64"))
        assertEquals("aarch64", ResearchSessionService.canonicalArch("Mac OS X", "aarch64"))
        assertEquals("aarch64", ResearchSessionService.canonicalArch("Linux", "arm64"))
        assertEquals("x64", ResearchSessionService.canonicalArch("Windows 11", "amd64"))
    }

    @Test
    fun `a failed native module is read from CPython's message in any display language`() {
        // CPython's own words are English; the system text after the colon is localized.
        assertEquals(
            "_pydantic_core",
            WindowsLoadProbe.failedModule(
                "ImportError: DLL load failed while importing _pydantic_core: Dit bestand is geblokkeerd door een beleid.",
            ),
        )
        assertEquals("_rust", WindowsLoadProbe.failedModule("ImportError: DLL load failed with error code 4551 while importing _rust"))
        assertEquals(null, WindowsLoadProbe.failedModule("ModuleNotFoundError: No module named 'pydantic'"))
        assertEquals(4551, WindowsLoadProbe.printedCode("DLL load failed with error code 4551 while importing _rust"))
        assertEquals(null, WindowsLoadProbe.printedCode("DLL load failed while importing _rust: Zugriff verweigert"))
        assertTrue(ManagedRuntimeInstaller.isApplicationControlText("DLL load failed with error code 4556 while importing _rust"))
        assertFalse(ManagedRuntimeInstaller.isApplicationControlText("DLL load failed while importing _rust: Zugriff verweigert"))
    }

    @Test
    fun `a load probe reports the Win32 code from the OSError Python prints`() {
        val traceback =
            "Traceback (most recent call last):\n  File \"<string>\", line 1, in <module>\n" +
                "OSError: [WinError 4551] Een beleid voor toepassingsbeheer heeft dit bestand geblokkeerd"
        assertEquals(4551, WindowsLoadProbe.probedCode(traceback))
        assertEquals(126, WindowsLoadProbe.probedCode("OSError: [WinError 126] Kan opgegeven module niet vinden"))
        assertEquals(null, WindowsLoadProbe.probedCode(""))
        assertTrue(ManagedRuntimeInstaller.isApplicationControlError(4551))
        assertTrue(ManagedRuntimeInstaller.isApplicationControlError(4559))
        assertFalse(ManagedRuntimeInstaller.isApplicationControlError(126))
        assertFalse(ManagedRuntimeInstaller.isApplicationControlError(null))
        assertEquals(
            listOf("C:/runtime/telemetry-acp-proxy.exe", "-I", "-B", "-c", WindowsLoadProbe.PROBE_SCRIPT, Path.of("lib", "x.pyd").toString()),
            WindowsLoadProbe.argv("C:/runtime/telemetry-acp-proxy.exe", Path.of("lib", "x.pyd")),
        )
    }

    /** The agent's self-check (code4me2-server src/code4me2_agent/self_check.py) uses the same codes and phrases. */
    @Test
    fun `Application Control codes and texts match the agent's in installer, preflight and load probe`() {
        assertEquals(setOf(4551, 4556, 4557, 4558, 4559, 4580, 4581, 4582), ApplicationControl.ERRORS)
        for (code in listOf(4580, 4581, 4582)) {
            // A load probe's code (reputation unattainable offline, unfriendly file, explicit deny).
            assertTrue(ManagedRuntimeInstaller.isApplicationControlError(code), "$code")
            assertTrue(ManagedRuntimeInstaller.isApplicationControlText("OSError: [WinError $code] localized text"), "$code")
            assertTrue(ManagedRuntimeInstaller.isApplicationControlText("DLL load failed with error code $code while importing _rust"))
            assertTrue(ManagedRuntimeInstaller.isApplicationControlBlock(java.io.IOException("CreateProcess error=$code, localized")))
            assertEquals(code, WindowsLoadProbe.probedCode("OSError: [WinError $code] Dit bestand is geblokkeerd"))
        }
        for (text in listOf(
            "Your organization used Device Guard to block this app.",
            "An Application Control policy has blocked this file.",
            "This app was blocked by application control.",
            "Smart App Control blocked an app that may be unsafe.",
            "OSError(22, 'blocked', None, 4551) winerror=4551",
            "WinError: 4557",
            "error: 4558",
        )) {
            assertTrue(ManagedRuntimeInstaller.isApplicationControlText(text), text)
        }
        for (text in listOf("error 4551 in a log line", "[WinError 4560] other", "[WinError 45510] other", "exit code 4581")) {
            assertFalse(ManagedRuntimeInstaller.isApplicationControlText(text), text)
        }
        assertFalse(ManagedRuntimeInstaller.isApplicationControlError(4560))
        assertFalse(ManagedRuntimeInstaller.isApplicationControlError(4579))
    }

    @Test
    fun `the load probe finds the module's extension files and nothing else`() {
        val root = Files.createTempDirectory("load-probe-candidates")
        val tagged = root.resolve("lib/pydantic_core/_pydantic_core.cp313-win_amd64.pyd")
        val plain = root.resolve("_pydantic_core.pyd")
        for (path in listOf(
            tagged, plain,
            root.resolve("lib/pydantic_core/_pydantic_core.pyi"),
            root.resolve("lib/other/x_pydantic_core.pyd"),
            root.resolve("lib/other/_pydantic_core_extra.cp313-win_amd64.pyd"),
        )) {
            Files.createDirectories(path.parent)
            Files.writeString(path, "binary")
        }

        assertEquals(listOf(plain, tagged), WindowsLoadProbe.candidates(root, "_pydantic_core"))
        assertEquals(emptyList<Path>(), WindowsLoadProbe.candidates(root, "_rust"))
        assertEquals(emptyList<Path>(), WindowsLoadProbe.candidates(root.resolve("missing"), "_pydantic_core"))
    }
}

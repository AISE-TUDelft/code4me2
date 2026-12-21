package me.code4me.services.agent

import java.nio.file.Files
import java.nio.file.Path

/**
 * Tiny stand-in programs for tests that start a real process. On POSIX it is an `sh` script; on
 * Windows a `.cmd` batch file, which CreateProcess runs through cmd.exe. Every test that uses it
 * therefore runs on the Windows CI runner too, with the same assertions.
 *
 * Batch scripts are written with CRLF line endings and `@echo off`. In batch, `%*` is the
 * argument list as passed and `exit /b N` sets the process exit code.
 */
internal object StandInExecutable {
    val windows: Boolean = isWindowsHost()

    /** Writes `<dir>/<name>` (POSIX) or `<dir>/<name>.cmd` (Windows) and returns its path. */
    fun write(
        dir: Path,
        name: String,
        posix: String,
        windows: String,
    ): Path {
        Files.createDirectories(dir)
        return if (this.windows) {
            val file = dir.resolve("$name.cmd")
            val body = windows.trimIndent().lines().joinToString("\r\n")
            Files.writeString(file, "@echo off\r\n$body\r\n")
            file
        } else {
            val file = dir.resolve(name)
            Files.writeString(file, "#!/bin/sh\n${posix.trimIndent()}\n")
            check(file.toFile().setExecutable(true)) { "could not make $file executable" }
            file
        }
    }

    /** A stand-in that checks its arguments equal [expectedArgs], prints [stdoutLine] and exits 0. */
    fun expectingArgs(
        dir: Path,
        name: String,
        expectedArgs: List<String>,
        stdoutLine: String,
    ): Path {
        val joined = expectedArgs.joinToString(" ")
        return write(
            dir,
            name,
            posix = "[ \"\$*\" = \"$joined\" ] || { echo \"unexpected arguments: \$*\" >&2; exit 7; }\necho '$stdoutLine'",
            windows = "if not \"%*\"==\"$joined\" (\n  echo unexpected arguments: %* 1>&2\n  exit /b 7\n)\necho $stdoutLine",
        )
    }
}

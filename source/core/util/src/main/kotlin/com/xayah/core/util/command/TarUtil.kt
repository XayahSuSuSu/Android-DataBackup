package com.xayah.core.util.command

import com.xayah.core.common.util.toSpaceString
import com.xayah.core.common.util.trim
import com.xayah.core.util.model.ShellResult

object Tar {
    data class StreamCommand(val pack: String, val compressor: String)

    // Treat selected directory names as literals. The APK glob stays separate.
    private fun shellPath(path: String) = "'" + path.replace("'", "'\\''") + "'"

    // Raise the 10 KiB default only for large archives to avoid padding
    // every small TAR backup with a large trailing zero record.
    private fun streamBlocking(size: Long) = if (size >= 64L * 1024 * 1024) "--blocking-factor=512" else ""
    private suspend fun execute(vararg args: String): ShellResult = BaseUtil.execute("tar", *args)

    suspend fun compressInCur(cur: String, src: String, dst: String, extra: String): ShellResult {
        // Move to $cur path.
        BaseUtil.execute("cd", shellPath(cur))

        // Compress
        val result = if (extra.isEmpty()) {
            // tar --totals -cpf - $src > "$dst"
            execute(
                "--totals",
                "-cpf",
                "- $src",
                ">",
                shellPath(dst),
            )
        } else {
            // tar --totals -cpf - $src | $extra > "$dst"
            execute(
                "--totals",
                "-cpf",
                "- $src",
                "|",
                extra,
                ">",
                shellPath(dst),
            )
        }

        // Move back
        BaseUtil.execute("cd", "/")

        return result
    }

    suspend fun compress(exclusionList: List<String>, h: String, srcDir: String, src: String, dst: String, extra: String): ShellResult =
        run {
            val exclusion = exclusionList.trim().map { "--exclude=$it" }.toSpaceString()
            if (extra.isEmpty()) {
                // tar --totals "$exclusion" $h -cpf - -C "$srcDir" -- "$src" > "$dst"
                execute(
                    "--totals",
                    exclusion,
                    h,
                    "-cpf",
                    "-",
                    "-C",
                    shellPath(srcDir),
                    "--",
                    shellPath(src),
                    ">",
                    shellPath(dst),
                )
            } else {
                // tar --totals "$exclusion" $h -cpf - -C "$srcDir" -- "$src" | $extra > "$dst"
                execute(
                    "--totals",
                    exclusion,
                    h,
                    "-cpf",
                    "-",
                    "-C",
                    shellPath(srcDir),
                    "--",
                    shellPath(src),
                    "|",
                    extra,
                    ">",
                    shellPath(dst),
                )
            }
        }

    suspend fun test(src: String, extra: String): ShellResult = if (extra.isEmpty()) {
        // tar -tf "$src" > /dev/null 2>&1
        execute(
            "-tf",
            shellPath(src),
            ">",
            "/dev/null",
            "2>&1",
        )
    } else {
        // zstd -d -c "$src" | tar -tf - > /dev/null 2>&1
        BaseUtil.execute(
            "zstd",
            "-d",
            "-c",
            shellPath(src),
            "|",
            "tar",
            "-tf",
            "-",
            ">",
            "/dev/null",
            "2>&1",
        )
    }

    suspend fun decompress(src: String, dst: String, extra: String): ShellResult = run {
        if (extra.isEmpty()) {
            // tar --totals -xmpf "$src" -C "$dst"
            execute(
                "--totals",
                "-xmpf",
                shellPath(src),
                "-C",
                shellPath(dst),
            )
        } else {
            // zstd -d -c "$src" | tar --totals -xmpf - -C "$dst"
            BaseUtil.execute(
                "zstd",
                "-d",
                "-c",
                shellPath(src),
                "|",
                "tar",
                "--totals",
                "-xmpf",
                "-",
                "-C",
                shellPath(dst),
            )
        }
    }

    suspend fun decompress(exclusionList: List<String>, clear: String, m: Boolean, src: String, dst: String, extra: String): ShellResult = run {
        val exclusion = exclusionList.trim().map { "--exclude=$it" }.toSpaceString()
        if (extra.isEmpty()) {
            // tar --totals "$exclusion" $clear -xmpf "$src" -C "$dst"
            execute(
                "--totals",
                exclusion,
                clear,
                if (m) "-xmpf" else "-xpf",
                shellPath(src),
                "-C",
                shellPath(dst),
            )
        } else {
            // zstd -d -c "$src" | tar --totals "$exclusion" $clear -xmpf - -C "$dst"
            BaseUtil.execute(
                "zstd",
                "-d",
                "-c",
                shellPath(src),
                "|",
                "tar",
                "--totals",
                exclusion,
                clear,
                "-xmpf",
                "-",
                "-C",
                shellPath(dst),
            )
        }
    }

    fun buildCompressInCurStreamCmd(cur: String, src: String, extra: String, size: Long): StreamCommand {
        val quotedCur = shellPath(cur)
        val tarCmd = "cd $quotedCur && exec tar --totals ${streamBlocking(size)} -cpf - $src"
        return StreamCommand(tarCmd, extra)
    }

    fun buildCompressStreamCmd(
        exclusionList: List<String>,
        h: String,
        srcDir: String,
        src: String,
        extra: String,
        size: Long,
    ): StreamCommand {
        val exclusion = exclusionList.trim().map { "--exclude=$it" }.toSpaceString()
        val parts = listOf(
            "tar", "--totals", streamBlocking(size), "--warning=no-file-changed", "--warning=no-file-removed",
            exclusion, h, "-cpf", "-",
            "-C", shellPath(srcDir),
            "--", shellPath(src)
        ).filter { it.isNotBlank() }.joinToString(" ")
        // GNU tar 退出码 1 表示打包期间有文件被后台修改（非致命，例如 QQ/微信推送进程），退出码 2 才是致命错误
        val safeTar = "($parts; rc=\$?; [ \$rc -eq 0 ] || [ \$rc -eq 1 ])"
        return StreamCommand(safeTar, extra)
    }

    // GNU tar prints `Total bytes written: 123456789 (118MiB, 172MiB/s)` on stderr when `--totals` is set.
    private val totalBytesRegex = Regex("""(?m)^Total bytes written:[ \t]*(\d+)(?=[ \t\r]|$)""")

    fun parseTotalBytesWritten(logs: List<String>): Long? {
        for (i in logs.indices.reversed()) {
            val value = totalBytesRegex.findAll(logs[i]).lastOrNull()?.groupValues?.get(1)?.toLongOrNull()
            if (value != null) return value
        }
        return null
    }
}

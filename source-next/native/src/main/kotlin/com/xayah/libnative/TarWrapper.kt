package com.xayah.libnative

import android.os.CancellationSignal
import android.system.Os
import android.system.OsConstants

object TarWrapper {
    fun callCancellableCli(stdOut: String, stdErr: String, argv: Array<String>, cancellation: CancellationSignal): Int {
        if (cancellation.isCanceled) {
            return -1
        }
        val pid = startCli(stdOut, stdErr, argv)
        if (pid <= 0) {
            return -1
        }
        val exitCode: Int
        try {
            // If cancellation was requested while starting tar, registering the listener invokes it immediately.
            cancellation.setOnCancelListener { Os.kill(pid, OsConstants.SIGKILL) }
            waitForCli(pid = pid, reap = false)
        } finally {
            // Wait for any active cancel callback to finish before releasing tar's PID.
            cancellation.setOnCancelListener(null)
            exitCode = waitForCli(pid = pid, reap = true)
        }
        return exitCode
    }

    external fun callCli(stdOut: String, stdErr: String, argv: Array<String>): Int
    private external fun startCli(stdOut: String, stdErr: String, argv: Array<String>): Int
    private external fun waitForCli(pid: Int, reap: Boolean): Int
}

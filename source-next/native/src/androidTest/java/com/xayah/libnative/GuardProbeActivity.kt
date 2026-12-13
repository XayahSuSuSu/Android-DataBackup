package com.xayah.libnative

import android.app.Activity
import android.os.Bundle
import java.io.File

/** Records whether the disposable app ran during the opt-in Root backup test. */
class GuardProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val marker = File(dataDir, "consistency-fixture")
        if (marker.isFile) {
            File(dataDir, "guard-started").appendText(marker.readText())
        }
        finish()
    }
}

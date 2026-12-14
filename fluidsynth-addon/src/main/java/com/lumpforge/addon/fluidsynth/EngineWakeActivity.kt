package com.lumpforge.addon.fluidsynth

import android.app.Activity
import android.os.Bundle

/**
 * Invisible, launcher-less activity. LumpForge opens it explicitly right before
 * binding to [FluidSynthEngineService] so the companion's process is already
 * running when the bind happens. Some vendor start managers (HiOS, MIUI, ...)
 * refuse to cold-start another app's service unless its "autostart" switch is on.
 *
 * It has no intent filter, so it never appears in the app drawer, and it shows no UI.
 */
class EngineWakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Theme.NoDisplay requires finishing before onResume() completes.
        finish()
    }
}

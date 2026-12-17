package io.github.jackwener.dsh.core.engine

import android.content.Context
import java.io.File

/** Unpacks/selects the active engine slot. Runs in :engine. See [KernelManager]. */
object EngineInstaller {
    fun install(context: Context): File = KernelManager.install(context)
}

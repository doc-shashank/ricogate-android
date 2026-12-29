package com.ricogate.mcp.storage

import android.os.Build
import android.os.Environment
import com.ricogate.mcp.BuildConfig
import com.ricogate.mcp.tools.DirectWorkspaceFs
import com.ricogate.mcp.tools.WorkspaceFs
import java.nio.file.Path

/**
 * Flavor-gated Direct Filesystem helper.
 * - On `play` flavor: BuildConfig.ALLOW_DIRECT_STORAGE is false (strictly SAF-only).
 * - On `direct` flavor: Enables DirectWorkspaceFs & pure-Java JGit when All Files Access is granted.
 */
object AndroidDirectStorage {
    fun isFlavorSupported(): Boolean = BuildConfig.ALLOW_DIRECT_STORAGE

    fun hasAllFilesAccess(): Boolean {
        if (!BuildConfig.ALLOW_DIRECT_STORAGE) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun openDirectWorkspace(root: Path): WorkspaceFs {
        check(BuildConfig.ALLOW_DIRECT_STORAGE) {
            "DirectWorkspaceFs is disabled in the Play flavor; use SafWorkspaceFs instead."
        }
        return DirectWorkspaceFs(root)
    }
}

package com.danielealbano.androidremotecontrolmcp.services.mcp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Offline profile: boot never starts network MCP, event channels, or paired-computer services. */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Log.i(TAG, "Offline profile: all remote services remain disabled after boot")
    }

    private companion object {
        const val TAG = "MCP:BootReceiver"
    }
}

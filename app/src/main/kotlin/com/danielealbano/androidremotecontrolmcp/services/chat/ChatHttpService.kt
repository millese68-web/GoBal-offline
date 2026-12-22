package com.danielealbano.androidremotecontrolmcp.services.chat

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/** Disabled legacy root-helper bridge; GoBal Offline uses the embedded local model server directly. */
class ChatHttpService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopSelf(startId)
        return START_NOT_STICKY
    }

    companion object {
        /** Kept as a no-op for existing callers; this profile never starts the helper HTTP bridge. */
        @Suppress("UNUSED_PARAMETER")
        fun start(context: Context) = Unit
    }
}

package com.claudefoss.coderemote

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * Opens a saved file from its notification. It has no screen; it exists so
 * that a file nothing can open says so instead of ignoring the tap.
 */
class OpenFileActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            try {
                view(intent.type)
            } catch (_: ActivityNotFoundException) {
                view("*/*") // offer every app instead
            }
        } catch (e: Exception) {
            DebugLogger.log("ClaudeFossSave", "can't open: $e")
            val text = if (e is ActivityNotFoundException) R.string.open_no_app else R.string.open_failed
            Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
        }
        finish()
    }

    private fun view(type: String?) = startActivity(
        Intent(Intent.ACTION_VIEW).setDataAndType(intent.data, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}

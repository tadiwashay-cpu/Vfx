package com.vvfx.core.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher

/**
 * Opens a file or media picker. Some phones (cut-down Android builds, some work profiles) have no
 * app that answers; then this says so instead of crashing, and returns false.
 */
fun <I> ActivityResultLauncher<I>.launchOrSay(context: Context, input: I): Boolean =
    try {
        launch(input)
        true
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "This phone has no app for picking files", Toast.LENGTH_LONG).show()
        false
    }

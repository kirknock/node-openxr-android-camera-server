package com.nodexr.xrcam

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets

/**
 * Keeps a screen's root clear of the status, navigation and action bars and the keyboard. Apps that target
 * SDK 35+ are always drawn edge to edge; `fitsSystemWindows` is not enough there, because it replaces the
 * view's own padding (the main screen's buttons touched the screen edge) and did not keep the settings'
 * Save button out from under the navigation bar on a real phone (a tap on it went Home).
 */
fun Activity.padContentForSystemBars() = findViewById<ViewGroup>(android.R.id.content).getChildAt(0).padForSystemBars()

fun View.padForSystemBars() {
    val base = intArrayOf(paddingLeft, paddingTop, paddingRight, paddingBottom)
    setOnApplyWindowInsetsListener { v, insets ->
        val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
        v.setPadding(base[0] + bars.left, base[1] + bars.top, base[2] + bars.right, base[3] + bars.bottom)
        WindowInsets.CONSUMED
    }
    requestApplyInsets()
}

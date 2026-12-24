// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.os.Handler
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.LinearLayout
import android.widget.TextView

// Reserve extra width in the compact text slot without displaying a percentage.
internal const val COMPACT_SPACER = "\u2060\u2002\u2009\u200A\u2060"

internal object CompactPodsLayout {
    fun observe(handler: Handler) {
        // Seedling inflates the notification asynchronously, including on cold start.
        val attempts = longArrayOf(200, 300, 600, 900, 1500)
        fun check(index: Int) {
            handler.postDelayed({
                val applied = runCatching {
                    WindowInspector.getGlobalWindowViews().any {
                        (it.layoutParams as? WindowManager.LayoutParams)?.title?.toString() == "SeedlingCard" &&
                            adjust(it, 0)
                    }
                }.getOrDefault(false)
                if (applied) Log.d(TAG, "Compact AirPods layout adjusted")
                else if (index < attempts.lastIndex) check(index + 1)
            }, attempts[index])
        }
        check(0)
    }

    private fun adjust(view: View, depth: Int): Boolean {
        if (depth > 10 || !view.isShown || view !is ViewGroup) return false
        if (view.childCount == 4 && view.getChildAt(0) is LinearLayout &&
            view.getChildAt(2) is LinearLayout) {
            val left = view.getChildAt(0) as LinearLayout
            val right = view.getChildAt(2) as LinearLayout
            if (left.childCount != 1 || right.childCount != 2) return false
            val spacer = right.getChildAt(0)
            val text = ((spacer as? ViewGroup)?.getChildAt(0) as? ViewGroup)?.getChildAt(0) as? TextView
                ?: return false

            val icon = (left.getChildAt(0) as? ViewGroup)?.getChildAt(0) ?: return false
            val ring = (right.getChildAt(1) as? ViewGroup)?.getChildAt(0) ?: return false
            if (icon.width == 0 || ring.width == 0) return false
            // Some Seedling versions measure the spacer, then clear the text before drawing.
            val measuredSpacer = text.height == 0 && spacer.width in
                (ring.width * 0.70f).toInt()..(ring.width * 0.75f).toInt()
            if (text.text.toString() != COMPACT_SPACER && !measuredSpacer) return false
            if (ring.height != ring.width || icon.width <= icon.height) return false
            for (image in listOf(icon, ring)) {
                image.scaleX = 0.9f
                image.scaleY = 0.9f
            }
            return true
        }
        return (0 until view.childCount).any { adjust(view.getChildAt(it), depth + 1) }
    }
}

package dev.reuseui

import android.view.View
import android.view.animation.DecelerateInterpolator

/** Different motion semantics for screens, tabs, and local interactions. */
object UiMotion {
    enum class Kind { SCREEN, TAB, ITEM }

    fun reveal(view: View, kind: Kind) {
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = 0f
        view.translationX = 0f
        view.scaleX = if (kind == Kind.SCREEN) 0.985f else 1f
        view.scaleY = if (kind == Kind.SCREEN) 0.985f else 1f
        val duration = when (kind) {
            Kind.SCREEN -> 200L
            Kind.TAB -> 145L
            Kind.ITEM -> 130L
        }
        view.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(duration).setInterpolator(DecelerateInterpolator()).start()
    }
}

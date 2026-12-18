package io.github.morphstage.app.browser

import android.os.Build
import android.view.Window
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat

data class DisplayModeCandidate(
    val modeId: Int,
    val physicalWidth: Int,
    val physicalHeight: Int,
    val refreshRateHz: Float,
)

/**
 * Edge-to-Edge status bar sync & vivo OriginOS high-refresh display controller (WBS 0.8 / AC-0-06).
 */
object EdgeToEdgeDisplayController {

    fun enableEdgeToEdge(window: Window, darkStatusBarIcons: Boolean = false) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyStatusBarIconStyle(window, darkStatusBarIcons)
    }

    fun applyStatusBarIconStyle(window: Window, darkIcons: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = darkIcons
        controller.isAppearanceLightNavigationBars = darkIcons
    }

    /**
     * Selects the highest refresh-rate display mode matching current physical resolution
     * (e.g. 120 Hz / 144 Hz on vivo OriginOS devices).
     */
    fun selectHighestRefreshRateModeId(
        modes: List<DisplayModeCandidate>,
        currentWidth: Int,
        currentHeight: Int,
    ): Int? {
        return modes
            .filter { it.physicalWidth == currentWidth && it.physicalHeight == currentHeight }
            .maxByOrNull { it.refreshRateHz }
            ?.modeId
    }

    @Suppress("DEPRECATION")
    fun applyHighestRefreshRate(window: Window): Float? {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.context.display
        } else {
            window.windowManager?.defaultDisplay
        } ?: return null

        val activeMode = display.mode ?: return null
        val candidates = display.supportedModes.map { mode ->
            DisplayModeCandidate(
                modeId = mode.modeId,
                physicalWidth = mode.physicalWidth,
                physicalHeight = mode.physicalHeight,
                refreshRateHz = mode.refreshRate,
            )
        }
        val bestId = selectHighestRefreshRateModeId(
            modes = candidates,
            currentWidth = activeMode.physicalWidth,
            currentHeight = activeMode.physicalHeight,
        ) ?: return activeMode.refreshRate

        if (bestId != activeMode.modeId) {
            val attrs = window.attributes
            attrs.preferredDisplayModeId = bestId
            window.attributes = attrs
        }
        return candidates.firstOrNull { it.modeId == bestId }?.refreshRateHz
    }
}

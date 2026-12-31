package sh.arek.gloaming.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import sh.arek.gloaming.ui.theme.LocalPalette
import sh.arek.gloaming.ui.theme.Palettes

/**
 * Hides the status bar while the theme around this is night vision, and shows
 * it again after.
 *
 * Its clock and icons are the system's, white where the phone is in dark
 * mode, and no app can turn them red: in night vision the only way to be rid
 * of them is to be rid of the bar. A swipe down from the top brings it back for a
 * moment.
 *
 * Once at the root covers the screens. A sheet or a dialog is a window of its
 * own, and the bar follows whichever window is in front, so each of those
 * calls this from its content as well.
 */
@Composable
fun HideStatusBarInNightVision() {
    val inNightVision = LocalPalette.current == Palettes.Night
    val view = LocalView.current
    val dialog = (view.parent as? DialogWindowProvider)?.window
    val window = dialog ?: LocalContext.current.findActivity()?.window ?: return
    DisposableEffect(window, view, inNightVision) {
        if (!inNightVision) return@DisposableEffect onDispose {}
        val bars = WindowCompat.getInsetsController(window, view)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.statusBars())
        onDispose {
            // A sheet's window goes with it, and the one behind decides then:
            // showing the bar on the way out would only flash it.
            if (dialog == null) bars.show(WindowInsetsCompat.Type.statusBars())
        }
    }
}

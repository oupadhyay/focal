package app.focal

import android.view.KeyEvent

/**
 * High-level browser actions triggered by physical / Bluetooth / foldable hardware keyboards.
 */
sealed interface FocalKeyboardAction {
    data object FocusSearch : FocalKeyboardAction
    data object NewTab : FocalKeyboardAction
    data object NewPrivateTab : FocalKeyboardAction
    data object CloseCurrentTab : FocalKeyboardAction
    data object UndoCloseTab : FocalKeyboardAction
    data object FindInPage : FocalKeyboardAction
    data object Reload : FocalKeyboardAction
    data object NextTab : FocalKeyboardAction
    data object PreviousTab : FocalKeyboardAction
    data object NavigateBack : FocalKeyboardAction
    data object NavigateForward : FocalKeyboardAction
    /** 0-based tab index (`0..7`), or `-1` for `Ctrl+9` ("select last tab"). */
    data class SelectTabAtIndex(val index: Int) : FocalKeyboardAction
    data object OpenBookmarks : FocalKeyboardAction
    data object OpenHistory : FocalKeyboardAction
    data object OpenDownloads : FocalKeyboardAction
    data object PrintOrSavePdf : FocalKeyboardAction
    data object OpenSettings : FocalKeyboardAction
    data object ToggleSidebar : FocalKeyboardAction
    data object DismissOrStop : FocalKeyboardAction
}

/**
 * Pure-Kotlin hardware keyboard shortcut resolver shared by `MainActivity.dispatchKeyEvent` and
 * JVM unit tests.
 *
 * Strictly preserves text-editing shortcuts (`Ctrl+A`/`C`/`V`/`X`/`Z`/`Y`, arrow keys) when an
 * input field has focus, while supporting desktop/tablet-grade browser navigation (`Ctrl+L`,
 * `Ctrl+T`, `Ctrl+W`, `Ctrl+Shift+T`, `Ctrl+F`, `Ctrl+Tab`, `Alt+←/→`, `Ctrl+1..9`, `Ctrl+P`,
 * `Ctrl+B/H/J/,/\`, `F5`, and `Esc`).
 */
internal object FocalKeyboardShortcuts {

    fun resolve(
        keyCode: Int,
        isCtrlPressed: Boolean,
        isAltPressed: Boolean,
        isShiftPressed: Boolean,
        isMetaPressed: Boolean = false,
        hasTextInputFocus: Boolean = false,
    ): FocalKeyboardAction? {
        // Primary command modifier: Ctrl on Android/ChromeOS/Windows/Linux, or Meta/Cmd on Apple keyboards
        val hasPrimaryModifier = (isCtrlPressed || isMetaPressed) && !isAltPressed

        if (keyCode == KeyEvent.KEYCODE_ESCAPE && !isCtrlPressed && !isAltPressed && !isMetaPressed) {
            return FocalKeyboardAction.DismissOrStop
        }
        if (keyCode == KeyEvent.KEYCODE_F5 && !isCtrlPressed && !isAltPressed && !isMetaPressed) {
            return FocalKeyboardAction.Reload
        }

        if (isAltPressed && !isCtrlPressed && !isMetaPressed) {
            return when (keyCode) {
                KeyEvent.KEYCODE_D -> FocalKeyboardAction.FocusSearch
                KeyEvent.KEYCODE_DPAD_LEFT -> if (hasTextInputFocus) null else FocalKeyboardAction.NavigateBack
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (hasTextInputFocus) null else FocalKeyboardAction.NavigateForward
                else -> null
            }
        }

        if (!hasPrimaryModifier) return null

        return when (keyCode) {
            KeyEvent.KEYCODE_L -> FocalKeyboardAction.FocusSearch
            KeyEvent.KEYCODE_T -> if (isShiftPressed) {
                FocalKeyboardAction.UndoCloseTab
            } else {
                FocalKeyboardAction.NewTab
            }
            KeyEvent.KEYCODE_N -> if (isShiftPressed) FocalKeyboardAction.NewPrivateTab else null
            KeyEvent.KEYCODE_W -> FocalKeyboardAction.CloseCurrentTab
            KeyEvent.KEYCODE_F -> FocalKeyboardAction.FindInPage
            KeyEvent.KEYCODE_R -> FocalKeyboardAction.Reload
            KeyEvent.KEYCODE_TAB -> if (isShiftPressed) {
                FocalKeyboardAction.PreviousTab
            } else {
                FocalKeyboardAction.NextTab
            }
            KeyEvent.KEYCODE_PAGE_DOWN -> FocalKeyboardAction.NextTab
            KeyEvent.KEYCODE_PAGE_UP -> FocalKeyboardAction.PreviousTab
            KeyEvent.KEYCODE_B -> FocalKeyboardAction.OpenBookmarks
            KeyEvent.KEYCODE_H -> FocalKeyboardAction.OpenHistory
            KeyEvent.KEYCODE_J -> FocalKeyboardAction.OpenDownloads
            KeyEvent.KEYCODE_P -> FocalKeyboardAction.PrintOrSavePdf
            KeyEvent.KEYCODE_COMMA -> FocalKeyboardAction.OpenSettings
            KeyEvent.KEYCODE_BACKSLASH -> FocalKeyboardAction.ToggleSidebar
            KeyEvent.KEYCODE_S -> if (isShiftPressed) FocalKeyboardAction.ToggleSidebar else null
            KeyEvent.KEYCODE_1 -> FocalKeyboardAction.SelectTabAtIndex(0)
            KeyEvent.KEYCODE_2 -> FocalKeyboardAction.SelectTabAtIndex(1)
            KeyEvent.KEYCODE_3 -> FocalKeyboardAction.SelectTabAtIndex(2)
            KeyEvent.KEYCODE_4 -> FocalKeyboardAction.SelectTabAtIndex(3)
            KeyEvent.KEYCODE_5 -> FocalKeyboardAction.SelectTabAtIndex(4)
            KeyEvent.KEYCODE_6 -> FocalKeyboardAction.SelectTabAtIndex(5)
            KeyEvent.KEYCODE_7 -> FocalKeyboardAction.SelectTabAtIndex(6)
            KeyEvent.KEYCODE_8 -> FocalKeyboardAction.SelectTabAtIndex(7)
            KeyEvent.KEYCODE_9 -> FocalKeyboardAction.SelectTabAtIndex(-1)
            else -> null
        }
    }

    fun resolve(
        event: KeyEvent,
        hasTextInputFocus: Boolean = false,
    ): FocalKeyboardAction? {
        if (event.action != KeyEvent.ACTION_DOWN) return null
        // Allow key repeats only for tab stepping; suppress repeats on destructive/modal actions
        if (event.repeatCount > 0 &&
            event.keyCode != KeyEvent.KEYCODE_TAB &&
            event.keyCode != KeyEvent.KEYCODE_PAGE_UP &&
            event.keyCode != KeyEvent.KEYCODE_PAGE_DOWN
        ) {
            return null
        }
        return resolve(
            keyCode = event.keyCode,
            isCtrlPressed = event.isCtrlPressed,
            isAltPressed = event.isAltPressed,
            isShiftPressed = event.isShiftPressed,
            isMetaPressed = event.isMetaPressed,
            hasTextInputFocus = hasTextInputFocus,
        )
    }
}

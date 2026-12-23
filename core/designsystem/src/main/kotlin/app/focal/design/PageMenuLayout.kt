package app.focal.design

import androidx.compose.runtime.Immutable

/** The two cards of the page menu. */
enum class PageMenuCard(val title: String) {
    PAGE("This Page"),
    TOOLS("Tools"),
}

/** Page menu rows the user can move and hide, in their default order. */
enum class PageMenuAction(
    val id: String,
    val title: String,
    val card: PageMenuCard,
    /** `false` for Settings: hiding it would leave no way back to this choice. */
    val canHide: Boolean = true,
) {
    BOOKMARKS("bookmarks", "Bookmarks", PageMenuCard.PAGE),
    READER_MODE("reader", "Reader Mode", PageMenuCard.PAGE),
    TRANSLATE("translate", "Translate Page", PageMenuCard.PAGE),
    DESKTOP_SITE("desktop", "Desktop Site", PageMenuCard.PAGE),
    SUMMARIZE("summarize", "Summarize Page", PageMenuCard.PAGE),
    FIND_IN_PAGE("find", "Find in Page", PageMenuCard.TOOLS),
    HIDE_ELEMENTS("hide_elements", "Hide Elements", PageMenuCard.TOOLS),
    SAVE_AS_PDF("pdf", "Save as PDF / Print", PageMenuCard.TOOLS),
    FULL_PAGE_SCREENSHOT("screenshot", "Full-Page Screenshot", PageMenuCard.TOOLS),
    HISTORY("history", "History", PageMenuCard.TOOLS),
    DOWNLOADS("downloads", "Downloads", PageMenuCard.TOOLS),
    SETTINGS("settings", "Settings", PageMenuCard.TOOLS, canHide = false),
    SNOOZE_TAB("snooze", "Snooze Tab", PageMenuCard.TOOLS),
    ADD_TO_HOME_SCREEN("home_screen", "Add to Home Screen", PageMenuCard.TOOLS),
}

/** The user's order and hidden rows. [order] always holds every [PageMenuAction] exactly once. */
@Immutable
data class PageMenuLayout(
    val order: List<PageMenuAction> = PageMenuAction.entries,
    val hidden: Set<PageMenuAction> = emptySet(),
) {
    fun actions(card: PageMenuCard): List<PageMenuAction> = order.filter { it.card == card }

    fun visibleActions(card: PageMenuCard): List<PageMenuAction> = actions(card).filter { it !in hidden }

    fun withVisibility(action: PageMenuAction, visible: Boolean): PageMenuLayout = when {
        visible -> copy(hidden = hidden - action)
        action.canHide -> copy(hidden = hidden + action)
        else -> this
    }

    /** Moves [action] by one place inside its card. */
    fun moved(action: PageMenuAction, up: Boolean): PageMenuLayout {
        val siblings = actions(action.card)
        val other = siblings.getOrNull(siblings.indexOf(action) + if (up) -1 else 1) ?: return this
        return copy(
            order = order.map {
                when (it) {
                    action -> other
                    other -> action
                    else -> it
                }
            },
        )
    }

    fun encodeOrder(): String = order.joinToString(",") { it.id }

    fun encodeHidden(): String = hidden.joinToString(",") { it.id }

    companion object {
        /** Ignores rows this version does not know and adds new rows at the end, so updates never lose one. */
        fun decode(order: String?, hidden: String?): PageMenuLayout {
            fun parse(raw: String?) = raw.orEmpty().split(',').mapNotNull { id ->
                PageMenuAction.entries.firstOrNull { it.id == id }
            }
            return PageMenuLayout(
                order = (parse(order) + PageMenuAction.entries).distinct(),
                hidden = parse(hidden).filterTo(mutableSetOf()) { it.canHide },
            )
        }
    }
}

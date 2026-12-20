package run.freefall.android.core

/**
 * Fail-closed rules for confirmations. The user's preference is the only input to
 * the `confirmations` flag sent in session.create; a missing overlay permission
 * must never switch confirmations off. Confirm requests are denied instead.
 */
object ConfirmationPolicy {
    enum class Route { ASK_USER, DENY }

    fun sessionFlag(userPreference: Boolean): Boolean = userPreference

    fun route(overlayAttached: Boolean): Route = if (overlayAttached) Route.ASK_USER else Route.DENY
}

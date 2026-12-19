package run.freefall.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfirmationPolicyTest {
    @Test fun sessionFlagFollowsTheUserPreferenceOnly() {
        assertTrue(ConfirmationPolicy.sessionFlag(true))
        assertFalse(ConfirmationPolicy.sessionFlag(false))
    }

    @Test fun missingOverlayDeniesInsteadOfSkippingTheQuestion() {
        assertEquals(ConfirmationPolicy.Route.DENY, ConfirmationPolicy.route(overlayAttached = false))
    }

    @Test fun attachedOverlayAsksTheUser() {
        assertEquals(ConfirmationPolicy.Route.ASK_USER, ConfirmationPolicy.route(overlayAttached = true))
    }
}

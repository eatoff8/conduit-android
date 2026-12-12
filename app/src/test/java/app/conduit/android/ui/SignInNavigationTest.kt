package app.conduit.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #149: the navigation decisions behind leaving the "Connect to
 * Hermes" screen. The NavHost itself is not exercised in this harness (no
 * instrumented back-stack tests), so the rules it wires are pinned here at
 * the seams [AppNav] actually calls: the cold-start destination and whether
 * a sign-in entry may return to the existing session.
 */
class SignInNavigationTest {

    // --- cold start: saved credentials land on Sessions ---

    @Test
    fun `cold start with saved credentials lands on sessions`() {
        assertEquals("sessions", signInStartDestination(startSignedIn = true))
    }

    @Test
    fun `cold start without credentials lands on sign-in`() {
        assertEquals("signin", signInStartDestination(startSignedIn = false))
    }

    // --- returning from a new-dashboard attempt ---

    @Test
    fun `a session below the sign-in entry makes it cancellable`() {
        assertTrue(
            signInCanReturnToExistingSession(
                previousRoute = "sessions",
                hasSavedCredentials = true,
                isBadCredentials = false,
            ),
        )
    }

    @Test
    fun `a restored sign-in entry alone is cancellable while credentials exist`() {
        // Process death restored only the sign-in entry (the old trapped
        // screen); saved credentials are what is returned to.
        assertTrue(
            signInCanReturnToExistingSession(
                previousRoute = null,
                hasSavedCredentials = true,
                isBadCredentials = false,
            ),
        )
    }

    @Test
    fun `a first run cannot return anywhere`() {
        assertFalse(
            signInCanReturnToExistingSession(
                previousRoute = null,
                hasSavedCredentials = false,
                isBadCredentials = false,
            ),
        )
    }

    @Test
    fun `a sign-in restored alone after refused credentials does not offer return`() {
        // Sessions bounce a BadCredentials session straight back to sign-in;
        // offering to return there would only loop.
        assertFalse(
            signInCanReturnToExistingSession(
                previousRoute = null,
                hasSavedCredentials = true,
                isBadCredentials = true,
            ),
        )
    }
}

package io.github.soclear.oneuix.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartConnectivityStateTest {
    @Test
    fun connectingWithoutValidationKeepsCellularIcons() {
        val state = SmartConnectivityState<String>()
        assertNull(state.update("wifi", isValidated = false))
        assertFalse(state.hideCellular)
    }

    @Test
    fun validationHidesAndLossRestores() {
        val state = SmartConnectivityState<String>()
        assertEquals(true, state.update("wifi", isValidated = true))
        assertTrue(state.hideCellular)
        // Repeated capability callbacks are not transitions.
        assertNull(state.update("wifi", isValidated = true))
        assertEquals(false, state.remove("wifi"))
        assertFalse(state.hideCellular)
    }

    @Test
    fun switchingNetworksDoesNotFlashCellularIcons() {
        val state = SmartConnectivityState<String>()
        state.update("old", isValidated = true)
        // The new access point validates before the old one is lost.
        assertNull(state.update("new", isValidated = true))
        assertNull(state.remove("old"))
        assertTrue(state.hideCellular)
        assertEquals(false, state.remove("new"))
    }

    @Test
    fun losingValidationRestoresCellularIcons() {
        val state = SmartConnectivityState<String>()
        state.update("wifi", isValidated = true)
        assertEquals(false, state.update("wifi", isValidated = false))
        assertNull(state.remove("wifi"))
    }

    @Test
    fun losingUnknownNetworkIsIgnored() {
        val state = SmartConnectivityState<String>()
        assertNull(state.remove("never-seen"))
    }
}

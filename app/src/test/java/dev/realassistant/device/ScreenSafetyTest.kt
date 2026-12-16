package dev.realassistant.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenSafetyTest {

    @Test
    fun blocksDenylistedSystemAndSelfPackages() {
        val blocked = listOf(
            "dev.realassistant",
            "dev.realassistant.debug",
            "com.android.settings",
            "com.android.settings.intelligence",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.vending",
            "com.android.systemui",
            "COM.ANDROID.SETTINGS",
            "",
            "   ",
        )
        for (pkg in blocked) {
            assertTrue("Expected '$pkg' to be blocked", ScreenSafety.isBlockedPackage(pkg))
        }
    }

    @Test
    fun blocksPasswordManagerWalletAndBankingKeywords() {
        val sensitive = listOf(
            "com.1password.android",
            "com.agilebits.onepassword",
            "com.x8bit.bitwarden",
            "keepass2android.keepass2android",
            "com.lastpass.lpandroid",
            "com.dashlane",
            "com.google.android.apps.walletnfcrel",
            "com.paypal.android.p2pmobile",
            "com.venmo",
            "com.google.android.apps.authenticator2",
            "com.example.mobile.banking",
            "com.anz.android.gomoney",
            "proton.android.pass",
            "com.commbank.netbank",
            "au.com.nab.mobile",
        )
        for (pkg in sensitive) {
            assertTrue("Expected '$pkg' to be blocked", ScreenSafety.isBlockedPackage(pkg))
        }
    }

    @Test
    fun allowsOrdinaryUserApps() {
        val allowed = listOf(
            "com.spotify.music",
            "com.android.chrome",
            "com.google.android.apps.maps",
            "com.google.android.youtube",
            "com.google.android.deskclock",
            "com.google.android.gm",
            "com.slack",
        )
        for (pkg in allowed) {
            assertFalse("Expected '$pkg' to be allowed", ScreenSafety.isBlockedPackage(pkg))
        }
    }

    @Test
    fun requiresConfirmationForCommitAndDestructiveVerbsOnClickAndLongClick() {
        val sensitiveLabels = listOf(
            "Pay $19.99",
            "Buy now",
            "Purchase ticket",
            "Order coffee",
            "Transfer $50",
            "Send message",
            "Post reply",
            "Publish story",
            "Delete draft",
            "Remove item",
            "Uninstall app",
            "Confirm booking",
            "Submit form",
            "Allow while using the app",
            "Grant access",
            "Proceed to Checkout",
            "Place order",
        )
        for (action in listOf("click", "long_click", "CLICK")) {
            for (label in sensitiveLabels) {
                assertTrue(
                    "Expected confirmation for action='$action' label='$label'",
                    ScreenSafety.requiresConfirmation(action, label),
                )
            }
        }
    }

    @Test
    fun skipsConfirmationForBenignButtonsAndWordBoundaryFalsePositives() {
        val benignLabels = listOf(
            "Play",
            "Next",
            "Search",
            "Pause",
            "Back",
            "Display",
            "Border",
            "Replay",
            "Sender details",
            "More options",
            "",
        )
        for (label in benignLabels) {
            assertFalse(
                "Did not expect confirmation for click on '$label'",
                ScreenSafety.requiresConfirmation("click", label),
            )
            assertFalse(
                "Did not expect confirmation for long_click on '$label'",
                ScreenSafety.requiresConfirmation("long_click", label),
            )
        }
    }

    @Test
    fun skipsConfirmationForNonClickActions() {
        for (action in listOf("set_text", "scroll_forward", "scroll_backward", "focus")) {
            assertFalse(
                "Did not expect confirmation for '$action'",
                ScreenSafety.requiresConfirmation(action, "Pay and Delete now"),
            )
        }
    }

    @Test
    fun ranksAppsExactThenPrefixThenWordThenSubstringAndCapsAtTen() {
        val apps = listOf(
            AppCandidate("app1", "City Submaps", "com.city.submaps"),
            AppCandidate("app2", "Google Maps", "com.google.android.apps.maps"),
            AppCandidate("app3", "Maps Go", "com.google.android.apps.mapslite"),
            AppCandidate("app4", "Maps", "com.example.maps"),
            AppCandidate("app5", "Navigation Helper", "com.helper.maps.pro"),
            AppCandidate("app6", "Spotify", "com.spotify.music"),
        )

        val ranked = ScreenSafety.rankApps(apps, "MAPS")
        assertEquals(
            listOf("Maps", "Maps Go", "Google Maps", "City Submaps", "Navigation Helper"),
            ranked.map { it.label },
        )
    }

    @Test
    fun blankQueryReturnsTopTenAlphabeticallyAndQueryCapsAtTen() {
        val manyApps = (1..15).map { idx ->
            val letter = ('A' + (15 - idx))
            AppCandidate("app$idx", "Tool $letter", "com.example.tool$idx")
        }

        val blankRanked = ScreenSafety.rankApps(manyApps, "   ")
        assertEquals(10, blankRanked.size)
        assertEquals("Tool A", blankRanked.first().label)
        assertEquals("Tool J", blankRanked.last().label)

        val queryRanked = ScreenSafety.rankApps(manyApps, "tool")
        assertEquals(10, queryRanked.size)
        assertEquals(emptyList<AppCandidate>(), ScreenSafety.rankApps(manyApps, "nonexistent-xyz"))
    }
}

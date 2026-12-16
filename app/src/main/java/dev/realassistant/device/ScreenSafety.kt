package dev.realassistant.device

import java.util.Locale

data class AppCandidate(
    val id: String,
    val label: String,
    val packageName: String,
)

/**
 * Pure-Kotlin safety and ranking logic for Android screen interaction and app launch.
 * Kept free of Android framework types so it can be thoroughly unit-tested on the JVM.
 */
object ScreenSafety {
    const val MAX_SNAPSHOT_NODES = 80
    const val MAX_SNAPSHOT_BYTES = 6 * 1024
    const val MAX_APP_RESULTS = 10

    private val blockedPackages = setOf(
        "dev.realassistant",
        "com.android.settings",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.vending",
        "com.android.systemui",
        "com.android.credentialmanager",
        "com.google.android.gms",
    )

    private val blockedKeywords = listOf(
        "1password",
        "onepassword",
        "bitwarden",
        "keepass",
        "lastpass",
        "dashlane",
        "wallet",
        "paypal",
        "venmo",
        "cashapp",
        "revolut",
        "authenticator",
        "biometric",
        "bank",
        "chase",
    )

    private val confirmationActions = setOf("click", "long_click")

    private val confirmationTokens = setOf(
        "pay",
        "buy",
        "purchase",
        "order",
        "transfer",
        "withdraw",
        "send",
        "reply",
        "post",
        "publish",
        "share",
        "call",
        "delete",
        "remove",
        "erase",
        "uninstall",
        "install",
        "subscribe",
        "confirm",
        "submit",
        "accept",
        "agree",
        "allow",
        "grant",
        "checkout",
    )

    private val wordRegex = Regex("[\\p{L}\\p{N}]+")

    fun isBlockedPackage(pkg: String): Boolean {
        val normalized = pkg.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return true
        if (blockedPackages.any { denied -> normalized == denied || normalized.startsWith("$denied.") }) {
            return true
        }
        return blockedKeywords.any { keyword -> normalized.contains(keyword) }
    }

    fun requiresConfirmation(action: String, label: String): Boolean {
        if (action.trim().lowercase(Locale.ROOT) !in confirmationActions) return false
        val tokens = tokenize(label)
        if (tokens.isEmpty()) return false
        return tokens.any { it in confirmationTokens }
    }

    fun rankApps(apps: List<AppCandidate>, query: String): List<AppCandidate> {
        val trimmed = query.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty()) {
            return apps
                .sortedWith(
                    compareBy<AppCandidate> { it.label.lowercase(Locale.ROOT) }
                        .thenBy { it.packageName.lowercase(Locale.ROOT) }
                        .thenBy { it.id },
                )
                .take(MAX_APP_RESULTS)
        }
        val queryTokens = tokenize(trimmed)
        return apps
            .mapNotNull { candidate ->
                val score = matchScore(candidate, trimmed, queryTokens) ?: return@mapNotNull null
                candidate to score
            }
            .sortedWith(
                compareBy<Pair<AppCandidate, Int>> { it.second }
                    .thenBy { it.first.label.length }
                    .thenBy { it.first.label.lowercase(Locale.ROOT) }
                    .thenBy { it.first.packageName.lowercase(Locale.ROOT) },
            )
            .take(MAX_APP_RESULTS)
            .map { it.first }
    }

    private fun matchScore(candidate: AppCandidate, query: String, queryTokens: List<String>): Int? {
        val label = candidate.label.trim().lowercase(Locale.ROOT)
        val pkg = candidate.packageName.trim().lowercase(Locale.ROOT)
        if (label == query) return 0
        if (label.startsWith(query)) return 1
        val labelWords = tokenize(label)
        if (labelWords.any { it.startsWith(query) }) return 2
        if (label.contains(query)) return 3
        if (queryTokens.size > 1 && queryTokens.all { qt -> labelWords.any { it.startsWith(qt) } || label.contains(qt) }) {
            return 4
        }
        if (pkg.contains(query)) return 5
        return null
    }

    private fun tokenize(text: String): List<String> =
        wordRegex.findAll(text.lowercase(Locale.ROOT)).map { it.value }.toList()
}

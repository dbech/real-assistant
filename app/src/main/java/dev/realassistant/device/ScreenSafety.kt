package dev.realassistant.device

import java.util.Locale

data class AppCandidate(
    val id: String,
    val label: String,
    val packageName: String,
)

data class ScreenAppPolicy(
    val blockedPackages: Set<String> = emptySet(),
    val allowedPackages: Set<String> = emptySet(),
) {
    companion object {
        val EMPTY = ScreenAppPolicy()
    }
}

enum class ScreenAppOverride { DEFAULT, BLOCK, ALLOW }

enum class ScreenPackageDecision {
    ALWAYS_BLOCKED,
    BLOCKED_BY_USER,
    ALLOWED_BY_USER,
    BLOCKED_BY_DEFAULT,
    ALLOWED_BY_DEFAULT,
}

/**
 * Pure-Kotlin safety and ranking logic for Android screen interaction and app launch.
 * Kept free of Android framework types so it can be thoroughly unit-tested on the JVM.
 */
object ScreenSafety {
    const val MAX_SNAPSHOT_NODES = 80
    const val MAX_SNAPSHOT_BYTES = 6 * 1024
    const val MAX_APP_RESULTS = 10

    // Self and core OS security boundaries that can never be overridden by user allowlists.
    private val alwaysBlockedPackages = setOf(
        "club.funnyhat.realassistant",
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

    // Sensitive third-party packages blocked by default unless explicitly allowed by the user.
    private val defaultSensitivePackages = setOf(
        // Password managers & authenticators
        "proton.android.pass",
        "com.nordpass.android.app.password.manager",
        "com.roboform.android",
        "com.enpass.android",
        "com.keepersecurity.keeper",
        "com.authy.authy",
        "com.duosecurity.duomobile",
        "com.okta.android.auth",
        "com.azure.authenticator",
        "com.yubico.yubioath",
        // Banking & finance apps whose package names omit generic keywords
        "com.anz.android.gomoney",
        "com.anz.android",
        "com.commbank.netbank",
        "au.com.nab.mobile",
        "org.westpac.bank",
        "com.stgeorge.bank",
        "com.macquarie.mobile.banking",
        "au.com.ingdirect.android",
        "au.com.up.money",
        "com.bofa.android",
        "com.wf.wellsfargomobile",
        "com.citi.citimobile",
        "com.americanexpress.android.acctsvcs.us",
        "com.usaa.mobile.android.usaa",
        "com.squareup.cash",
        "com.transferwise.android",
        "com.monzo.android",
        "com.coinbase.android",
        "com.binance.dev",
        "com.kraken.invest.app",
    )

    private val blockedKeywords = listOf(
        "1password",
        "onepassword",
        "bitwarden",
        "keepass",
        "lastpass",
        "dashlane",
        "nordpass",
        "enpass",
        "keepersecurity",
        "roboform",
        "authy",
        "duomobile",
        "wallet",
        "paypal",
        "venmo",
        "cashapp",
        "revolut",
        "transferwise",
        "monzo",
        "coinbase",
        "binance",
        "authenticator",
        "biometric",
        "bank",
        "netbank",
        "commbank",
        "westpac",
        "gomoney",
        "chase",
        "citimobile",
        "wellsfargo",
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

    fun normalizePackageName(pkg: String): String = pkg.trim().lowercase(Locale.ROOT)

    fun isAlwaysBlockedPackage(pkg: String): Boolean {
        val normalized = normalizePackageName(pkg)
        if (normalized.isEmpty()) return true
        return matchesAnyPackage(normalized, alwaysBlockedPackages)
    }

    fun isDefaultSensitivePackage(pkg: String): Boolean {
        val normalized = normalizePackageName(pkg)
        if (normalized.isEmpty()) return true
        if (matchesAnyPackage(normalized, defaultSensitivePackages)) return true
        return blockedKeywords.any { keyword -> normalized.contains(keyword) }
    }

    fun evaluatePackage(
        pkg: String,
        policy: ScreenAppPolicy = ScreenAppPolicy.EMPTY,
    ): ScreenPackageDecision {
        val normalized = normalizePackageName(pkg)
        if (normalized.isEmpty() || matchesAnyPackage(normalized, alwaysBlockedPackages)) {
            return ScreenPackageDecision.ALWAYS_BLOCKED
        }
        val userBlocked = policy.blockedPackages.map(::normalizePackageName).filter { it.isNotEmpty() }.toSet()
        if (normalized in userBlocked) {
            return ScreenPackageDecision.BLOCKED_BY_USER
        }
        val userAllowed = policy.allowedPackages.map(::normalizePackageName).filter { it.isNotEmpty() }.toSet()
        if (normalized in userAllowed) {
            return ScreenPackageDecision.ALLOWED_BY_USER
        }
        if (isDefaultSensitivePackage(normalized)) {
            return ScreenPackageDecision.BLOCKED_BY_DEFAULT
        }
        return ScreenPackageDecision.ALLOWED_BY_DEFAULT
    }

    fun isBlockedPackage(
        pkg: String,
        policy: ScreenAppPolicy = ScreenAppPolicy.EMPTY,
    ): Boolean = when (evaluatePackage(pkg, policy)) {
        ScreenPackageDecision.ALWAYS_BLOCKED,
        ScreenPackageDecision.BLOCKED_BY_USER,
        ScreenPackageDecision.BLOCKED_BY_DEFAULT,
        -> true
        ScreenPackageDecision.ALLOWED_BY_USER,
        ScreenPackageDecision.ALLOWED_BY_DEFAULT,
        -> false
    }

    fun isValidPackageName(pkg: String): Boolean {
        val normalized = normalizePackageName(pkg)
        return PACKAGE_NAME_REGEX.matches(normalized)
    }

    private val PACKAGE_NAME_REGEX = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$")

    private fun matchesAnyPackage(normalized: String, packages: Collection<String>): Boolean =
        packages.any { target -> normalized == target || normalized.startsWith("$target.") }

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

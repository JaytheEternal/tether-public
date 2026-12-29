package com.jaytheeternal.tether

/**
 * What may leave the phone. Four tiers:
 * - Secret: authenticators, password managers and Tether itself. Never shared, can't be turned on in the app;
 *   change this file to change that.
 * - Bank: banks, payments, money transfer, crypto, investing and pay-later. Off unless "Bank and payment alerts"
 *   is turned on in the app, and then each app is still off until the user picks it. Spending alerts are useful
 *   to Claude; sign-in codes in them are hidden like everywhere else.
 * - Off until the user turns them on: texts, chat apps, mail, calls, and Claude itself. They carry other
 *   people's words (family and friends), so they wait for the user's say-so per app.
 * - Everything else: on, and can be turned off per app.
 * Whatever passes still has sign-in codes and long card-like numbers hidden before it is sent.
 */
object Filters {
    enum class Tier { SECRET, BANK, OFF, ON }

    private val SECRET_PACKAGES = setOf(
        "com.google.android.apps.authenticator2", "com.azure.authenticator", "com.authy.authy", "com.duosecurity.duomobile",
        "com.okta.android.auth", "com.onepassword.android", "com.x8bit.bitwarden", "com.lastpass.lpandroid",
        "com.dashlane", "com.callpod.android_apps.keeper", "com.agilebits.onepassword", "com.yubico.yubioath",
        "proton.android.pass", "org.fedorahosted.freeotp", "com.beemdevelopment.aegis",
    )
    private val SECRET_WORDS = listOf(
        "authenticator", "2fa", "otp", "password", "1password", "bitwarden", "lastpass", "dashlane", "keepass", "passkey",
    )
    private val BANK_PACKAGES = setOf(
        "com.venmo", "com.squareup.cash", "com.paypal.android.p2pmobile", "com.zellepay.zelle",
        "com.google.android.apps.walletnfcrel", "com.samsung.android.spay", "com.google.android.apps.nbu.paisa.user",
        "com.coinbase.android", "com.robinhood.android", "com.chime.android", "com.sofi.mobile", "com.affirm.central",
        "com.klarna.android", "com.afterpaymobile",
    )
    private val BANK_WORDS = listOf(
        "bank", "creditunion", "credit union", "alliant", "venmo", "paypal", "cashapp", "cash app", "zelle", "wallet",
        "coinbase", "robinhood", "crypto", "fidelity", "schwab", "vanguard", "capitalone", "capital one", "chase", "wellsfargo",
        "wells fargo", "bankofamerica", "amex", "americanexpress", "synchrony", "klarna", "affirm", "afterpay", "discover card",
    )

    private val OFF_PACKAGES = setOf(
        "com.google.android.apps.messaging", "com.android.mms", "com.samsung.android.messaging", "com.motorola.messaging",
        "com.whatsapp", "com.whatsapp.w4b", "com.facebook.orca", "com.instagram.android", "com.discord",
        "org.telegram.messenger", "org.thoughtcrime.securesms", "com.snapchat.android", "com.twitter.android",
        "com.google.android.gm", "com.microsoft.office.outlook", "com.yahoo.mobile.client.android.mail",
        "com.google.android.dialer", "com.android.dialer", "com.android.server.telecom", "com.motorola.dialer",
        "com.anthropic.claude", "com.google.android.apps.googlevoice",
    )
    private val OFF_WORDS = listOf("messag", "sms", "mms", "mail", "chat", "dialer", "telecom", "messenger")

    fun tier(pkg: String, label: String): Tier {
        val hay = "$pkg ${label.lowercase()}".lowercase()
        if (pkg == BuildConfig.APPLICATION_ID || pkg in SECRET_PACKAGES || SECRET_WORDS.any { hay.contains(it) }) return Tier.SECRET
        if (pkg in BANK_PACKAGES || BANK_WORDS.any { hay.contains(it) }) return Tier.BANK
        return if (defaultOn(pkg, label)) Tier.ON else Tier.OFF
    }

    /** Never shared, can't be switched on in the app: password managers and authenticators. */
    fun isSecret(pkg: String, label: String): Boolean = tier(pkg, label) == Tier.SECRET

    /** Shared only with "Bank and payment alerts" on and the app picked. */
    fun isBank(pkg: String, label: String): Boolean = tier(pkg, label) == Tier.BANK

    /** Shared unless the user turned it off; texts and chat apps start off. */
    fun defaultOn(pkg: String, label: String): Boolean {
        if (pkg in OFF_PACKAGES) return false
        val hay = "$pkg ${label.lowercase()}".lowercase()
        return OFF_WORDS.none { hay.contains(it) }
    }

    private val CODE_HINT = Regex(
        "(code|otp|passcode|pass code|verif|one[- ]?time|2fa|two[- ]factor|pin\\b|sign[- ]?in|log[- ]?in|security|confirm|authori[sz])",
        RegexOption.IGNORE_CASE,
    )
    private val CODE = Regex(
        "\\b\\d{3,4}[- ]\\d{3,4}\\b|\\b\\d{4,10}\\b|\\b(?=[A-Za-z0-9]*\\d)(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{6,10}\\b"
    )
    private val LONG_NUMBER = Regex("\\b(?:\\d[ -]?){12,19}\\b")
    private val LINK_SECRET = Regex("(https?://\\S*?[?&](?:token|code|key|sig|auth)[^\\s]*)", RegexOption.IGNORE_CASE)

    /** Hides sign-in codes, card-like numbers and links that carry a secret. Runs on the phone, before sending. */
    fun redact(text: String): String {
        var out = LONG_NUMBER.replace(text, "[number hidden]")
        out = LINK_SECRET.replace(out, "[link hidden]")
        if (CODE_HINT.containsMatchIn(out)) out = CODE.replace(out, "[code hidden]")
        return out
    }
}

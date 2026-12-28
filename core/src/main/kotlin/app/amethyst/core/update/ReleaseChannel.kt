package app.amethyst.core.update

import java.security.MessageDigest

/**
 * Which build this is, told by the key it is signed with. Only builds signed with the fork's
 * GitHub release key look for updates - on GitHub, where they came from. Every other build
 * (signed with another key, the original sayEmber's included, or a debug build) gets its updates
 * from wherever it was installed and never asks anyone. Nor does a GitHub-signed build that an
 * app store put on the phone ([installedBy]): F-Droid ships that very APK, and its client brings
 * the updates.
 */
enum class ReleaseChannel {
    GITHUB,
    OTHER,
    ;

    val checksForUpdates: Boolean get() = this == GITHUB

    companion object {
        /**
         * SHA-256 of the fork's release key's certificate (the amber-rode key), lowercase hex - not
         * the original sayEmber's. A rotation of that signing key must update this constant (and
         * the README), or the new builds stop checking for updates.
         */
        const val GITHUB_SIGNER_SHA256 = "ffaa2fdf706764cf0cf6469dd3653bfe9ac976ea0aa718f1456fd34a1279cab2"

        /**
         * [signers]: the SHA-256 of each certificate the installed APK is signed with now, hex in
         * either case, colons allowed. Exactly the GitHub key is the GitHub channel; anything
         * else - another key, a second signer beside it, none at all - is not.
         */
        fun of(signers: List<String>): ReleaseChannel =
            if (signers.size == 1 && normalize(signers.single()) == GITHUB_SIGNER_SHA256) GITHUB else OTHER

        /**
         * App stores that install the GitHub-signed APK and update it themselves. Asking GitHub
         * as well would be a second update check nobody asked for - what F-Droid calls tracking.
         */
        val UPDATING_STORES = setOf(
            "org.fdroid.fdroid",
            "org.fdroid.basic",
            "com.machiav3lli.fdroid",
            "com.looker.droidify",
            "nya.kitsunyan.foxydroid",
            "in.sunilpaulmathew.izzyondroid",
            "dev.imranr.obtainium",
            "dev.imranr.obtainium.fdroid",
            "app.accrescent.client",
            "com.aurora.store",
            "com.android.vending",
        )

        /**
         * [channel] for an install made by [installer] (the installing package, null for adb or
         * unknown); [saysStore]: Android was told the install came from a store. A store's
         * install is the store's to update; a file opened from the browser or a file manager
         * stays on its channel.
         */
        fun installedBy(channel: ReleaseChannel, installer: String?, saysStore: Boolean): ReleaseChannel =
            if (channel == GITHUB && (saysStore || installer in UPDATING_STORES)) OTHER else channel

        /** [of] from the DER-encoded certificates, as Android hands them out. */
        fun ofCertificates(certificates: List<ByteArray>): ReleaseChannel = of(certificates.map(::sha256Hex))

        /** The fingerprint `apksigner verify --print-certs` prints: SHA-256 of the DER bytes. */
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun normalize(fingerprint: String): String =
            fingerprint.filterNot { it == ':' || it.isWhitespace() }.lowercase()
    }
}

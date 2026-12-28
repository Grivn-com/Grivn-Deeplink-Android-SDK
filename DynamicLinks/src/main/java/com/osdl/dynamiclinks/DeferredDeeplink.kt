package com.osdl.dynamiclinks

import android.app.LocaleManager
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.webkit.WebSettings
import com.android.installreferrer.api.InstallReferrerClient
import java.util.Locale

/**
 * Deferred deeplink data class.
 *
 * When a user is redirected to the app store via a deeplink and then opens
 * the installed app, the original link data can be retrieved.
 */
data class DeferredDeeplinkData(
    /** Whether a deferred deeplink was found. */
    val found: Boolean,
    /** Original link data returned from the backend. */
    val linkData: Map<String, Any>?
) {
    /** Returns the original deeplink ID. */
    val deeplinkId: String?
        get() = linkData?.get("deeplink_id") as? String

    /** Returns the project ID. */
    val projectId: String?
        get() = linkData?.get("project_id") as? String

    /** Returns the original URL. */
    val originalUrl: String?
        get() = linkData?.get("original_url") as? String

    /** Returns the UTM source. */
    val utmSource: String?
        get() = linkData?.get("utm_source") as? String

    /** Returns the UTM medium. */
    val utmMedium: String?
        get() = linkData?.get("utm_medium") as? String

    /** Returns the UTM campaign. */
    val utmCampaign: String?
        get() = linkData?.get("utm_campaign") as? String

    /** Returns the referer. */
    val referer: String?
        get() = linkData?.get("referer") as? String

    /** Returns custom data by key. */
    fun getCustomData(key: String): Any? = linkData?.get(key)
}

/** What reading Play's install referrer gave. */
internal sealed interface ReferrerRead {
    /** Play handed over the referrer. */
    data class Read(val referrer: String) : ReferrerRead

    /** Play's referrer service isn't reachable right now: read it again at a later launch (GRIVN-392). */
    object NotNow : ReferrerRead

    /** This device can't give the referrer (Play Store too old, or the call isn't allowed). */
    object Unavailable : ReferrerRead

    companion object {
        /** What a referrer client whose setup finished with [responseCode], other than OK, gave. */
        fun afterSetupFailed(responseCode: Int): ReferrerRead = when (responseCode) {
            InstallReferrerClient.InstallReferrerResponse.SERVICE_UNAVAILABLE,
            InstallReferrerClient.InstallReferrerResponse.SERVICE_DISCONNECTED -> NotNow
            else -> Unavailable
        }
    }
}

/**
 * How the SDK looks for the link that led to the install (GRIVN-257).
 *
 * Every Grivn redirect to Google Play puts its click in the install referrer,
 * so for an app Play installed the referrer is the whole answer: it names the
 * install's own click, or the install didn't come from a link. Matching on the
 * network could then only find someone else's click, so it is used only for
 * an install with no referrer to go by.
 */
internal sealed interface DeferredLookup {
    /** Play's referrer names a Grivn click: ask for that click's link. */
    data class ByReferrer(val referrer: String) : DeferredLookup

    /** Play installed the app, but not from a Grivn link: there is no link to find. */
    object NotFromALink : DeferredLookup

    /** No referrer to go by (Play didn't install the app, or this device can't give its referrer): match on the network. */
    object ByFingerprint : DeferredLookup

    /** Play installed the app, but its referrer service isn't reachable yet: ask nothing now, read it at a later launch. */
    object TryLater : DeferredLookup

    companion object {
        /**
         * @param installedByPlay whether Google Play installed the app.
         * @param referrer what reading Play's install referrer gave; ignored when Play didn't install the app.
         */
        fun of(installedByPlay: Boolean, referrer: ReferrerRead): DeferredLookup = when {
            !installedByPlay -> ByFingerprint
            referrer is ReferrerRead.NotNow -> TryLater
            referrer !is ReferrerRead.Read -> ByFingerprint
            namesAGrivnClick(referrer.referrer) -> ByReferrer(referrer.referrer)
            else -> NotFromALink
        }

        /** A Grivn redirect's referrer carries the link's `deeplink_id` (next to the click's token). */
        private fun namesAGrivnClick(referrer: String): Boolean = referrer.split("&").any {
            it.substringBefore("=") == "deeplink_id" && it.substringAfter("=", "").isNotBlank()
        }
    }
}

/**
 * What the deferred lookup sends about the device and its install.
 *
 * Fingerprint matching is performed on the server (based on IP + User-Agent);
 * the SDK neither generates nor sends a fingerprint ID.
 */
internal object DeviceFingerprint {

    private const val PLAY_STORE_PACKAGE = "com.android.vending"

    /**
     * Whether Google Play installed this app. Only then does Play's install
     * referrer describe the install: a build from Android Studio or
     * `adb install`, or one from another store, gets Play's "organic"
     * referrer or none.
     */
    fun installedByPlay(context: Context): Boolean {
        val installer = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getInstallerPackageName(context.packageName)
            }
        } catch (e: Exception) {
            null
        }
        return installer == PLAY_STORE_PACKAGE
    }

    /**
     * Returns the default User-Agent string.
     */
    fun getDefaultUserAgent(context: Context): String {
        return try {
            WebSettings.getDefaultUserAgent(context)
        } catch (e: Exception) {
            "Android/${Build.VERSION.RELEASE} (${Build.MANUFACTURER}; ${Build.MODEL})"
        }
    }

    /**
     * The phone's first language, as [languageCode] writes it.
     *
     * The server compares it with the first language of the `Accept-Language`
     * the browser sent with the click. `Locale.getDefault()` is no match for
     * that: it is the language the app runs in, English on a phone set to
     * Spanish then English when the app doesn't come in Spanish (GRIVN-496).
     * A language picked for this app, in Settings or by the app itself,
     * doesn't count either.
     */
    fun deviceLanguage(context: Context): String {
        val phoneLocales = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java).systemLocales
        } else {
            Resources.getSystem().configuration.locales
        }
        return languageCode(phoneLocales.get(0))
    }

    /**
     * The language without its region or script ("es", "zh"), or "unknown".
     * Browsers send today's codes; `Locale.language` can still be an old one
     * ("in" for Indonesian, "iw" for Hebrew).
     */
    fun languageCode(locale: Locale?): String =
        locale?.toLanguageTag()?.substringBefore('-') ?: "unknown"
}

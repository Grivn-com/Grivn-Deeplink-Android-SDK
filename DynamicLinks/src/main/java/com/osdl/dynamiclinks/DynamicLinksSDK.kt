package com.osdl.dynamiclinks

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.RemoteException
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import com.osdl.dynamiclinks.network.ApiService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Main entry point for the DynamicLinks SDK.
 *
 * Usage examples:
 * ```kotlin
 * // Initialize (only handling links)
 * DynamicLinksSDK.init(
 *     baseUrl = "https://api.grivn.com",
 *     secretKey = "grivn_pk_your_key"
 * )
 *
 * // Initialize (also creating links, requires projectId)
 * DynamicLinksSDK.init(
 *     baseUrl = "https://api.grivn.com",
 *     secretKey = "grivn_pk_your_key",
 *     projectId = "your_project_id"
 * )
 *
 * // Optional configuration
 * DynamicLinksSDK.configure(allowedHosts = listOf("acme.wayp.link"))
 *
 * // Handle a dynamic link
 * val dynamicLink = DynamicLinksSDK.handleDynamicLink(intent)
 *
 * // Shorten a link (requires projectId)
 * val response = DynamicLinksSDK.shorten(dynamicLinkComponents)
 * ```
 */
public object DynamicLinksSDK {

    /**
     * Returns the SDK version.
     * This value should be passed as a header to your backend, it's purpose is to enable schema breaking changes
     */
    public val sdkVersion: String
        get() = BuildConfig.SDK_VERSION

    private val isInitialized = AtomicBoolean(false)
    private var allowedHosts: List<String> = emptyList()

    /**
     * Whether analytics data collection is enabled (deferred deeplink & event tracking).
     * When disabled, regular deep link handling (App Links) continues to work normally.
     */
    @JvmStatic
    public var analyticsEnabled: Boolean = true
    
    // SDK configuration
    private var baseUrl: String = ""
    private var secretKey: String = ""
    private var projectId: String? = null
    
    private lateinit var apiService: ApiService

    // Event tracker
    private var eventTracker: EventTracker? = null

    // Which links this install has opened (null without a Context)
    private var openedLinks: OpenedLinkStore? = null

    // Coroutine scope used for automatic checks
    private val sdkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Deferred deeplink callback
    private var deferredDeeplinkCallback: ((DeferredDeeplinkData) -> Unit)? = null

    // Application context (used for automatic checks)
    private var appContext: Context? = null

    // When the deferred lookup asks the backend; made on first use (needs a Context)
    @Volatile
    private var deferredGateMade: DeferredLookupGate? = null
    private val deferredGateLock = Any()

    // ============ Initialization ============

    /**
     * Initializes the SDK (simple version, without automatic deferred deeplink check).
     *
     * @param baseUrl Backend API base URL (e.g. "https://api.grivn.com").
     * @param secretKey Your publishable key (`grivn_pk_…`), sent as the X-API-Key header.
     *   It ships inside the app, so never pass a secret key (`grivn_sk_…`); the SDK
     *   endpoints reject those.
     * @param projectId Optional project ID (used when creating links).
     */
    @JvmStatic
    @JvmOverloads
    public fun init(
        baseUrl: String,
        secretKey: String,
        projectId: String? = null
    ) {
        initInternal(baseUrl, secretKey, projectId, null, null)
    }
    
    /**
     * Initializes the SDK and automatically checks for deferred deeplinks.
     *
     * At every launch until the backend has answered, the SDK automatically
     * checks whether there is a deferred deeplink and returns the result via
     * the callback (see `checkDeferredDeeplink()`). You do not need to call
     * `checkDeferredDeeplink()` manually.
     *
     * Usage example:
     * ```kotlin
     * // Call from Application.onCreate
     * DynamicLinksSDK.init(
     *     context = this,
     *     baseUrl = "https://api.grivn.com",
     *     secretKey = "grivn_pk_your_key",
     *     projectId = "your_project_id"
     * ) { result ->
     *     if (result.found) {
     *         // Handle deferred deeplink
     *         Log.d("DeferredDeeplink", "Found: ${result.originalUrl}")
     *     }
     * }
     * ```
     *
     * @param context Application context (used for automatic deferred deeplink check).
     * @param baseUrl Backend API base URL.
     * @param secretKey Your publishable key (`grivn_pk_…`), never a secret key.
     * @param projectId Optional project ID.
     * @param onDeferredDeeplink Optional deferred deeplink callback; if null,
     *   the SDK will silently report the install.
     */
    @JvmStatic
    @JvmOverloads
    public fun init(
        context: Context,
        baseUrl: String,
        secretKey: String,
        projectId: String? = null,
        onDeferredDeeplink: ((DeferredDeeplinkData) -> Unit)? = null
    ) {
        initInternal(baseUrl, secretKey, projectId, context.applicationContext, onDeferredDeeplink)
    }
    
    private fun initInternal(
        baseUrl: String,
        secretKey: String,
        projectId: String?,
        context: Context?,
        callback: ((DeferredDeeplinkData) -> Unit)?
    ) {
        require(baseUrl.isNotBlank()) { "baseUrl cannot be blank" }
        require(secretKey.isNotBlank()) { "secretKey cannot be blank" }
        
        this.baseUrl = baseUrl.trimEnd('/')
        this.secretKey = secretKey
        this.projectId = projectId
        this.appContext = context
        this.deferredDeeplinkCallback = callback

        apiService = ApiService(
            baseUrl = this.baseUrl,
            secretKey = this.secretKey,
            timeout = 30
        )

        isInitialized.set(true)

        // Created whenever there is a Context, tracker or not, so that entries written
        // by versions before 1.5.1 (which held full links) are converted either way.
        openedLinks = context?.let {
            OpenedLinkStore(it.getSharedPreferences(OpenedLinkStore.PREFS_NAME, Context.MODE_PRIVATE))
        }
        openedLinks?.let { store -> sdkScope.launch { store.convertLegacyEntries() } }

        // Initialize event tracker if analytics is enabled and projectId is available
        if (analyticsEnabled && projectId != null && context != null) {
            val deviceId = android.provider.Settings.Secure.getString(
                context.contentResolver, android.provider.Settings.Secure.ANDROID_ID
            ) ?: "unknown"
            val osVersion = Build.VERSION.RELEASE
            val appVersion = try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
            } catch (_: Exception) { "" }

            eventTracker = EventTracker(
                apiService = apiService,
                projectId = projectId,
                deviceId = deviceId,
                deviceType = "android",
                osVersion = osVersion,
                appVersion = appVersion,
                sdkVersion = sdkVersion
            )
            eventTracker?.start()
        } else if (analyticsEnabled && projectId != null && context == null) {
            // Common foot-gun: the context-less init() overload silently leaves
            // event tracking off because EventTracker needs a Context. Warn loudly
            // so analytics doesn't appear "broken" with no signal — use
            // init(context, baseUrl, secretKey, projectId, ...) to enable it.
            SDKLogger.warn(
                "Analytics is NOT active: init() was called without a Context. " +
                "Event tracking and automatic deferred-deeplink check are disabled. " +
                "Use init(context, baseUrl, secretKey, projectId, ...) to enable analytics."
            )
        }

        SDKLogger.info("SDK initialized — baseUrl=${this.baseUrl}, projectId=${projectId ?: "(none)"}, analyticsEnabled=$analyticsEnabled, analyticsActive=${eventTracker != null}")

        // Automatically check deferred deeplink
        context?.let { ctx ->
            sdkScope.launch {
                try {
                    val result = checkDeferredDeeplink(ctx, forceCheck = false)
                    callback?.invoke(result)
                } catch (e: Exception) {
                    SDKLogger.warn("Auto deferred-deeplink check failed", e)
                }
            }
        }
    }
    
    /**
     * Sets the project ID (can be called after `init()`).
     *
     * @param projectId Project ID used when creating links.
     */
    @JvmStatic
    public fun setProjectId(projectId: String): DynamicLinksSDK {
        this.projectId = projectId
        return this
    }

    /**
     * Returns whether the SDK has been initialized.
     */
    @JvmStatic
    public fun isInitialized(): Boolean = isInitialized.get()

    /**
     * Enable or disable analytics data collection.
     * When disabled, `checkDeferredDeeplink` returns not-found without asking the backend.
     * Regular deep link handling (App Links) is not affected.
     *
     * @param enabled true to enable (default), false to disable
     */
    @JvmStatic
    public fun setAnalyticsEnabled(enabled: Boolean): DynamicLinksSDK {
        analyticsEnabled = enabled
        return this
    }

    /**
     * Enables or disables debug mode.
     *
     * When enabled, the SDK outputs DEBUG-level logs with the `GrivnSDK` tag
     * (initialization, network requests, deferred deeplink checks, etc.).
     * When disabled, logging is completely silent (NONE).
     *
     * @param enabled true to enable DEBUG level, false for NONE.
     */
    @JvmStatic
    public fun setDebugMode(enabled: Boolean): DynamicLinksSDK {
        SDKLogger.logLevel = if (enabled) LogLevel.DEBUG else LogLevel.NONE
        return this
    }

    /**
     * Sets the log level.
     *
     * Available levels: DEBUG, INFO, WARN, ERROR, NONE (default is NONE,
     * completely silent).
     *
     * @param level Log level.
     */
    @JvmStatic
    public fun setLogLevel(level: LogLevel): DynamicLinksSDK {
        SDKLogger.logLevel = level
        return this
    }

    /**
     * Registers a custom log handler.
     *
     * Implement [DynamicLinksLogHandler] to forward SDK logs to Timber,
     * Crashlytics, or any other logging system.
     *
     * @param handler Custom log handler.
     */
    @JvmStatic
    public fun setLogger(handler: DynamicLinksLogHandler): DynamicLinksSDK {
        SDKLogger.handler = handler
        return this
    }

    /**
     * Does nothing: certificates are always checked.
     *
     * To reach a development server with a self-signed certificate, trust that
     * certificate for debug builds in your app's network security config
     * (`debug-overrides`); see "Development Setup" in the README.
     */
    @Deprecated("Does nothing since 1.5.0. Trust a development certificate with debug-overrides in your app's network security config instead.")
    @JvmStatic
    public fun setTrustAllCerts(enabled: Boolean): DynamicLinksSDK {
        if (enabled) {
            SDKLogger.warn("setTrustAllCerts(true) does nothing since 1.5.0: use debug-overrides in the app's network security config")
        }
        return this
    }

    /**
     * Configures the DynamicLinks SDK by providing a list of allowed hosts. eg. (acme.wayp.link, acme-preview.wayp.link, preview.acme.wayp.link)
     *
     * @param allowedHosts The list of domains that the SDK will support.
     */
    @Synchronized
    @JvmStatic
    public fun configure(allowedHosts: List<String>) {
        DynamicLinksSDK.allowedHosts = allowedHosts
    }
    
    private fun ensureInitialized() {
        if (!isInitialized.get()) {
            throw DynamicLinksSDKError.NotInitialized
        }
    }

    // ============ Dynamic link handling ============

    /**
     * Handles the Dynamic Link passed within the intent and returns a DynamicLink object.
     *
     * @param intent The Intent containing the Dynamic Link URI.
     * @return The DynamicLink object extracted from the URI in the intent.
     * @throws DynamicLinksSDKError.InvalidDynamicLink if the intent data is null or invalid.
     */
    @Throws(DynamicLinksSDKError::class)
    public suspend fun handleDynamicLink(intent: Intent): DynamicLink {
        val uri = intent.data ?: throw DynamicLinksSDKError.InvalidDynamicLink
        return handleDynamicLink(uri)
    }

    /**
     * Handles the Dynamic Link passed in the form of a URI and returns a DynamicLink object.
     *
     * @param incomingUrl The URI representing the Dynamic Link.
     * @return The DynamicLink object.
     * @throws DynamicLinksSDKError.InvalidDynamicLink if the URL is not valid.
     * @throws DynamicLinksSDKError.NotInitialized if the SDK is not initialized.
     */
    @Throws(DynamicLinksSDKError::class)
    public suspend fun handleDynamicLink(incomingUrl: Uri): DynamicLink {
        ensureInitialized()

        SDKLogger.debug("handleDynamicLink — url=$incomingUrl")

        if (!isValidDynamicLink(incomingUrl)) {
            // WF-2 #4: the usual cause is an empty allowedHosts list (configure()
            // never called), which silently rejects every link. Make it actionable.
            if (allowedHosts.isEmpty()) {
                SDKLogger.warn("Link rejected (host ${incomingUrl.host}): allowedHosts is empty — call DynamicLinksSDK.configure(allowedHosts) with your project's short-link domain(s).")
            } else {
                SDKLogger.warn("Invalid dynamic link: host ${incomingUrl.host} is not in allowedHosts $allowedHosts")
            }
            throw DynamicLinksSDKError.InvalidDynamicLink
        }

        return withContext(Dispatchers.IO) {
            val response = apiService.exchangeShortLink(incomingUrl)

            when {
                response.isSuccess -> {
                    val exchangeResponse = response.getOrNull()!!
                    SDKLogger.info("exchangeShortLink succeeded")
                    SDKLogger.debug("exchangeShortLink — longLink=${exchangeResponse.longLink}")

                    // Check minimum app version
                    val requiredVersion = exchangeResponse.amv?.toIntOrNull()
                    if (requiredVersion != null) {
                        val ctx = appContext
                        if (ctx != null) {
                            val currentVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
                            } else {
                                @Suppress("DEPRECATION")
                                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode.toLong()
                            }
                            if (currentVersionCode < requiredVersion) {
                                SDKLogger.warn("App versionCode $currentVersionCode < required $requiredVersion")
                                throw DynamicLinksSDKError.AppUpdateRequired(
                                    currentVersionCode = currentVersionCode,
                                    requiredVersionCode = requiredVersion,
                                    packageName = exchangeResponse.apn
                                )
                            }
                        }
                    }

                    if (analyticsEnabled) {
                        reportOpen(incomingUrl.toString(), eventTracker, openedLinks)
                    }

                    DynamicLink(exchangeResponse.longLink)
                }
                else -> {
                    val ex = response.exceptionOrNull() ?: DynamicLinksSDKError.InvalidDynamicLink
                    SDKLogger.error("exchangeShortLink failed", ex)
                    throw ex
                }
            }
        }
    }

    /**
     * Reports an open of [link] as `deeplink_first_open` or `deeplink_reopen`.
     * Without an event tracker nothing is recorded: the record only serves that event.
     */
    internal fun reportOpen(link: String, tracker: EventTracker?, store: OpenedLinkStore?) {
        if (tracker == null || store == null) return
        val event = if (store.markOpened(link)) "deeplink_first_open" else "deeplink_reopen"
        tracker.trackEvent(event, mapOf("url" to link))
    }

    // ============ Shortening links ============

    /**
     * Shortens a Dynamic Link and returns the response containing the shortened URL.
     *
     * @param dynamicLink The DynamicLinkComponents that will be used to build the URI.
     * @param projectId Optional project ID. If not set via init() or setProjectId(), it must be passed here.
     * @return A DynamicLinkShortenResponse containing the shortened link.
     * @throws DynamicLinksSDKError.NotInitialized if the SDK is not initialized.
     * @throws DynamicLinksSDKError.ProjectIdNotSet if projectId is not configured.
     * @throws DynamicLinksSDKError.InvalidDynamicLink if the link is invalid.
     */
    @Throws(DynamicLinksSDKError::class)
    @JvmOverloads
    public suspend fun shorten(
        dynamicLink: DynamicLinkComponents,
        projectId: String? = null
    ): DynamicLinkShortenResponse {
        ensureInitialized()
        
        val effectiveProjectId = projectId ?: this.projectId
            ?: throw DynamicLinksSDKError.ProjectIdNotSet
        
        return withContext(Dispatchers.IO) {
            val response = apiService.shortenUrl(effectiveProjectId, dynamicLink)
            
            when {
                response.isSuccess -> {
                    response.getOrNull()!!
                }
                else -> {
                    throw response.exceptionOrNull() ?: DynamicLinksSDKError.InvalidDynamicLink
                }
            }
        }
    }

    // ============ Link validation ============

    /**
     * Checks if the given intent contains a valid Dynamic Link.
     *
     * @param intent The Intent that may contain a Dynamic Link.
     * @return True if the intent data is a valid Dynamic Link, false otherwise.
     */
    @JvmStatic
    public fun isValidDynamicLink(intent: Intent): Boolean {
        val uri = intent.data ?: return false
        return isValidDynamicLink(uri)
    }

    /**
     * Checks if the given URI represents a valid Dynamic Link.
     *
     * @param url The URI representing the Dynamic Link.
     * @return True if the URL's host matches one of the allowed hosts and the path matches the expected format, false otherwise.
     */
    @JvmStatic
    public fun isValidDynamicLink(url: Uri): Boolean {
        val host = url.host ?: return false
        val pathMatches = Regex("/[^/]+").containsMatchIn(url.path ?: "")
        return allowedHosts.contains(host) && pathMatches
    }

    // ============ Deferred deeplink ============

    /**
     * Checks for and retrieves a deferred deeplink (post-install deeplink).
     *
     * When a user goes to the app store via a deeplink and installs the app,
     * this returns the original link data. `init(context, ...)` already calls
     * it at launch.
     *
     * It asks the backend until the backend has answered once. A call that
     * couldn't reach it (no network, a timeout, a server error) returns
     * `found = false`, and the next call (usually the next launch) asks
     * again, for up to 48 hours after the first try. After the answer, and
     * while another call is asking, calls return `found = false`, so `found`
     * is true at most once per install. An app that was removed and installed
     * again, or moved to a new phone, asks again, also when Android restored
     * its data from a backup; updating the app doesn't make it ask again.
     *
     * Usage example:
     * ```kotlin
     * // Call from Activity.onCreate or Application.onCreate
     * lifecycleScope.launch {
     *     val result = DynamicLinksSDK.checkDeferredDeeplink(context)
     *     if (result.found) {
     *         // Handle deferred deeplink
     *         val deeplinkId = result.deeplinkId
     *         val utmSource = result.utmSource
     *         // Navigate to the target screen...
     *     }
     * }
     * ```
     *
     * @param context Android context.
     * @param forceCheck Whether to ask even after the backend has answered (for testing).
     * @return DeferredDeeplinkData containing whether a deferred deeplink was found and its data.
     * @throws DynamicLinksSDKError.NotInitialized if the SDK has not been initialized.
     */
    @JvmStatic
    @JvmOverloads
    public suspend fun checkDeferredDeeplink(
        context: Context,
        forceCheck: Boolean = false
    ): DeferredDeeplinkData {
        ensureInitialized()

        // Analytics opt-out: skip deferred deeplink check
        if (!analyticsEnabled) {
            return DeferredDeeplinkData(found = false, linkData = null)
        }

        return withContext(Dispatchers.IO) {
            deferredGate(context).run(forceCheck) {
                SDKLogger.info("Checking deferred deeplink (forceCheck=$forceCheck)")
                lookUpDeferred(context)
            }
        }
    }

    /** The gate for this install's deferred lookup; one per process. */
    private fun deferredGate(context: Context): DeferredLookupGate =
        deferredGateMade ?: synchronized(deferredGateLock) {
            val app = context.applicationContext ?: context
            deferredGateMade ?: DeferredLookupGate(
                app.getSharedPreferences(DeferredLookupGate.PREFS_NAME, Context.MODE_PRIVATE),
                InstallTimes.of(app)
            ).also { deferredGateMade = it }
        }

    /**
     * Asks the backend for the link that led to this install, and returns
     * its answer; null when there was no answer (see [deferredAnswer]).
     */
    private suspend fun lookUpDeferred(context: Context): DeferredDeeplinkData? {
        val answer = try {
            val userAgent = DeviceFingerprint.getDefaultUserAgent(context)

            // An app Play installed is matched by its install referrer
            // alone; matching on the network is only for an install with
            // no referrer to go by (GRIVN-257, see DeferredLookup).
            val byPlay = DeviceFingerprint.installedByPlay(context)
            val lookup = DeferredLookup.of(byPlay, if (byPlay) readInstallReferrer(context) else ReferrerRead.Unavailable)
            SDKLogger.debug("Deferred lookup: ${lookup::class.simpleName}")
            when (lookup) {
                is DeferredLookup.ByReferrer -> askByReferrer(lookup.referrer, userAgent)
                DeferredLookup.NotFromALink -> NOT_FOUND to null
                DeferredLookup.ByFingerprint -> askByFingerprint(context, userAgent)
                DeferredLookup.TryLater -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SDKLogger.error("checkDeferredDeeplink exception", e)
            null
        }
        val (result, tier) = answer ?: run {
            SDKLogger.info("Deferred lookup got no answer; the next call asks again")
            return null
        }
        if (result.found) {
            SDKLogger.info("Deferred deeplink found (tier=$tier)")
            trackEvent("deferred_deeplink_match", mapOf("match_tier" to (tier ?: "unknown")))
            // The backend has recorded the install on the click it matched (GRIVN-258).
            trackEvent("app_install")
        } else {
            SDKLogger.info("No deferred deeplink found")
        }
        return result
    }

    private val NOT_FOUND = DeferredDeeplinkData(found = false, linkData = null)

    /** Asks for the link of the click Play's install referrer names, and the match tier; null without an answer. */
    private fun askByReferrer(referrer: String, userAgent: String): Pair<DeferredDeeplinkData, String?>? {
        val response = apiService.getDeferredByReferrer(referrerString = referrer, userAgent = userAgent)
        response.exceptionOrNull()?.let { SDKLogger.warn("Install Referrer request failed", it) }
        val data = response.deferredAnswer() ?: return null
        return DeferredDeeplinkData(found = data.found, linkData = data.linkData) to "referrer"
    }

    /**
     * Asks for a link clicked on this device's network, and the match tier;
     * null without an answer. Only for an install with no referrer to go by
     * (DeferredLookup.ByFingerprint), and the request says so: the backend
     * matches an Android install only then.
     */
    private fun askByFingerprint(context: Context, userAgent: String): Pair<DeferredDeeplinkData, String?>? {
        val metrics = context.resources.displayMetrics
        val response = apiService.getDeferredDeeplink(
            userAgent = userAgent,
            screenResolution = "${metrics.widthPixels}x${metrics.heightPixels}",
            timezone = TimeZone.getDefault().id,
            language = Locale.getDefault().language,
            installReferrerUnavailable = true
        )
        response.exceptionOrNull()?.let { SDKLogger.warn("Deferred deeplink request failed", it) }
        val data = response.deferredAnswer() ?: return null
        return DeferredDeeplinkData(found = data.found, linkData = data.linkData) to data.matchTier
    }

    /** Reads the Google Play Install Referrer. */
    private suspend fun readInstallReferrer(context: Context): ReferrerRead {
        return try {
            suspendCancellableCoroutine { continuation ->
                val client = InstallReferrerClient.newBuilder(context).build()
                client.startConnection(object : InstallReferrerStateListener {
                    override fun onInstallReferrerSetupFinished(responseCode: Int) {
                        SDKLogger.debug("Install Referrer setup finished — responseCode=$responseCode")
                        when (responseCode) {
                            InstallReferrerClient.InstallReferrerResponse.OK -> {
                                try {
                                    val referrer: String? = client.installReferrer.installReferrer
                                    client.endConnection()
                                    val read = referrer?.let { ReferrerRead.Read(it) } ?: ReferrerRead.Unavailable
                                    if (continuation.isActive) continuation.resume(read)
                                } catch (e: RemoteException) {
                                    SDKLogger.warn("Install Referrer RemoteException", e)
                                    client.endConnection()
                                    if (continuation.isActive) continuation.resume(ReferrerRead.NotNow)
                                }
                            }
                            else -> {
                                SDKLogger.debug("Install Referrer unavailable (code=$responseCode)")
                                client.endConnection()
                                if (continuation.isActive) continuation.resume(ReferrerRead.afterSetupFailed(responseCode))
                            }
                        }
                    }

                    override fun onInstallReferrerServiceDisconnected() {
                        SDKLogger.debug("Install Referrer service disconnected")
                        if (continuation.isActive) continuation.resume(ReferrerRead.NotNow)
                    }
                })

                continuation.invokeOnCancellation {
                    try { client.endConnection() } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            SDKLogger.warn("readInstallReferrer exception", e)
            ReferrerRead.Unavailable
        }
    }
    
    /**
     * Does nothing. When `checkDeferredDeeplink` finds the link, the backend
     * records the install on the click it matched, so there is nothing left
     * to confirm (GRIVN-258).
     *
     * @param context Android context (unused).
     */
    @Deprecated("Installs are recorded when checkDeferredDeeplink finds the link; this does nothing.")
    @JvmStatic
    @Suppress("UNUSED_PARAMETER")
    public suspend fun confirmInstall(context: Context) {
    }

    /**
     * Forgets the deferred lookup's state, so the next check asks the backend
     * as a first launch does (for testing).
     *
     * @param context Android context.
     */
    @JvmStatic
    public fun resetDeferredDeeplinkState(context: Context) {
        deferredGate(context).reset()
    }

    // ============ Event Tracking ============

    /**
     * Track a custom event.
     *
     * Events are batched locally and flushed to the server every 30 seconds
     * or when 20 events accumulate.
     *
     * @param name Event name (e.g. "purchase", "sign_up")
     * @param params Optional event parameters
     */
    @JvmStatic
    @JvmOverloads
    public fun trackEvent(name: String, params: Map<String, Any>? = null) {
        if (!analyticsEnabled) return
        eventTracker?.trackEvent(name, params)
            ?: SDKLogger.warn("EventTracker not initialized — call init() with context and projectId first")
    }

    /**
     * Set the user ID for event attribution.
     *
     * @param userId User identifier (e.g. your app's user ID)
     */
    @JvmStatic
    public fun setUserId(userId: String) {
        eventTracker?.setUserId(userId)
            ?: SDKLogger.warn("EventTracker not initialized — call init() with context and projectId first")
    }

    /**
     * Flush pending events to the server immediately.
     */
    @JvmStatic
    public fun flushEvents() {
        sdkScope.launch {
            eventTracker?.flush()
        }
    }

}

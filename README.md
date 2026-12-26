# DynamicLinks-Android

Android SDK for handling Dynamic Links with Grivn backend.

## Installation

The SDK is distributed via [JitPack](https://jitpack.io) — public, no
credentials required. Add the JitPack repository, then the dependency:

```kotlin
// settings.gradle.kts (or root build.gradle.kts) — repositories block
dependencyResolutionManagement {
    repositories {
        maven { url = uri("https://jitpack.io") }
    }
}
```

```kotlin
// module build.gradle.kts
dependencies {
    implementation("com.github.Grivn-com:Grivn-Deeplink-Android-SDK:1.5.2")
}
```

The SDK declares `android.permission.INTERNET` itself; it merges into your app
via manifest merging, so you don't need to add it manually for the SDK to work.

## Quick Start

### 1. Initialize the SDK

Call `DynamicLinksSDK.init()` in your Application class or before using any SDK features:

```kotlin
import com.osdl.dynamiclinks.DynamicLinksSDK

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        
        // Initialize SDK.
        // Pass `this` (the Application Context) — it is REQUIRED for event
        // tracking / analytics and the automatic deferred-deeplink check. The
        // context-less init(baseUrl, secretKey, projectId) overload exists for
        // link-only use, but it silently leaves analytics OFF.
        DynamicLinksSDK.init(
            context = this,                        // REQUIRED to enable analytics
            baseUrl = "https://api.grivn.com",    // Backend API URL
            secretKey = "grivn_pk_your_key",       // Publishable key (see below)
            projectId = "your_project_id"          // Project ID for creating links
        )
        
        // Configure allowed hosts for link validation. These MUST match your
        // project's short-link domains (Grivn dashboard) or every incoming link
        // is rejected as invalid.
        DynamicLinksSDK.configure(
            allowedHosts = listOf("YOUR_PROJECT_ID.grivn.com")
        )
    }
}
```

**Which key:** pass a **publishable** key (starts with `grivn_pk_`; Grivn dashboard → Settings → API Keys → Publishable). It ships inside your APK, so treat it as public: it can only resolve and create links and report installs and events. Never put a **secret** key (`grivn_sk_`) in an app: anyone can extract it, and the SDK endpoints reject it. The parameter is still named `secretKey` for compatibility.

### 2. Handle Dynamic Links

> **Required for inbound links to reach your app:** declare an App Links
> `<intent-filter android:autoVerify="true">` for your short-link host in your
> Activity's `AndroidManifest.xml` (scheme `https`, host
> `YOUR_PROJECT_ID.grivn.com`). Without it Android never delivers the link to
> the SDK and `handleDynamicLink` is never reached. The backend auto-serves
> `/.well-known/assetlinks.json` for verification. Full setup with copy-paste
> examples: **Developer Tools → SDK Docs** in your Grivn dashboard.

Handle incoming dynamic links in your Activity:

```kotlin
import com.osdl.dynamiclinks.DynamicLinksSDK

class MainActivity : AppCompatActivity() {
    
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        lifecycleScope.launch {
            try {
                val dynamicLink = DynamicLinksSDK.handleDynamicLink(intent)
                
                // Get the deep link URL
                val deepLink = dynamicLink.url
                
                // Get UTM parameters
                val utmSource = dynamicLink.utmParameters["utm_source"]
                
                // Get minimum app version
                val minVersion = dynamicLink.minimumAppVersion
                
                // Navigate based on the deep link
                handleDeepLink(deepLink)
                
            } catch (e: DynamicLinksSDKError) {
                // Handle error
                Log.e("DynamicLinks", "Error handling link", e)
            }
        }
    }
    
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let {
            lifecycleScope.launch {
                val dynamicLink = DynamicLinksSDK.handleDynamicLink(it)
                handleDeepLink(dynamicLink.url)
            }
        }
    }
}
```

### 3. Handle Deferred Deep Links

When someone taps your link before the app is installed, the SDK can hand you
that link when the app first opens. When Google Play installed the
app, the SDK reads the Play Install Referrer, which names the exact tap that
led to the install, on any network; an install from Play that no tap led to
gets `found == false`. Only a build installed another way (Android Studio,
`adb install`, another store), or a device that can't give its Play
referrer, is matched on network and device signals, so when testing that way,
tap the link on the device's own network first. Pass
`onDeferredDeeplink` to `init`: the SDK checks at launch and calls you back
**on a background thread** at every launch (`found` is true at most once
per install), so switch to the main thread before touching UI.

The check asks Grivn until Grivn has answered once. If a launch can't reach
Grivn (no network, a timeout, a server error) or Play's referrer service isn't
ready, that launch gets `found == false` and the next launch asks again, for up
to 48 hours after the first try; links are matched for 48 hours after the tap.
`originalUrl` is the Grivn link the person tapped, not your destination:
resolve it with `handleDynamicLink`, as you do for an App Link.

```kotlin
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

DynamicLinksSDK.init(
    context = this,
    baseUrl = "https://api.grivn.com",
    secretKey = "grivn_pk_your_key",
    projectId = "your_project_id",
    onDeferredDeeplink = { result ->
        // Background thread, at every launch; found is true at most once per install.
        val tapped = result.originalUrl
        if (result.found && tapped != null) {
            // originalUrl is the Grivn link the person tapped, not your destination.
            // Resolve it the same way as an App Link to get the deep link URL.
            CoroutineScope(Dispatchers.IO).launch {
                val destination = runCatching { DynamicLinksSDK.handleDynamicLink(Uri.parse(tapped)).url }.getOrNull()
                Log.d("DynamicLinks", "Deferred deep link: $destination, utm_source: ${result.utmSource}")
                // Keep destination, then route to it from your first Activity.
            }
        }
    }
)
```

`init(context, ...)` always runs this check at launch, with or without a
callback, so the callback is how you receive the result. Calling
`checkDeferredDeeplink(context)` yourself returns `found == false` once Grivn
has answered, and while the check started by `init` is still running. To
repeat the lookup while testing, force it:

```kotlin
// Testing only: repeat the lookup on a later launch
lifecycleScope.launch {
    val result = DynamicLinksSDK.checkDeferredDeeplink(applicationContext, forceCheck = true)
}
```

The context-less `init(baseUrl, secretKey, projectId)` skips this check
entirely, and so does `DynamicLinksSDK.setAnalyticsEnabled(false)`.

### 4. Create (Shorten) Dynamic Links

Create a short dynamic link from components:

> **Fallback URLs**: leave `fallbackURL` unset unless you want users without
> the app to see a web page. Unset, they go to Google Play (or the App Store on
> iOS) and the app gets this link when it first opens (deferred deep link). Users
> sent to a web page get no deferred deep link.

```kotlin
import com.osdl.dynamiclinks.*

lifecycleScope.launch {
    try {
        // Note: the short link is built and hosted server-side. domainUriPrefix
        // is unused by shorten() (the returned response.shortLink uses your
        // project's configured domain) — it's kept only for source compatibility.
        val components = DynamicLinkComponents(
            link = Uri.parse("https://myapp.com/product/123"),
            domainUriPrefix = "https://YOUR_PROJECT_ID.grivn.com",
            androidParameters = AndroidParameters(
                packageName = "com.myapp.android",
                minimumVersion = 10
            ),
            iOSParameters = IosParameters(
                appStoreID = "123456789"
            ),
            analyticsParameters = AnalyticsParameters(
                source = "email",
                medium = "newsletter",
                campaign = "summer_sale"
            ),
            socialMetaTagParameters = SocialMetaTagParameters(
                title = "Check out this product!",
                descriptionText = "Amazing product on sale",
                imageURL = "https://myapp.com/product/123/image.jpg"
            )
        )
        
        val response = DynamicLinksSDK.shorten(components)
        
        // Get the short link
        val shortLink = response.shortLink
        Log.d("DynamicLinks", "Short link: $shortLink")
        
    } catch (e: DynamicLinksSDKError) {
        Log.e("DynamicLinks", "Error creating link", e)
    }
}
```

## What the SDK Keeps on the Device

In your app's SharedPreferences, which only your app can read:

- `grivn_deferred_deeplink`: whether the deferred deep link check has been
  answered, when it was first tried, and when the app was installed.
- `grivn_events`: with analytics on, a SHA-256 of each link opened (never the
  link itself), to tell a first open from a reopen.

Android backs these files up with your app's data unless you turn backups off,
and you don't need to exclude them. When someone removes your app and installs
it again, or moves to a new phone, the SDK sees that another install wrote the
first file and checks for a deferred deep link once, as a new install does.
Updating your app doesn't start another check.

## API Reference

### DynamicLinksSDK

| Method | Description |
|--------|-------------|
| `init(context, baseUrl, secretKey, projectId, onDeferredDeeplink)` | Initialize the SDK; runs the deferred deep link check at launch (until Grivn has answered) and enables analytics |
| `init(baseUrl, secretKey, projectId)` | Link handling only: no analytics, no deferred check |
| `checkDeferredDeeplink(context, forceCheck)` | Repeat the deferred lookup (testing); `init(context, ...)` already checks at launch |
| `configure(allowedHosts)` | Set allowed hosts for link validation |
| `setTrustAllCerts(enabled)` | Deprecated: does nothing since 1.5.0 (see [Development Setup](#development-setup)) |
| `handleDynamicLink(intent/uri)` | Parse a dynamic link and return `DynamicLink` |
| `shorten(components)` | Create a short link from `DynamicLinkComponents` |
| `isValidDynamicLink(intent/uri)` | Check if a link is a valid dynamic link |

### DynamicLinkComponents

Parameters for creating a dynamic link:

| Parameter | Type | Description |
|-----------|------|-------------|
| `link` | `Uri` | Target deep link URL |
| `domainUriPrefix` | `String` | Short link domain prefix |
| `androidParameters` | `AndroidParameters?` | Android-specific settings |
| `iOSParameters` | `IosParameters` | iOS-specific settings |
| `analyticsParameters` | `AnalyticsParameters?` | UTM tracking parameters |
| `socialMetaTagParameters` | `SocialMetaTagParameters?` | Social sharing preview |
| `iTunesConnectParameters` | `ItunesConnectAnalyticsParameters?` | iTunes affiliate tracking |
| `otherPlatformParameters` | `OtherPlatformParameters?` | Desktop fallback URL |
| `options` | `DynamicLinkOptionsParameters?` | Path mode: `SHORT` (deduped) / `UNGUESSABLE` (unique, default). Omit for backend default. |

### DynamicLink

Parsed dynamic link result:

| Property | Type | Description |
|----------|------|-------------|
| `url` | `Uri` | The deep link URL |
| `utmParameters` | `Map<String, String>` | UTM tracking parameters |
| `minimumAppVersion` | `Int?` | Minimum required app version |

### Error Handling

```kotlin
try {
    val link = DynamicLinksSDK.handleDynamicLink(intent)
} catch (e: DynamicLinksSDKError) {
    when (e) {
        is DynamicLinksSDKError.NotInitialized -> {
            // SDK not initialized, call init() first
        }
        is DynamicLinksSDKError.InvalidDynamicLink -> {
            // Link is not a valid dynamic link
        }
        is DynamicLinksSDKError.ProjectIdNotSet -> {
            // Project ID missing: set it via init(), setProjectId(), or shorten(projectId)
        }
        is DynamicLinksSDKError.NetworkError -> {
            // Network request failed
        }
        is DynamicLinksSDKError.ServerError -> {
            // Server returned an error (check e.code)
        }
        is DynamicLinksSDKError.ParseError -> {
            // Failed to parse server response
        }
        is DynamicLinksSDKError.AppUpdateRequired -> {
            // App version below the link's minimum (amv): prompt the user to update
            // (see e.currentVersionCode / e.requiredVersionCode / e.packageName)
        }
    }
}
```

## Development Setup

The SDK always checks the server's certificate. To reach a development server
with a self-signed certificate, trust that certificate in your app's
[network security config](https://developer.android.com/privacy-and-security/security-config).
`debug-overrides` applies to debuggable builds only; Android ignores it in a
release build.

Put the certificate in `res/raw/dev_server.pem`, then:

```xml
<!-- res/xml/network_security_config.xml -->
<network-security-config>
    <debug-overrides>
        <trust-anchors>
            <certificates src="@raw/dev_server" />
        </trust-anchors>
    </debug-overrides>
</network-security-config>
```

```xml
<!-- AndroidManifest.xml -->
<application
    android:networkSecurityConfig="@xml/network_security_config"
    ...>
```

The certificate must name the host in your `baseUrl` as a subject alternative
name; for an address such as `10.0.2.2` (your computer, seen from the
emulator), that is an IP entry.

## License

MIT License - see [LICENSE](LICENSE) for details.

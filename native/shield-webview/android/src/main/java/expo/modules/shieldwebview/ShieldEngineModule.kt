package expo.modules.shieldwebview

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.io.File

/** Whether the app keeps the status and navigation bars hidden (a swipe from the edge shows them briefly). */
object SystemBars {
  @Volatile var hidden = false

  fun apply(window: android.view.Window) {
    val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
    controller.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    if (hidden) controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
    else controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
  }
}

class ShieldEngineModule : Module() {
  private val context: Context
    get() = requireNotNull(appContext.reactContext) { "React context unavailable" }.applicationContext

  override fun definition() = ModuleDefinition {
    Name("ShieldEngine")

    Events("onEngineChanged", "onSleepTimerFired")

    Constant("privateTabsIsolated") { ShieldWebView.privateTabsIsolated }

    // Stillweb Plus profiles need WebView's multi-profile support.
    Constant("profilesSupported") { ShieldWebView.privateTabsIsolated }

    OnCreate {
      ShieldEngine.onEngineChanged = { status -> sendEvent("onEngineChanged", status) }
      SleepTimer.onFired = { sendEvent("onSleepTimerFired", emptyMap<String, Any>()) }
      ShieldEngine.initialize(context)
    }

    OnDestroy {
      ShieldEngine.onEngineChanged = null
      SleepTimer.onFired = null
    }

    OnActivityEntersForeground {
      MediaPlaybackController.onAppForeground()
      // The system shows its bars again after the app was away.
      // This hook can run on the JavaScript thread; the window may only be touched on the main one.
      appContext.currentActivity?.let { activity -> activity.runOnUiThread { SystemBars.apply(activity.window) } }
    }

    AsyncFunction("getStatus") { ShieldEngine.status() }

    /** `directory` holds a downloaded bundle: manifest.json plus the files it lists. */
    AsyncFunction("applyFilterUpdate") { directory: String, promise: Promise ->
      val dir = File(directory.removePrefix("file://"))
      ShieldEngine.applyUpdate(dir) { result ->
        result.fold({ promise.resolve(it) }, { promise.reject("E_FILTER_UPDATE", it.message, it) })
      }
    }

    AsyncFunction("setEnabledLists") { ids: List<String>?, promise: Promise ->
      ShieldEngine.setEnabledLists(ids) { result ->
        result.fold({ promise.resolve(it) }, { promise.reject("E_FILTER_LISTS", it.message, it) })
      }
    }

    Function("setDisabledSites") { hosts: List<String> -> ShieldEngine.setDisabledSites(hosts) }

    // Per-site desktop website / JavaScript off / hidden elements.
    Function("setSiteFixes") { fixes: Map<String, Any?> -> ShieldEngine.setSiteFixes(fixes) }

    Function("setOptions") { options: Map<String, Any?> -> ShieldEngine.setOptions(options) }

    // Listen Mode: pause all media after this many seconds (null cancels).
    Function("setSleepTimer") { seconds: Double? -> SleepTimer.set(seconds) }

    Function("resetStats") { ShieldEngine.resetStats() }

    AsyncFunction("clearBrowsingData") { promise: Promise ->
      CookieManager.getInstance().removeAllCookies {
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword()
        // The HTTP cache is shared by all WebViews; any instance can clear it.
        WebView(context).apply { clearCache(true) }.destroy()
        clearPrivateProfile()
        clearProfiles()
        promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)

    /** Deletes a Stillweb Plus profile's cookies and site data (call once its tabs are closed). */
    AsyncFunction("deleteProfileData") { id: String ->
      if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return@AsyncFunction
      val store = ProfileStore.getInstance()
      val name = ShieldWebView.profileNameFor(id)
      try {
        store.deleteProfile(name)
      } catch (e: IllegalStateException) {
        store.getProfile(name)?.let { profile ->
          profile.cookieManager.removeAllCookies(null)
          profile.webStorage.deleteAllData()
        }
      }
    }.runOnQueue(Queues.MAIN)

    /** Call once no private tab is open any more. */
    AsyncFunction("clearPrivateData") {
      clearPrivateProfile()
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("startDownload") { options: Map<String, Any?> ->
      val url = options["url"] as? String ?: throw IllegalArgumentException("url is required")
      val contentDisposition = options["contentDisposition"] as? String
      val mimeType = options["mimeType"] as? String
      val incognito = options["incognito"] as? Boolean ?: false
      val profileId = options["profileId"] as? String
      val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)

      val request = DownloadManager.Request(Uri.parse(url)).apply {
        mimeType?.takeIf { it.isNotEmpty() }?.let { setMimeType(it) }
        (options["userAgent"] as? String)?.takeIf { it.isNotEmpty() }?.let { addRequestHeader("User-Agent", it) }
        cookiesFor(url, incognito, profileId)?.let { addRequestHeader("Cookie", it) }
        setTitle(fileName)
        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
      }
      val id = downloadManager().enqueue(request)
      mapOf("id" to id.toDouble(), "fileName" to fileName)
    }.runOnQueue(Queues.MAIN) // WebView profiles are only available on the main thread

    AsyncFunction("getDownloads") { ids: List<Double> ->
      if (ids.isEmpty()) return@AsyncFunction emptyList<Map<String, Any?>>()
      val query = DownloadManager.Query().setFilterById(*ids.map { it.toLong() }.toLongArray())
      val out = mutableListOf<Map<String, Any?>>()
      downloadManager().query(query)?.use { c ->
        while (c.moveToNext()) {
          val status = when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
            DownloadManager.STATUS_SUCCESSFUL -> "done"
            DownloadManager.STATUS_FAILED -> "failed"
            DownloadManager.STATUS_PAUSED -> "paused"
            DownloadManager.STATUS_PENDING -> "pending"
            else -> "running"
          }
          out += mapOf(
            "id" to c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)).toDouble(),
            "status" to status,
            "bytes" to c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)).toDouble(),
            "total" to c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)).toDouble()
          )
        }
      }
      out
    }

    AsyncFunction("openDownload") { id: Double ->
      val dm = downloadManager()
      val uri = dm.getUriForDownloadedFile(id.toLong()) ?: return@AsyncFunction false
      val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, dm.getMimeTypeForDownloadedFile(id.toLong()))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
      try {
        context.startActivity(intent)
        true
      } catch (e: ActivityNotFoundException) {
        false
      }
    }

    /** iOS keeps its privacy blur off during the app's own unlock prompt; Android has no blur. */
    Function("setAuthenticating") { _: Boolean -> }

    /** Keeps private tabs out of screenshots and the recent-apps preview. */
    AsyncFunction("setSecureWindow") { secure: Boolean ->
      appContext.currentActivity?.window?.let { window ->
        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
      }
      Unit
    }.runOnQueue(Queues.MAIN)

    /**
     * The system's navigation buttons, drawn over the app's own bottom bar: without the grey
     * band Android puts behind them, and dark or light after what the app draws there.
     */
    AsyncFunction("setNavigationBar") { darkButtons: Boolean ->
      appContext.currentActivity?.window?.let { window ->
        // Only where the buttons can be made dark: on older systems they are always white,
        // and the band behind them is what keeps them visible on a light bar.
        if (android.os.Build.VERSION.SDK_INT >= 29) {
          window.isNavigationBarContrastEnforced = false
          androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = darkButtons
        }
      }
      Unit
    }.runOnQueue(Queues.MAIN)

    /** Full screen: hides the status and navigation bars; a swipe from the edge shows them for a moment. */
    AsyncFunction("setSystemBarsHidden") { hidden: Boolean ->
      SystemBars.hidden = hidden
      appContext.currentActivity?.window?.let { SystemBars.apply(it) }
      Unit
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("openExternal") { url: String ->
      val intent = if (url.startsWith("intent:")) {
        Intent.parseUri(url, Intent.URI_INTENT_SCHEME).apply {
          // Never let a page target our own components or grant URI permissions.
          component = null
          selector = null
          flags = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION).inv()
          addCategory(Intent.CATEGORY_BROWSABLE)
        }
      } else {
        Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
      }
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      try {
        context.startActivity(intent)
        true
      } catch (e: ActivityNotFoundException) {
        false
      }
    }
  }

  private fun downloadManager() = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

  private fun cookiesFor(url: String, incognito: Boolean, profileId: String?): String? {
    val manager = when {
      !ShieldWebView.privateTabsIsolated -> CookieManager.getInstance()
      incognito -> ProfileStore.getInstance().getProfile(ShieldWebView.PRIVATE_PROFILE)?.cookieManager
      profileId != null -> ProfileStore.getInstance().getProfile(ShieldWebView.profileNameFor(profileId))?.cookieManager
      else -> CookieManager.getInstance()
    }
    return manager?.getCookie(url)
  }

  /** Clear browsing data covers every profile's cookies and site data. */
  private fun clearProfiles() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
    val store = ProfileStore.getInstance()
    store.allProfileNames.filter { it.startsWith("profile-") }.forEach { name ->
      store.getProfile(name)?.let { profile ->
        profile.cookieManager.removeAllCookies(null)
        profile.webStorage.deleteAllData()
      }
    }
  }

  private fun clearPrivateProfile() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
    val store = ProfileStore.getInstance()
    try {
      store.deleteProfile(ShieldWebView.PRIVATE_PROFILE)
    } catch (e: IllegalStateException) {
      // Still in use by a WebView that hasn't been destroyed yet: wipe its data instead.
      store.getProfile(ShieldWebView.PRIVATE_PROFILE)?.let { profile ->
        profile.cookieManager.removeAllCookies(null)
        profile.webStorage.deleteAllData()
      }
    }
  }
}

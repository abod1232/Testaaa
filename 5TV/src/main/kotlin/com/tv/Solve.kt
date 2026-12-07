package com.tv

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

data class FiveTVResolverResult(val finalUrl: String, val cookies: String?)

object FiveTVCookieSolver {
    private const val TAG = "5TV_Cookie_Solver"

    suspend fun solve(context: Context, initialUrl: String, userAgent: String): FiveTVResolverResult? {
        return suspendCoroutine { continuation ->
            Log.d(TAG, "🕵️ بدء صيد الكوكيز لـ 5TV: $initialUrl")

            Handler(Looper.getMainLooper()).post {
                val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                val oldCookie = cookieManager.getCookie(initialUrl) ?: ""

                val webView = WebView(context)

                // إعدادات النافذة لإبقاء الـ WebView يعمل في الخلفية دون أي ظهور
                val params = WindowManager.LayoutParams(
                    1, 1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = -1000
                    y = -1000
                }

                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    this.userAgentString = userAgent
                    useWideViewPort = true
                    loadWithOverviewMode = true
                }

                cookieManager.setAcceptThirdPartyCookies(webView, true)

                var isSolved = false
                val pollingHandler = Handler(Looper.getMainLooper())

                fun finishSuccess(finalUrl: String, reason: String) {
                    if (!isSolved) {
                        isSolved = true
                        Log.i(TAG, "إغلاق WebView | السبب: $reason | الرابط: $finalUrl")

                        cookieManager.flush()
                        val finalCookies = cookieManager.getCookie(finalUrl)

                        try {
                            pollingHandler.removeCallbacksAndMessages(null)
                            windowManager?.removeView(webView)
                            webView.destroy()
                        } catch (_: Exception) {}

                        continuation.resume(FiveTVResolverResult(finalUrl, finalCookies))
                    }
                }

                // مهلة زمنية 30 ثانية
                pollingHandler.postDelayed({
                    finishSuccess(webView.url ?: initialUrl, "Timeout - 30s")
                }, 30000)

                fun checkCookiesLoop() {
                    if (isSolved) return

                    val currentLiveUrl = webView.url ?: initialUrl
                    val currentCookies = cookieManager.getCookie(currentLiveUrl)

                    if (!currentCookies.isNullOrEmpty()) {
                        val hasSplashCheck = currentCookies.contains("wssplashchk")
                        val hasCloudflare = currentCookies.contains("cf_clearance")
                        val isChanged = currentCookies != oldCookie

                        if (hasSplashCheck || hasCloudflare || (isChanged && !currentCookies.contains("about:blank"))) {
                            pollingHandler.postDelayed({
                                finishSuccess(currentLiveUrl, "تم التقاط الكوكيز بنجاح")
                            }, 1000)
                            return
                        }
                    }

                    pollingHandler.postDelayed({ checkCookiesLoop() }, 1000)
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        checkCookiesLoop()
                    }
                }

                try {
                    windowManager?.addView(webView, params)
                } catch (_: Exception) {
                    // إذا تعذر الإضافة عبر WindowManager يستمر بالتحميل بدون إضافة للفيو
                }

                webView.loadUrl(initialUrl)
            }
        }
    }
}

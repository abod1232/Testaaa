package com.tv

import android.R
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

data class FiveTVResolverResult(val finalUrl: String, val cookies: String?)

object FiveTVCookieSolver {
    private const val TAG = "5TV_Cookie_Solver"

    suspend fun solve(activity: Activity?, initialUrl: String, userAgent: String): FiveTVResolverResult? {
        return suspendCoroutine { continuation ->
            Log.d(TAG, "🕵️ بدء صيد الكوكيز لـ 5TV في الخلفية: $initialUrl")

            if (activity == null || activity.isFinishing) {
                Log.e(TAG, "Activity غير متاح.")
                continuation.resume(null)
                return@suspendCoroutine
            }

            Handler(Looper.getMainLooper()).post {
                val rootView = activity.findViewById<ViewGroup>(R.id.content) ?: run {
                    continuation.resume(null)
                    return@post
                }

                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                val oldCookie = cookieManager.getCookie(initialUrl) ?: ""

                val webView = WebView(activity)
                webView.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                // إخفاء WebView تماماً في الخلفية
                webView.alpha = 0.01f
                webView.translationX = 10000f
                webView.translationY = 10000f
                webView.isFocusable = false
                webView.isFocusableInTouchMode = false
                webView.isClickable = false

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
                        Log.i(TAG, "إغلاق WebView المخفي | السبب: $reason | الرابط: $finalUrl")

                        cookieManager.flush()
                        val finalCookies = cookieManager.getCookie(finalUrl)
                        if (!finalCookies.isNullOrEmpty()) {
                            Log.w(TAG, "🍪 تم صيد كوكيز 5TV بنجاح: $finalCookies")
                        } else {
                            Log.e(TAG, "⚠️ انتهت العملية ولم يتم العثور على أي كوكيز!")
                        }

                        try {
                            pollingHandler.removeCallbacksAndMessages(null)
                            rootView.removeView(webView)
                            webView.destroy()
                        } catch (e: Exception) {}
                        
                        continuation.resume(FiveTVResolverResult(finalUrl, finalCookies))
                    }
                }

                // مهلة زمنية 30 ثانية كحد أقصى
                pollingHandler.postDelayed({
                    finishSuccess(webView.url ?: initialUrl, "Timeout - 30s")
                }, 30000)

                // دالة مراقبة الكوكيز بشكل مستمر لحين ظهور كوكيز التحقق الخاصة بـ 5TV
                fun checkCookiesLoop() {
                    if (isSolved) return

                    val currentLiveUrl = webView.url ?: initialUrl
                    val currentCookies = cookieManager.getCookie(currentLiveUrl)

                    if (!currentCookies.isNullOrEmpty()) {
                        // التحقق من وجود مؤشرات نجاح التحقق (مثل wssplashchk أو cf_clearance أو اختلاف الكوكي القديم)
                        val hasSplashCheck = currentCookies.contains("wssplashchk")
                        val hasCloudflare = currentCookies.contains("cf_clearance")
                        val isChanged = currentCookies != oldCookie

                        if (hasSplashCheck || hasCloudflare || (isChanged && !currentCookies.contains("about:blank"))) {
                            // الانتظار ثانية إضافية للتأكد من استقرار الجلسة ثم الإنهاء
                            pollingHandler.postDelayed({
                                finishSuccess(currentLiveUrl, "تم التقاط الكوكيز المطلوبة بنجاح")
                            }, 1000)
                            return
                        }
                    }

                    pollingHandler.postDelayed({ checkCookiesLoop() }, 1000)
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        // بدء مراقبة الكوكيز فور تحميل الصفحة
                        checkCookiesLoop()
                    }
                }

                rootView.addView(webView)
                webView.loadUrl(initialUrl)
            }
        }
    }
}

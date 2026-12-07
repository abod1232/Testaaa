package com.tv

import android.R
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

data class SolverResult(val finalUrl: String, val cookies: String?)

object FiveTVSolver {
    private const val TAG = "5TV_Solver_UI"

    suspend fun solve(activity: Activity?, initialUrl: String, userAgent: String): SolverResult? {
        return suspendCoroutine { continuation ->
            Log.d(TAG, "🕵️ بدء حل حماية 5TV (مع الواجهة): $initialUrl")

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

                // الحاوية الرئيسية لكامل الواجهة
                val containerLayout = LinearLayout(activity).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#121212"))
                    elevation = 100f
                }

                // شريط التحكم العلوي
                val topBar = LinearLayout(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(16, 16, 16, 16)
                    setBackgroundColor(Color.parseColor("#1E1E1E"))
                    gravity = Gravity.CENTER_VERTICAL
                }

                val titleText = TextView(activity).apply {
                    text = "5TV التحقق من الحماية..."
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }

                val logBtn = Button(activity).apply {
                    text = "عرض الـ Log"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#374151"))
                }

                val cancelBtn = Button(activity).apply {
                    text = "إلغاء"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#991B1B"))
                }

                topBar.addView(titleText)
                topBar.addView(logBtn)
                topBar.addView(cancelBtn)

                // منطقة الـ WebView (ظاهرة بالكامل)
                val webView = WebView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    )
                }

                // منطقة عرض السجلات (Logs)
                val logScrollView = ScrollView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        350
                    )
                    setBackgroundColor(Color.parseColor("#0A0A0A"))
                    visibility = View.GONE
                }

                val logTextView = TextView(activity).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(16, 16, 16, 16)
                    setTextColor(Color.parseColor("#10B981"))
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                }
                logScrollView.addView(logTextView)

                containerLayout.addView(topBar)
                containerLayout.addView(webView)
                containerLayout.addView(logScrollView)

                // دالة إضافة سجلات في الـ UI والـ Logcat
                fun appendLog(msg: String) {
                    val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                    val formatted = "[$time] $msg\n"
                    Log.d(TAG, msg)
                    logTextView.append(formatted)
                    logScrollView.post { logScrollView.fullScroll(ScrollView.FOCUS_DOWN) }
                }

                appendLog("بدء تشغيل أداة التحقق...")

                // زر إظهار/إخفاء السجلات
                logBtn.setOnClickListener {
                    if (logScrollView.visibility == View.VISIBLE) {
                        logScrollView.visibility = View.GONE
                        logBtn.text = "عرض الـ Log"
                    } else {
                        logScrollView.visibility = View.VISIBLE
                        logBtn.text = "إخفاء الـ Log"
                    }
                }

                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                val oldCookie = cookieManager.getCookie(initialUrl) ?: ""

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

                fun finishProcess(finalUrl: String, finalCookies: String?, reason: String) {
                    if (!isSolved) {
                        isSolved = true
                        appendLog("إغلاق الواجهة | السبب: $reason")

                        try {
                            pollingHandler.removeCallbacksAndMessages(null)
                            rootView.removeView(containerLayout)
                            webView.destroy()
                        } catch (_: Exception) {}

                        continuation.resume(SolverResult(finalUrl, finalCookies))
                    }
                }

                // زر الإلغاء
                cancelBtn.setOnClickListener {
                    appendLog("تم النقر على زر الإلغاء من قبل المستخدم.")
                    finishProcess(webView.url ?: initialUrl, null, "User Cancelled")
                }

                // مهلة زمنية 45 ثانية
                pollingHandler.postDelayed({
                    cookieManager.flush()
                    val c = cookieManager.getCookie(webView.url ?: initialUrl)
                    finishProcess(webView.url ?: initialUrl, c, "Timeout - 45s")
                }, 45000)

                fun checkBypassSuccess() {
                    if (isSolved) return

                    val currentLiveUrl = webView.url ?: initialUrl
                    val currentCookies = cookieManager.getCookie(currentLiveUrl)

                    if (!currentCookies.isNullOrEmpty()) {
                        val hasSplash = currentCookies.contains("wssplashchk")
                        val hasCf = currentCookies.contains("cf_clearance")
                        val isChanged = currentCookies != oldCookie

                        if (hasSplash || hasCf || (isChanged && !currentCookies.contains("about:blank"))) {
                            appendLog("تم العثور على الكوكيز المطلوبة!")
                            appendLog("الكوكيز: $currentCookies")
                            titleText.text = "تم التحقق بنجاح!"
                            titleText.setTextColor(Color.parseColor("#10B981"))

                            pollingHandler.postDelayed({
                                cookieManager.flush()
                                finishProcess(currentLiveUrl, currentCookies, "Success Cookies Captured")
                            }, 1200)
                            return
                        }
                    }

                    pollingHandler.postDelayed({ checkBypassSuccess() }, 1000)
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        appendLog("انتهى تحميل الصفحة: $url")
                        checkBypassSuccess()
                    }

                    override fun onLoadResource(view: WebView?, url: String?) {
                        super.onLoadResource(view, url)
                        if (url != null && (url.contains("z0f76a1d14fd") || url.contains("admin-ajax.php") || url.contains("wsidchk"))) {
                            appendLog("طلب شبكة متعلق بالحماية: $url")
                        }
                    }
                }

                rootView.addView(containerLayout)
                appendLog("جاري تحميل الرابط: $initialUrl")
                webView.loadUrl(initialUrl)
            }
        }
    }
}

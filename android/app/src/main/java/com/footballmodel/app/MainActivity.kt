package com.footballmodel.app

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.widget.*
import android.widget.FrameLayout
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import org.json.JSONObject
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

class MainActivity : Activity() {
    private val dataUrl = "https://raw.githubusercontent.com/if196315-stack/Football-model-app/main/docs/data.json"
    private val uefaDataUrl = "https://raw.githubusercontent.com/if196315-stack/Football-model-app/main/docs/uefa-data.json"
    private val marketRoiUrl = "https://raw.githubusercontent.com/if196315-stack/Football-model-app/main/docs/market-roi.json"
    private val bg = Color.rgb(7, 13, 25)
    private val panel = Color.rgb(17, 29, 47)
    private val surface = Color.rgb(23, 39, 61)
    private val muted = Color.rgb(166, 158, 143)
    private val accent = Color.rgb(218, 184, 112)
    private val cyan = Color.rgb(235, 215, 174)
    private val gold = Color.rgb(244, 205, 132)
    private lateinit var root: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var headerBalanceView: TextView
    private lateinit var headerAiRoiView: TextView
    private lateinit var headerAllRoiView: TextView
    private lateinit var leagueBar: LinearLayout
    private lateinit var leagueScroll: HorizontalScrollView
    private lateinit var lineHeadingView: LinearLayout
    private lateinit var tabBar: LinearLayout
    private var currentTab = "matches"
    private val primaryTabs = listOf("matches", "desk", "history", "stats", "help")
    private lateinit var matchesContainer: LinearLayout
    private lateinit var mainScrollView: ScrollView
    private var data: JSONObject? = null
    @Volatile private var leagueMatchCountsSource: JSONObject? = null
    @Volatile private var leagueMatchCountsCache: Map<String, Int> = emptyMap()
    private val leagueCountLock = Any()
    // Reuse the fixture index across Bets-tab visits. It is prepared during feed refresh,
    // not rebuilt on the UI thread every time the user switches Open/Completed.
    private val matchLookupLock = Any()
    @Volatile private var matchLookupFeed: JSONObject? = null
    @Volatile private var matchLookupCache: ((JSONObject) -> JSONObject?)? = null
    // Reuse the archived fixture list between Bets/Open/Completed renders.
    private var kickoffDisplayMatchesFeed: JSONObject? = null
    private var kickoffDisplayMatchesCache: List<JSONObject> = emptyList()
    @Volatile private var aiCandidatesCacheKey: String? = null
    @Volatile private var aiCandidatesCache: List<Triple<JSONObject, String, JSONObject>> = emptyList()
    private val aiCandidateRefreshInProgress = AtomicBoolean(false)
    private var bets = JSONArray()
    private val betPrefs by lazy { getSharedPreferences("bet_history", MODE_PRIVATE) }
    private val aiSignalPrefs by lazy { getSharedPreferences("ai_signal_history", MODE_PRIVATE) }
    private val settingsPrefs by lazy { getSharedPreferences("bank_settings", MODE_PRIVATE) }
    private fun isLineSectionVisible(): Boolean = settingsPrefs.getBoolean("show_line_section", true)
    private fun navigationTabs(): List<String> =
        primaryTabs.filter { it != "matches" || isLineSectionVisible() }
    private val feedCache by lazy { getSharedPreferences("feed_cache_v1", MODE_PRIVATE) }
    private val loadInProgress = AtomicBoolean(false)
    @Volatile private var lastPayload: String? = null
    private data class BetMarket(val key: String, val label: String)
    private var selectedLeague = "ALL"
    private var selectedHistoryTab = "ОЖИДАЮТ"
    // Avoid inflating hundreds of historical bet cards in one UI frame.
    private var historyVisibleLimit = 30
    private var selectedTopTab = "ОЖИДАЮТ"
    private val expandedLeagues = mutableMapOf<String, Boolean>()
    // Keep first-screen view creation bounded on slower Android devices.
    private val lineVisibleMatchesByLeague = mutableMapOf<String, Int>()
    private var topVisibleSignalLimit = 8
    // Сохраняем уже построенные экраны: повторное переключение вкладок не пересоздаёт сотни View.
    private val tabViewCache = mutableMapOf<String, Pair<List<View>, List<View>>>()
    private var renderedKey: String? = null
    // Header totals are stable between bet/settings changes; avoid recalculating ROI on every tab render.
    private var headerFinancialsDirty = true
    private var cachedHeaderBankroll = 0.0
    private var cachedHeaderAiRoi: Pair<Double?, Int> = null to 0
    private var cachedHeaderAllRoi: Pair<Double?, Int> = null to 0
    // Last feed/bet snapshot already imported and settled for the history screen.
    private var historyPreparedFeed: JSONObject? = null
    private var historyPreparedBetsSnapshot: String? = null
    // Keep the user's vertical position independently for each tab/filter screen.
    private val tabScrollPositions = mutableMapOf<String, Int>()
    private val liveRefreshHandler = Handler(Looper.getMainLooper())
    private val liveRefreshTask = object : Runnable {
        override fun run() {
            if (!loadInProgress.get()) loadData()
            liveRefreshHandler.postDelayed(this, 60 * 1000L)
        }
    }


    // Narrow, idempotent corrections for the two confirmed historical paper bets.
    // Never modify stake, odds, or any other financial fields.
    private fun applyHistoricalBetCorrections() {
        var changed = false
        for (i in 0 until bets.length()) {
            val bet = bets.optJSONObject(i) ?: continue
            val date = bet.optString("date").take(10)
            val home = bet.optString("home").trim().lowercase(Locale.ROOT)
            val away = bet.optString("away").trim().lowercase(Locale.ROOT)
            val market = bet.optString("marketKey")

            val isTroyesLeHavre = date == "2026-11-20" && market == "x2" &&
                home in setOf("troyes", "estac troyes", "труа") &&
                away in setOf("le havre", "havre ac", "le havre ac", "гавр")
            val isBayernCologne = date == "2026-11-20" && market == "awayOver05" &&
                home in setOf("bayern", "bayern munich", "fc bayern münchen", "fc bayern munich", "бавария") &&
                away in setOf("cologne", "koln", "köln", "1. fc köln", "1. fc koln", "fc koln", "кёльн", "кельн")

            val targetStatus = when {
                isTroyesLeHavre -> "LOST"
                isBayernCologne -> "WON"
                else -> null
            } ?: continue
            val targetScore = if (isTroyesLeHavre) "3:1" else "1:1"
            if (bet.optString("status") != targetStatus || bet.optString("score") != targetScore ||
                bet.optString("matchStatus") != "FINISHED") {
                bet.put("status", targetStatus)
                    .put("score", targetScore)
                    .put("matchStatus", "FINISHED")
                changed = true
            }
        }
        if (changed) saveBets()
    }

    private fun scheduleAutoPaperWorker() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val periodic = PeriodicWorkRequestBuilder<AutoPaperWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniquePeriodicWork(
            "iq_match_auto_paper_periodic",
            ExistingPeriodicWorkPolicy.KEEP,
            periodic
        )
        val immediate = OneTimeWorkRequestBuilder<AutoPaperWorker>()
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            "iq_match_auto_paper_initial",
            ExistingWorkPolicy.KEEP,
            immediate
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashDiagnostics.install(applicationContext)
        // Request notification permission immediately on app launch.
        AiMatchNotifications.requestPermissionIfNeeded(this)
        currentTab = intent.getStringExtra("open_tab")?.takeUnless { it == "notifications" } ?: "matches"
        if (currentTab == "matches" && !isLineSectionVisible()) currentTab = "desk"
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.decorView.systemUiVisibility = 0
        mainScrollView = object : ScrollView(this) {
            private var gestureDownX = 0f
            private var gestureDownY = 0f
            private var swipeOriginInLeagueFilters = false
            private var horizontalSwipeCaptured = false

            // Some clickable descendants request that parents never intercept.
            // Keep that request for the league scroller only; elsewhere the outer
            // pager must retain horizontal gestures for tab navigation.
            override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
                if (swipeOriginInLeagueFilters) {
                    super.requestDisallowInterceptTouchEvent(disallowIntercept)
                } else {
                    super.requestDisallowInterceptTouchEvent(false)
                }
            }

            override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        gestureDownX = event.x
                        gestureDownY = event.y
                        horizontalSwipeCaptured = false
                        swipeOriginInLeagueFilters = false
                        if (::leagueScroll.isInitialized) {
                            val location = IntArray(2)
                            leagueScroll.getLocationOnScreen(location)
                            val x = event.rawX.toInt()
                            val y = event.rawY.toInt()
                            swipeOriginInLeagueFilters =
                                x >= location[0] && x <= location[0] + leagueScroll.width &&
                                y >= location[1] && y <= location[1] + leagueScroll.height
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.x - gestureDownX
                        val dy = event.y - gestureDownY
                        if (!swipeOriginInLeagueFilters &&
                            // Capture horizontal motion before a small vertical drift
                            // lets ScrollView claim the gesture.
                            kotlin.math.abs(dx) > dp(12) &&
                            kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.15f) {
                            horizontalSwipeCaptured = true
                            return true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!horizontalSwipeCaptured) swipeOriginInLeagueFilters = false
                    }
                }
                return horizontalSwipeCaptured || super.onInterceptTouchEvent(event)
            }

            private fun isHorizontalTabSwipe(event: MotionEvent): Boolean {
                if (swipeOriginInLeagueFilters) return false
                val dx = event.x - gestureDownX
                val dy = event.y - gestureDownY
                return kotlin.math.abs(dx) > dp(12) &&
                    kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.15f
            }

            private fun finishTabSwipe(event: MotionEvent) {
                val dx = event.x - gestureDownX
                if (kotlin.math.abs(dx) > dp(48)) {
                    selectAdjacentTab(if (dx < 0f) 1 else -1)
                }
                horizontalSwipeCaptured = false
                swipeOriginInLeagueFilters = false
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                // ScrollView can take a gesture for vertical scrolling before the
                // user's movement becomes predominantly horizontal. Continue
                // classifying the same gesture here, after interception as well.
                if (!horizontalSwipeCaptured && event.actionMasked == MotionEvent.ACTION_MOVE &&
                    isHorizontalTabSwipe(event)) {
                    horizontalSwipeCaptured = true
                }
                if (horizontalSwipeCaptured) {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_UP -> {
                            finishTabSwipe(event)
                            return true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            horizontalSwipeCaptured = false
                            swipeOriginInLeagueFilters = false
                            return true
                        }
                        else -> return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            setBackgroundColor(bg)
            isFillViewport = true
            clipToPadding = false
            setPadding(0, 0, 0, dp(18))
            overScrollMode = View.OVER_SCROLL_NEVER
            isSmoothScrollingEnabled = true
            isVerticalScrollBarEnabled = false
        }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(0), dp(16), dp(28))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.rgb(7, 14, 28), Color.rgb(10, 23, 38), Color.rgb(7, 13, 25)))
        }
        mainScrollView.addView(root)
        setContentView(mainScrollView)
        applyEdgeToEdgeInsets(root)
        UiMotion.installPressFeedback(root)

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val crest = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "IQ Match · нажмите для обновления"
            isClickable = true
            isFocusable = true
            setOnClickListener { loadData() }
        }
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            contentDescription = "Обновить базу данных"
            setOnClickListener { loadData() }
        }
        brand.addView(label("IQ MATCH", 24, true, Color.WHITE))
        brand.addView(label("SMART FOOTBALL INTELLIGENCE", 8, true, cyan))
        brand.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val brandHeight = brand.measuredHeight
        top.addView(crest, LinearLayout.LayoutParams(brandHeight, brandHeight).apply {
            rightMargin = dp(11)
            topMargin = dp(2)
        })
        top.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        val headerRight = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        headerBalanceView = label("-- ₽", 12, true, Color.WHITE).apply { gravity = Gravity.END; maxLines = 1 }
        headerRight.addView(headerBalanceView)
        val roiRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerAiRoiView = label("Top ROI —", 10, true, accent).apply { gravity = Gravity.END; maxLines = 1 }
        roiRow.addView(headerAiRoiView, LinearLayout.LayoutParams(-1, -2))
        headerRight.addView(roiRow)
        headerAllRoiView = label("All ROI —", 9, true, muted).apply { gravity = Gravity.END; maxLines = 1 }
        headerRight.addView(headerAllRoiView)
        val profileGear = ImageView(this).apply {
            setImageResource(R.drawable.ic_settings_gold)
            contentDescription = "Настройки"
            scaleType = ImageView.ScaleType.FIT_CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(3), dp(3), dp(3), dp(3))
            setOnClickListener { selectTab("help") }
        }
        headerRight.addView(profileGear, LinearLayout.LayoutParams(dp(30), dp(30)).apply {
            gravity = Gravity.END
        })
        top.addView(headerRight, LinearLayout.LayoutParams(dp(116), -2))
        root.addView(top, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })

        statusView = label("Подключаюсь к серверу…", 12, false, muted)
        statusView.setPadding(dp(12), dp(9), dp(12), dp(9))
        statusView.background = GradientDrawable().apply {
            setColor(Color.rgb(14, 31, 47))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), Color.rgb(35, 69, 84))
        }
        root.addView(statusView, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(12)
            bottomMargin = dp(8)
        })

        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(5, 5, 5, 5)
            background = rounded(Color.rgb(13, 23, 39), 17)
        }
        root.addView(tabBar, LinearLayout.LayoutParams(-1, 80).apply { topMargin = 16; bottomMargin = 14 })

        leagueBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // Create the horizontal scroller once. Reparenting leagueBar during render()
        // caused "The specified child already has a parent" and crashed the app.
        leagueScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            // Часть следующего фильтра остаётся видимой, чтобы обозначить свайп.
            clipToPadding = true
            setPadding(0, 0, 0, 0)
            addView(leagueBar)
        }
        // Match the shared terminal header used by the other refreshed sections.
        lineHeadingView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (currentTab == "matches") View.VISIBLE else View.GONE
            // Keep the same thin section divider that precedes the other screens.
            addView(View(this@MainActivity).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.TRANSPARENT, gold, cyan, Color.TRANSPARENT)
                )
            }, LinearLayout.LayoutParams(-1, dp(2)).apply {
                bottomMargin = dp(7)
            })
            addView(label("IQ MATCH · MATCH INTELLIGENCE", 9, true, gold).apply {
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.10f
                setPadding(dp(2), dp(5), dp(2), dp(2))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(label("Линия", 25, true, Color.WHITE).apply {
                setPadding(dp(2), dp(1), dp(2), dp(3))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(label("Предстоящие матчи и доступные рынки", 11, false, muted).apply {
                setPadding(dp(2), 0, dp(2), dp(8))
            }, LinearLayout.LayoutParams(-1, -2))
        }
        root.addView(lineHeadingView, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
            bottomMargin = dp(2)
        })
        val leagueScrollFrame = FrameLayout(this).apply {
            setPadding(0, 0, 0, 0)
            background = null
        }
        leagueScrollFrame.addView(leagueScroll, FrameLayout.LayoutParams(-1, -2))
        root.addView(leagueScrollFrame, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
            bottomMargin = dp(8)
        })
        matchesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(matchesContainer)
        bets = try { JSONArray(betPrefs.getString("bets", "[]")) } catch (_: Exception) { JSONArray() }
        invalidateStatsBetCache()
        applyHistoricalBetCorrections()
        scheduleAutoPaperWorker()
        // Восстанавливаем сохранённый снимок в фоне: большой JSON не должен
        // блокировать первый показ интерфейса на главном потоке.
        thread(name = "iq-match-cache-restore") {
            val cached = readFeedCache("merged_json")
            if (!cached.isNullOrBlank()) {
                val restored = try { JSONObject(cached) } catch (_: Exception) { null }
                if (restored == null) {
                    FeedCacheStore.delete(filesDir, "merged_json")
                    feedCache.edit().remove("merged_json").apply()
                } else {
                    // Precompute summaries on this cache-restore worker, never on the UI thread.
                    prepareAvailableMatchCounts(restored)
                    val cachedCandidates = collectAiCandidates(restored)
                    aiCandidatesCache = cachedCandidates
                    aiCandidatesCacheKey = statsCacheKey(restored)
                    runOnUiThread {
                        // Если сеть уже успела вернуть свежие данные, старый кэш не перезаписывает их.
                        if (data == null) {
                            data = restored
                            lastPayload = cached
                            render()
                        }
                    }
                }
            }
        }
        // Сначала показываем оболочку, затем параллельно восстанавливаем кэш и обновляем сеть.
        renderTabs()
        leagueBar.visibility = View.VISIBLE
        val loadingCard = card()
        addText(loadingCard, "●  MATCH CENTER", 10, true, cyan)
        addText(loadingCard, "Интерфейс готов. Получаю матчи и прогнозы…", 13, false, muted)
        CrashDiagnostics.showPendingReport(this)
        // Feed loading must not wait for the optional GitHub history round-trip.
        // Start both operations independently so slow cloud sync cannot hold back
        // match data or the first render of Bets / Statistics.
        if (PrivateHistorySync.hasToken(this)) {
            syncPrivateHistory(showResult = false)
        }
        loadData()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val requestedTab = intent.getStringExtra("open_tab")
        if (requestedTab == "notifications") {
            currentTab = "matches"
            SectionNotifications.markRead(this)
            tabViewCache.clear()
            renderedKey = null
            if (data != null) animateContentRefresh { render() } else loadData()
        } else if (requestedTab == "desk") {
            currentTab = "desk"
            selectedTopTab = "ОЖИДАЮТ"
            tabViewCache.clear()
            renderedKey = null
            if (data != null) render() else loadData()
        }
    }

    override fun onResume() {
        super.onResume()
        val latestBets = try { JSONArray(betPrefs.getString("bets", "[]")) } catch (_: Exception) { JSONArray() }
        if (latestBets.toString() != bets.toString()) {
            bets = latestBets
            invalidateStatsBetCache()
            tabViewCache.clear()
            renderedKey = null
            if (data != null) animateContentRefresh { render() }
        }
        liveRefreshHandler.removeCallbacks(liveRefreshTask)
        liveRefreshHandler.postDelayed(liveRefreshTask, 60 * 1000L)
    }

    override fun onPause() {
        liveRefreshHandler.removeCallbacks(liveRefreshTask)
        if (PrivateHistorySync.hasToken(this)) PrivateHistorySync.syncAsync(this)
        super.onPause()
    }

    /**
     * Android 15 enforces edge-to-edge for targetSdk 35. Add system-bar and
     * display-cutout insets to the existing content padding so the first and
     * last controls remain reachable without changing the visual spacing.
     */
    private fun applyEdgeToEdgeInsets(content: View) {
        if (android.os.Build.VERSION.SDK_INT < 35) return
        val baseLeft = content.paddingLeft
        val baseTop = content.paddingTop
        val baseRight = content.paddingRight
        val baseBottom = content.paddingBottom
        content.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(
                android.view.WindowInsets.Type.systemBars() or
                    android.view.WindowInsets.Type.displayCutout()
            )
            view.setPadding(
                baseLeft + safe.left,
                baseTop + safe.top,
                baseRight + safe.right,
                baseBottom + safe.bottom
            )
            insets
        }
        content.requestApplyInsets()
    }

    private fun countryFlagView(flag: String): View =
        label(flag, 15, true, Color.WHITE).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(20)).apply {
                rightMargin = dp(8)
            }
            contentDescription = "Флаг страны"
        }

    private fun englandFlagView(): View = object : View(this) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Keep the flag artwork visually aligned with the 15sp emoji flags.
            val flagWidth = dp(18).toFloat()
            val flagHeight = dp(12).toFloat()
            val left = (width - flagWidth) / 2f
            val top = (height - flagHeight) / 2f
            val right = left + flagWidth
            val bottom = top + flagHeight
            paint.color = Color.WHITE
            canvas.drawRect(left, top, right, bottom, paint)
            paint.color = Color.rgb(206, 17, 38)
            val vertical = flagWidth * 0.22f
            val horizontal = flagHeight * 0.34f
            canvas.drawRect((left + right - vertical) / 2f, top, (left + right + vertical) / 2f, bottom, paint)
            canvas.drawRect(left, (top + bottom - horizontal) / 2f, right, (top + bottom + horizontal) / 2f, paint)
        }
    }.apply {
        setWillNotDraw(false)
        layoutParams = LinearLayout.LayoutParams(dp(30), dp(20)).apply { rightMargin = dp(8) }
        contentDescription = "Флаг Англии"
    }

    private fun label(value: String, size: Int, bold: Boolean = false, color: Int = Color.WHITE): TextView =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
            letterSpacing = if (size <= 10) 0.09f else 0.01f
            if (bold) setTypeface(null, Typeface.BOLD)
            setPadding(0, 4, 0, 4)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    // Shared panel treatment based on the Statistics terminal section.
    private fun card(parent: LinearLayout = matchesContainer): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.rgb(14, 24, 38))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), if (currentTab == "matches") Color.rgb(91, 78, 55) else Color.rgb(53, 76, 98))
            }
            elevation = 0f
        }
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.setMargins(0, dp(7), 0, dp(9))
        return box.also { parent.addView(it, lp) }
    }

    private fun addText(box: LinearLayout, value: String, size: Int = 13, bold: Boolean = false, color: Int = Color.WHITE) {
        box.addView(label(value, size, bold, color))
    }

    private fun addMatchup(parent: LinearLayout, home: String, away: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(7), dp(2), dp(7))
        }
        val homeName = label(home, 14, true, Color.WHITE).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            includeFontPadding = false
        }
        val awayName = label(away, 14, true, Color.WHITE).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            includeFontPadding = false
        }
        val homeBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        homeBlock.addView(teamCrest(home, Color.rgb(35, 112, 132)), LinearLayout.LayoutParams(dp(44), dp(44)))
        homeBlock.addView(homeName)
        val awayBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        awayBlock.addView(teamCrest(away, Color.rgb(119, 77, 91)), LinearLayout.LayoutParams(dp(44), dp(44)))
        awayBlock.addView(awayName)
        val versus = label("VS", 10, true, gold).apply {
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(7), dp(11), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.rgb(43, 48, 58))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.rgb(114, 91, 54))
            }
        }
        row.addView(homeBlock, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(versus, LinearLayout.LayoutParams(-2, -2).apply {
            setMargins(dp(8), 0, dp(8), 0)
        })
        row.addView(awayBlock, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(2)
            bottomMargin = dp(2)
        })
    }

    // Unified section heading: shared eyebrow, title and supporting text.
    private fun screenHeader(eyebrow: String, title: String, description: String) {
        matchesContainer.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.TRANSPARENT, gold, cyan, Color.TRANSPARENT)
            )
        }, LinearLayout.LayoutParams(-1, dp(2)).apply {
            bottomMargin = dp(7)
        })
        val meta = label(eyebrow.uppercase(Locale.ROOT), 9, true, gold).apply {
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.10f
            setPadding(dp(2), dp(5), dp(2), dp(2))
        }
        matchesContainer.addView(meta, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
        })
        val heading = label(title, 25, true, Color.WHITE).apply {
            setPadding(dp(2), dp(1), dp(2), dp(3))
        }
        matchesContainer.addView(heading, LinearLayout.LayoutParams(-1, -2))
        if (description.isNotBlank()) {
            val subtitle = label(description, 11, false, muted).apply {
                setPadding(dp(2), 0, dp(2), dp(8))
            }
            matchesContainer.addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(2)
            })
        }
    }

    private fun renderOdds(parent: LinearLayout, odds: JSONObject?) {
        val best = odds?.optJSONObject("best")
        if (best == null) {
            addText(parent, "КОЭФФИЦИЕНТЫ MELBET", 9, true, muted)
            addText(parent, "Нет свежих котировок для этого матча", 11, false, muted)
            return
        }
        val panelOdds = card(parent)
        panelOdds.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.rgb(39, 35, 29), Color.rgb(24, 29, 39))).apply { cornerRadius = dp(18).toFloat(); setStroke(dp(1), Color.rgb(53, 76, 98)) }
        addText(panelOdds, "КОЭФФИЦИЕНТЫ MELBET · РАБОЧИЕ РЫНКИ", 9, true, gold)
        var shown = 0
        fun validPrice(obj: JSONObject?, key: String): Boolean {
            val price = obj?.optDouble(key, Double.NaN) ?: Double.NaN
            return price.isFinite() && price > 1.0
        }
        val dc = best.optJSONObject("doubleChance")
        val dcItems = listOf("1x" to "1X", "x2" to "X2")
            .filter { validPrice(dc, it.first) }
            .map { Triple(it.second, oddsText(dc!!, it.first), gold) }
        if (dcItems.isNotEmpty()) {
            addText(panelOdds, "ДВОЙНОЙ ШАНС", 10, true, muted)
            addMarketRow(panelOdds, dcItems)
            shown += dcItems.size
        }
        val btts = best.optJSONObject("btts")
        if (validPrice(btts, "yes")) {
            addText(panelOdds, "ОБЕ КОМАНДЫ ЗАБЬЮТ", 10, true, muted)
            addMarketRow(panelOdds, listOf(Triple("ОЗ — да", oddsText(btts!!, "yes"), gold)))
            shown++
        }
        val matchTotals = best.optJSONArray("totals")
        if (matchTotals != null) {
            var headingShown = false
            for (i in 0 until matchTotals.length()) {
                val line = matchTotals.optJSONObject(i) ?: continue
                val point = line.optDouble("point", Double.NaN)
                val price = line.optDouble("price", Double.NaN)
                if (!point.isFinite() || kotlin.math.abs(point - 2.5) >= 0.001 ||
                    !line.optString("side").equals("over", true) || !price.isFinite() || price <= 1.0) continue
                if (!headingShown) {
                    addText(panelOdds, "ОБЩИЙ ТОТАЛ", 10, true, muted)
                    headingShown = true
                }
                addMarketRow(panelOdds, listOf(Triple("ТБ 2.5", oddsText(line, "price"), gold)))
                shown++
            }
        }
        val teamTotals = best.optJSONArray("teamTotals")
        if (teamTotals != null) {
            var headingShown = false
            for (i in 0 until teamTotals.length()) {
                val line = teamTotals.optJSONObject(i) ?: continue
                val price = line.optDouble("price", Double.NaN)
                val point = line.optDouble("point", Double.NaN)
                val side = line.optString("side")
                if (!side.equals("over", true) || !price.isFinite() || price <= 1.0 ||
                    !point.isFinite() || (kotlin.math.abs(point - 0.5) >= 0.001 && kotlin.math.abs(point - 1.5) >= 0.001)) continue
                if (!headingShown) {
                    addText(panelOdds, "ИНДИВИДУАЛЬНЫЕ ТОТАЛЫ", 10, true, muted)
                    headingShown = true
                }
                val team = if (line.optString("team") == "home") "Хозяева" else "Гости"
                addMarketRow(panelOdds, listOf(Triple("$team ИТБ ${fmt(point)}", oddsText(line, "price"), gold)))
                shown++
            }
        }
        if (shown == 0) addText(panelOdds, "Источник пока не вернул котировки по рабочим рынкам", 11, false, muted)
        addText(panelOdds, "Обновлено: " + formatSourceTimestamp(odds.optString("updatedAt")) + " · местное время", 9, false, muted)
    }
    private fun oddsText(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "—" else String.format(Locale.US, "%.2f", obj.optDouble(key))

    private fun teamCrest(team: String, tint: Int): TextView {
        val initials = team.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            .take(2).mapNotNull { it.firstOrNull()?.uppercaseChar() }.joinToString("")
            .ifBlank { "FC" }
        return label(initials, 14, true, Color.WHITE).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(tint, Color.rgb(17, 31, 49))).apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(2), Color.rgb(91, 190, 174))
            }
            elevation = 0f
        }
    }

    private fun addStadiumBanner(parent: LinearLayout) {
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(15), dp(15), dp(15))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(5, 39, 61), Color.rgb(8, 23, 42), Color.rgb(10, 54, 57))).apply {
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.rgb(53, 76, 98))
            }
            elevation = dp(3).toFloat()
        }
        val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        copy.addView(label("IQ MATCH  /  MATCH CENTER", 9, true, gold))
        copy.addView(label("Матчи и прогнозы", 22, true, Color.WHITE))
        copy.addView(label("SMART FOOTBALL INTELLIGENCE", 8, true, cyan))
        val features = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        listOf("ВЕРОЯТНОСТИ", "ОЖИДАЕМЫЕ ГОЛЫ", "MELBET").forEachIndexed { index, caption ->
            val chip = label(caption, 7, true, if (index == 2) gold else accent).apply {
                gravity = Gravity.CENTER
                setPadding(dp(5), dp(6), dp(5), dp(6))
                background = GradientDrawable().apply {
                    setColor(Color.argb(45, 4, 12, 22))
                    cornerRadius = dp(8).toFloat()
                    setStroke(dp(1), Color.rgb(53, 76, 98))
                }
            }
            features.addView(chip, LinearLayout.LayoutParams(0, -2, 1f).apply {
                setMargins(dp(2), dp(7), dp(2), 0)
            })
        }
        copy.addView(features)
        banner.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        val stadium = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Ночной футбольный стадион"
            background = GradientDrawable().apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(53, 76, 98))
            }
            clipToOutline = true
            alpha = 0.96f
        }
        banner.addView(stadium, LinearLayout.LayoutParams(dp(124), dp(104)).apply {
            leftMargin = dp(8)
        })
        thread {
            try {
                val connection = URL("https://images.unsplash.com/photo-1652541090220-c9a0d15edbe4?auto=format&fit=crop&w=900&q=80").openConnection()
                connection.connectTimeout = 7000
                connection.readTimeout = 7000
                connection.getInputStream().use { stream ->
                    val bitmap = BitmapFactory.decodeStream(stream)
                    runOnUiThread { stadium.setImageBitmap(bitmap) }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    stadium.setImageDrawable(null)
                    stadium.background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                        intArrayOf(Color.rgb(7, 48, 72), Color.rgb(13, 95, 102))).apply {
                        cornerRadius = dp(15).toFloat()
                        setStroke(dp(1), Color.rgb(53, 76, 98))
                    }
                }
            }
        }
        val lp = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(10)
            bottomMargin = dp(8)
        }
        parent.addView(banner, lp)
    }

    private fun addMarketTitle(parent: LinearLayout, symbol: String, title: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(7))
        }
        val icon = label(symbol, 19, true, gold).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply {
                setColor(Color.rgb(54, 43, 31))
                cornerRadius = dp(11).toFloat()
                setStroke(dp(1), Color.rgb(53, 76, 98))
            }
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(10) })
        row.addView(label(title, 10, true, accent), LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(row)
    }

    // Lightweight outline icon: no badge background or heavy frame.
    private fun addStrongestSignalTitle(parent: LinearLayout) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(7))
        }
        val bolt = object : View(this) {
            private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = gold
                style = Paint.Style.STROKE
                strokeWidth = dp(2).toFloat()
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val w = width.toFloat()
                val h = height.toFloat()
                val path = android.graphics.Path().apply {
                    // Match the chart icon's visible footprint (not just its 26dp view box).
                    // Expand the bolt's visible footprint to match the chart icon.
                    moveTo(w * 0.66f, h * 0.15f)
                    lineTo(w * 0.22f, h * 0.54f)
                    lineTo(w * 0.46f, h * 0.54f)
                    lineTo(w * 0.36f, h * 0.85f)
                    lineTo(w * 0.80f, h * 0.40f)
                    lineTo(w * 0.55f, h * 0.40f)
                    close()
                }
                canvas.drawPath(path, boltPaint)
            }
        }.apply { contentDescription = "Самый сильный сигнал" }
        row.addView(bolt, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(14) })
        row.addView(label("САМЫЙ СИЛЬНЫЙ ПРОГНОЗ В МАТЧЕ", 10, true, gold),
            LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(row)
    }

    private fun addMarketChartTitle(parent: LinearLayout, title: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(7))
        }
        val chart = object : View(this) {
            private val linePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = gold
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = dp(2).toFloat()
                strokeCap = android.graphics.Paint.Cap.ROUND
                strokeJoin = android.graphics.Paint.Join.ROUND
            }
            private val gridPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(105, 88, 66)
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = dp(1).toFloat()
            }
            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                val w = width.toFloat()
                val h = height.toFloat()
                val left = w * 0.22f
                val right = w * 0.80f
                val top = h * 0.20f
                val bottom = h * 0.78f
                canvas.drawLine(left, top, left, bottom, gridPaint)
                canvas.drawLine(left, bottom, right, bottom, gridPaint)
                canvas.drawLine(left, h * 0.48f, right, h * 0.48f, gridPaint)
                val path = android.graphics.Path().apply {
                    moveTo(left + w * 0.08f, h * 0.64f)
                    lineTo(w * 0.43f, h * 0.49f)
                    lineTo(w * 0.58f, h * 0.57f)
                    lineTo(w * 0.77f, h * 0.29f)
                }
                canvas.drawPath(path, linePaint)
                val nodePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = gold
                    style = android.graphics.Paint.Style.FILL
                }
                canvas.drawCircle(w * 0.77f, h * 0.29f, dp(2).toFloat(), nodePaint)
            }
        }.apply {
            contentDescription = "График котировок"
        }
        row.addView(chart, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(14) })
        row.addView(label(title, 10, true, accent), LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(row)
    }

    private fun addTeamMarketTitle(parent: LinearLayout, team: String, side: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(2))
        }
        val crest = label(side, 11, true, gold).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply {
                setColor(Color.rgb(42, 49, 60))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.rgb(53, 76, 98))
            }
        }
        row.addView(crest, LinearLayout.LayoutParams(dp(28), dp(28)).apply { rightMargin = dp(9) })
        row.addView(label(team, 11, true, Color.WHITE), LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(row)
    }

    // Compact two-column market grid: four team totals remain readable on phone screens.
    private fun addMarketRow(parent: LinearLayout, items: List<Triple<String, String, Int>>, labelColor: Int = Color.rgb(177, 198, 207)) {
        items.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            pair.forEach { item ->
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                        intArrayOf(Color.rgb(31, 70, 76), Color.rgb(17, 39, 56))).apply {
                        cornerRadius = dp(15).toFloat()
                        setStroke(dp(1), Color.rgb(53, 76, 98))
                    }
                }
                tile.addView(label(item.first, 10, true, labelColor))
                tile.addView(label(item.second, 20, true, item.third))
                row.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    setMargins(dp(3), dp(5), dp(3), dp(5))
                })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            parent.addView(row)
        }
    }

    private fun pct(o: JSONObject, key: String): String =
        if (o.isNull(key)) "—" else String.format(Locale.US, "%.0f%%", o.optDouble(key) * 100.0)

    private fun kickoffTimestamp(match: JSONObject): Long? =
        MatchKickoffOrdering.timestamp(match)

    private fun liveElapsedMinute(match: JSONObject): Int {
        val providerMinute = match.optInt("elapsed", match.optInt("minute", -1))
        val period = match.optString("period").trim().uppercase(Locale.ROOT)
        val status = match.optString("status").trim().uppercase(Locale.ROOT)
        val isSecondHalf = period in setOf("SECOND_HALF", "2H", "IN_PLAY_SECOND_HALF") ||
            status in setOf("SECOND_HALF", "2H", "IN_PLAY_SECOND_HALF")
        if (isSecondHalf && providerMinute in 0..45) {
            val kickoff = kickoffTimestamp(match)
            if (kickoff != null) {
                val wallMinutes = ((System.currentTimeMillis() - kickoff) / 60_000L).toInt()
                return (wallMinutes - 15).coerceIn(46, 130)
            }
        }
        return providerMinute
    }

    private fun matchTimeZone(): java.util.TimeZone =
        java.util.TimeZone.getTimeZone("Asia/Yekaterinburg")

    private fun kickoffLabel(match: JSONObject): String {
        val raw = match.optString("utcDate").ifBlank {
            match.optString("dateEvent").ifBlank {
                match.optString("kickoff").ifBlank { match.optString("date") }
            }
        }
        val millis = kickoffTimestamp(match) ?: return "Дата и время начала не указаны"
        // Keep the displayed precision consistent with the timestamp used for sorting.
        val dateTimeFields = listOf(
            match.optString("utcDate"),
            match.optString("dateEvent"),
            match.optString("kickoff"),
            match.optString("date")
        )
        val hasExactDateTime = dateTimeFields.any { it.contains(Regex("T\\d{2}:\\d{2}")) }
        val hasTimedEpoch = millis > 0L && millis % 86_400_000L != 0L
        // Date-only epochs often represent midnight placeholders, not kickoff.
        // Do not render those as a fabricated 05:00 Yekaterinburg start.
        val hasTime = hasExactDateTime || hasTimedEpoch
        val formatted = SimpleDateFormat(if (hasTime) "EEE, dd MMM · HH:mm" else "EEE, dd MMM", Locale.getDefault())
            .apply { timeZone = matchTimeZone() }.format(Date(millis))
        return if (hasTime) "$formatted · Екатеринбург (UTC+5)" else "$formatted · время начала не указано"
    }

    private fun formatLocalTimestamp(millis: Long): String =
        if (millis <= 0L) "—" else SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault())
            .apply { timeZone = matchTimeZone() }.format(Date(millis))

    private fun formatSourceTimestamp(raw: String): String {
        if (raw.isBlank()) return "—"
        val millis = kickoffTimestamp(JSONObject().put("utcDate", raw)) ?: return raw.replace("T", " ").take(19)
        return formatLocalTimestamp(millis)
    }

    private fun date(raw: String): String {
        if (raw.isBlank()) return "—"
        val millis = kickoffTimestamp(JSONObject().put("utcDate", raw)) ?: return raw.replace("T", " ").take(16)
        val hasTime = raw.contains("T")
        return SimpleDateFormat(if (hasTime) "EEE, dd MMM  ·  HH:mm" else "EEE, dd MMM", Locale.getDefault())
            .apply { timeZone = matchTimeZone() }.format(Date(millis))
    }

    // Large feed bodies live in private files, not SharedPreferences. Preferences
    // retain only small metadata (ETags and timestamps).
    private fun readFeedCache(cacheKey: String): String? {
        FeedCacheStore.read(filesDir, cacheKey)?.let { cached ->
            // Also clean up a legacy SharedPreferences value if a previous process
            // was interrupted after writing the file but before removing the old key.
            if (feedCache.contains(cacheKey)) feedCache.edit().remove(cacheKey).apply()
            return cached
        }
        val legacy = feedCache.getString(cacheKey, null) ?: return null
        if (FeedCacheStore.write(filesDir, cacheKey, legacy)) {
            feedCache.edit().remove(cacheKey).apply()
        }
        return legacy
    }

    // Conditional HTTP requests avoid downloading identical JSON on every refresh.
    // The last good response is retained locally and used when the network is unavailable.
    private fun fetchFeed(url: String, cacheKey: String, required: Boolean): String? {
        val cached = readFeedCache(cacheKey)
        val etag = feedCache.getString("${cacheKey}_etag", null)
        var conn: HttpURLConnection? = null
        try {
            // Bypass intermediary raw-GitHub CDN caches while retaining ETag validation
            // against the origin. This prevents the app from repeatedly receiving an old
            // date-only feed after the server has already published kickoff timestamps.
            val refreshUrl = url + (if (url.contains("?")) "&" else "?") +
                "refresh=" + System.currentTimeMillis()
            conn = (URL(refreshUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 20000
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Pragma", "no-cache")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("User-Agent", "IQMatch-Android")
                // A conditional request is valid only when its matching body is cached.
                if (cached != null && !etag.isNullOrBlank()) setRequestProperty("If-None-Match", etag)
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                if (cached != null) return cached
                throw IllegalStateException("HTTP 304 without cached feed body")
            }
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val stream = if (conn.contentEncoding.equals("gzip", true)) GZIPInputStream(conn.inputStream) else conn.inputStream
            val body = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val bodyCached = FeedCacheStore.write(filesDir, cacheKey, body)
            val editor = feedCache.edit()
            if (bodyCached) editor.remove(cacheKey)
            conn.getHeaderField("ETag")?.let { editor.putString("${cacheKey}_etag", it) }
            editor.apply()
            return body
        } catch (e: Exception) {
            if (cached != null) return cached
            if (required) throw e
            return null
        } finally {
            conn?.disconnect()
        }
    }

    private fun jsonArrayFromJsonLines(body: String?): JSONArray {
        val rows = JSONArray()
        if (body.isNullOrBlank()) return rows
        body.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            try { rows.put(JSONObject(line)) } catch (_: Exception) { /* Ignore an incomplete/corrupt archive row. */ }
        }
        return rows
    }

    private fun loadData() {
        if (!loadInProgress.compareAndSet(false, true)) return
        UiMotion.animateTextChange(statusView, if (data == null) "Загружаю данные…" else "Проверяю обновления…")
        thread(name = "iq-match-feed-refresh") {
            try {
                val body = fetchFeed(dataUrl, "domestic_json", true)
                    ?: throw IllegalStateException("Основной фид недоступен")
                val json = JSONObject(body)
                // UEFA is optional and independently cached: its outage cannot block domestic leagues.
                val uefaBody = fetchFeed(uefaDataUrl, "uefa_json", false)
                if (!uefaBody.isNullOrBlank()) {
                    try {
                        val uefa = JSONObject(uefaBody)
                        FeedMerger.mergeUefa(json, uefa)
                    } catch (_: Exception) {
                        // Keep the valid domestic feed if UEFA data is malformed.
                    }
                }
                // Historical MelBet ROI is a separate compact feed. Its outage must
                // never block match data, predictions or navigation.
                val marketRoiBody = fetchFeed(marketRoiUrl, "market_roi_json", false)
                if (!marketRoiBody.isNullOrBlank()) {
                    try {
                        val marketRoi = JSONObject(marketRoiBody)
                        json.put("marketRoi", marketRoi)
                        // Archive only settled ALL-filter rows; pending quotes and manual TOP bets stay out.
                        PrivateHistorySync.syncSettledMarketHistoryAsync(this, marketRoi)
                    } catch (_: Exception) {
                        /* Keep the last valid market ROI cache if present. */
                    }
                }
                // Serialize once to detect unchanged polls before rebuilding expensive indexes,
                // candidate lists and signal archives. The 60-second refresh still processes
                // settlements below, but does not repeat feed-derived work when data is identical.
                val payload = json.toString()
                val changed = payload != lastPayload
                val aiMatchCandidates = if (changed) {
                    // Prepare navigation summaries and TOP candidates off the main thread.
                    matchLookupFor(json)
                    prepareAvailableMatchCounts(json)
                    collectAiCandidates(json).also { candidates ->
                        aiCandidatesCache = candidates
                        aiCandidatesCacheKey = statsCacheKey(json)
                        updateAiSignalArchive(json, candidates)
                    }
                } else {
                    aiCandidatesCache
                }
                // Avoid rewriting a multi-megabyte feed on every unchanged 60-second poll.
                if (changed) FeedCacheStore.write(filesDir, "merged_json", payload)
                feedCache.edit()
                    .remove("merged_json")
                    .putLong("last_successful_check_ms", System.currentTimeMillis())
                    .apply()
                runOnUiThread {
                    val openTopNotificationCandidates = if (!changed) emptyList() else aiMatchCandidates.filterNot { item ->
                        val signal = item.third.optJSONObject("primary") ?: return@filterNot false
                        isAiBetRecorded(item.first, signal)
                    }.mapNotNull { item ->
                        val match = item.first
                        val signal = item.third.optJSONObject("primary") ?: return@mapNotNull null
                        val matchId = match.optString("id").ifBlank {
                            listOf(match.optString("utcDate"), match.optString("home"), match.optString("away")).joinToString("|")
                        }
                        val marketKey = marketKeyForAutoSignal(signal, match) ?: return@mapNotNull null
                        "${matchId}::${marketKey}" to "${match.optString("home")} — ${match.optString("away")} · ${signal.optString("side")}"
                    }
                    if (changed) AiMatchNotifications.observe(this, openTopNotificationCandidates)
                    if (changed) {
                        val hadPreviousData = data != null
                        data = json
                        headerFinancialsDirty = true
                        lastPayload = payload
                        tabViewCache.clear()
                        renderedKey = null
                        if (hadPreviousData) animateContentRefresh { render() } else render()
                    }
                    // Refresh the history immediately when foreground or background settlement changes a bet.
                    val betsChanged = processAutoPaperBets(json)
                    if (betsChanged && currentTab == "history") {
                        // Do not cache the currently visible pre-settlement rows.
                        renderedKey = null
                        animateContentRefresh { render() }
                    }
                    if (!changed) {
                        UiMotion.animateTextChange(statusView, "●  Данные актуальны · источник: ${formatSourceTimestamp(json.optString("updatedAt"))} · проверено: ${formatLocalTimestamp(feedCache.getLong("last_successful_check_ms", 0L))}")
                    }
                    loadInProgress.set(false)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    val lastCheck = formatLocalTimestamp(feedCache.getLong("last_successful_check_ms", 0L))
                    UiMotion.animateTextChange(statusView, (if (data != null) "Нет сети · показаны последние данные" else
                        "Нет соединения · ${e.message ?: "проверьте интернет"}") + " · последняя успешная проверка: $lastCheck")
                    loadInProgress.set(false)
                }
            }
        }
    }

    private var tabRenderGeneration = 0

    private fun animateTabEntry(view: View) {
        UiMotion.animateEntry(view, dp(6).toFloat())
    }

    private fun selectTab(tab: String) {
        if (currentTab == tab) return
        if (tab == "matches" && !isLineSectionVisible()) return
        if (tab == "stats") {
            // Every fresh entry starts from TOP / all-time, without changing the shared market filter.
            selectedStatsSource = "TOP"
            selectedStatsPeriod = "ALL"
            tabViewCache.remove("stats|ALL")
            tabScrollPositions.remove("stats|ALL")
        }
        val availableTabs = navigationTabs()
        currentTab = tab
        val generation = ++tabRenderGeneration

        // Update navigation immediately. A previously rendered tab is attached
        // synchronously from the view cache; only first-time screens need a frame
        // to construct their content.
        renderTabs()
        val targetKey = tab + "|" + when (tab) {
            "matches" -> selectedLeague
            "history" -> selectedHistoryTab
            "desk" -> selectedTopTab
            "stats" -> "ALL"
            else -> "ALL"
        }
        if (tab == "matches") {
            UiMotion.animateVisibility(lineHeadingView, true, dp(6).toFloat())
        } else {
            UiMotion.animateVisibility(lineHeadingView, false, dp(6).toFloat())
        }
        UiMotion.animateVisibility(leagueBar, tab == "matches", dp(6).toFloat())
        UiMotion.animateVisibility(leagueScroll, tab == "matches", dp(6).toFloat())
        if (tabViewCache.containsKey(targetKey) && data != null) {
            render()
            matchesContainer.visibility = View.VISIBLE
            animateTabEntry(matchesContainer)
            if (tab == "matches") animateTabEntry(leagueScroll)
        } else {
            matchesContainer.visibility = View.INVISIBLE
            matchesContainer.postOnAnimation {
                if (generation != tabRenderGeneration || currentTab != tab) return@postOnAnimation
                render()
                animateTabEntry(matchesContainer)
                if (tab == "matches") animateTabEntry(leagueScroll)
            }
        }

        // Navigation uses the latest in-memory feed. Network refresh stays on its
        // independent refresh schedule instead of starting on every tab change.
        if (data == null && (tab == "desk" || tab == "stats")) loadData()
    }

    private fun selectAdjacentTab(direction: Int) {
        val availableTabs = navigationTabs()
        val index = availableTabs.indexOf(currentTab)
        if (index < 0) return
        val nextIndex = (index + direction).coerceIn(0, availableTabs.lastIndex)
        if (nextIndex != index) selectTab(availableTabs[nextIndex])
    }

    private fun leagueLabelForCode(code: String): String = when (code) {
        "PL" -> "АПЛ"; "PD" -> "Ла Лига"; "SA" -> "Серия А"; "BL1" -> "Бундеслига"
        "FL1" -> "Лига 1"; "UCL" -> "ЛЧ"; "UEL" -> "ЛЕ"; "UECL" -> "ЛК"
        else -> "Все"
    }

    // Precompute all league counters once per feed snapshot, not once per chip.
    private fun prepareAvailableMatchCounts(json: JSONObject) {
        synchronized(leagueCountLock) {
            if (leagueMatchCountsSource === json) return
            val counts = mutableMapOf(
                "ALL" to 0, "PL" to 0, "PD" to 0, "SA" to 0,
                "BL1" to 0, "FL1" to 0, "UCL" to 0, "UEL" to 0, "UECL" to 0
            )
            val competitions = json.optJSONArray("competitions")
            val fixtureDayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val today = fixtureDayFormat.format(Date())
            if (competitions != null) for (i in 0 until competitions.length()) {
                val league = competitions.optJSONObject(i) ?: continue
                val code = league.optString("code")
                val matches = league.optJSONArray("matches") ?: continue
                for (j in 0 until matches.length()) {
                    val match = matches.optJSONObject(j) ?: continue
                    val fixtureDate = match.optString("utcDate").take(10).ifBlank {
                        match.optString("dateEvent").take(10).ifBlank {
                            kickoffTimestamp(match)?.let { fixtureDayFormat.format(Date(it)) }.orEmpty()
                        }
                    }
                    val matchStatus = match.optString("status")
                    val kickoffDayHasPassed = fixtureDate.isNotBlank() && fixtureDate < today
                    if (FeedMerger.shouldKeepInLine(
                            matchStatus,
                            kickoffDayHasPassed,
                            hasStrategyPredictionWithActiveMelBetLine(match)
                        )
                    ) {
                        counts["ALL"] = (counts["ALL"] ?: 0) + 1
                        if (counts.containsKey(code)) counts[code] = (counts[code] ?: 0) + 1
                    }
                }
            }
            leagueMatchCountsCache = counts.toMap()
            leagueMatchCountsSource = json
        }
    }

    private fun availableMatchCountForLeague(code: String): Int {
        val snapshot = data ?: return 0
        if (leagueMatchCountsSource !== snapshot) prepareAvailableMatchCounts(snapshot)
        return leagueMatchCountsCache[code] ?: 0
    }

    private fun renderLeagueTabs() {
        val codes = listOf("ALL", "PL", "PD", "SA", "BL1", "FL1", "UCL", "UEL", "UECL")
        val names = listOf("Все", "АПЛ", "Ла Лига", "Серия А", "Бундеслига", "Лига 1", "ЛЧ", "ЛЕ", "ЛК")
        leagueBar.removeAllViews()
        codes.forEachIndexed { index, code ->
            val active = selectedLeague == code
            val chip = TextView(this).apply {
                text = "${names[index]} · ${availableMatchCountForLeague(code)}"
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.03f
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(14), dp(9), dp(14), dp(9))
                setTextColor(if (active) Color.rgb(28, 22, 13) else Color.WHITE)
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    if (active) intArrayOf(Color.rgb(244, 211, 145), Color.rgb(196, 151, 76))
                    else intArrayOf(Color.rgb(25, 42, 63), Color.rgb(17, 29, 47))
                ).apply {
                    cornerRadius = dp(12).toFloat()
                    // League filters intentionally have no outline, as in the earlier compact design.
                }
                setOnClickListener {
                    if (selectedLeague == code) return@setOnClickListener
                    selectedLeague = code
                    tabViewCache.clear()
                    animateContentRefresh { render() }
                }
            }
            leagueBar.addView(chip, LinearLayout.LayoutParams(-2, -2).apply {
                setMargins(0, dp(7), dp(7), dp(9))
            })
        }
    }

    private fun renderTabs() {
        val items = buildList {
            if (isLineSectionVisible()) add("matches" to "ЛИНИЯ")
            add("desk" to "ТОП")
            add("history" to "СТАВКИ")
            add("stats" to "СТАТИСТИКА")
        }
        if (tabBar.childCount != items.size) {
            tabBar.removeAllViews()
            items.forEach { item ->
                val tab = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(2), dp(4), dp(2), dp(4))
                    minimumWidth = 0
                    isClickable = true
                    isFocusable = true
                    contentDescription = item.second
                    setOnClickListener { selectTab(item.first) }
                }
                val title = label(item.second, 10, true, Color.WHITE).apply {
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    maxLines = 1
                    setSingleLine(true)
                    setHorizontallyScrolling(false)
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        setAutoSizeTextTypeUniformWithConfiguration(
                            8, 10, 1, android.util.TypedValue.COMPLEX_UNIT_SP
                        )
                    }
                    // Keep a small inset around the long Statistics label without clipping its last character.
                    setPadding(if (item.first == "stats") dp(4) else 0, 0, if (item.first == "stats") dp(4) else 0, 0)
                }
                // Text only: keep the label centered both horizontally and vertically.
                tab.addView(title, LinearLayout.LayoutParams(-1, -2).apply {
                    gravity = Gravity.CENTER
                })
                tabBar.addView(tab, LinearLayout.LayoutParams(0, -1, 1f).apply {
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                })
            }
        }
        items.forEachIndexed { index, item ->
            val tab = tabBar.getChildAt(index) as? LinearLayout ?: return@forEachIndexed
            val title = tab.getChildAt(0) as? TextView ?: return@forEachIndexed
            val active = currentTab == item.first
            // Filter-driven renders must not replay the tab selection animation.
            // Animate only when the selected tab actually changes.
            if (tab.tag != active) {
                tab.tag = active
                title.setTextColor(if (active) bg else Color.WHITE)
                val nextBackground = if (active) {
                    GradientDrawable().apply {
                        setColor(Color.rgb(218, 184, 112))
                        cornerRadius = dp(16).toFloat()
                    }
                } else {
                    GradientDrawable().apply {
                        setColor(Color.rgb(29, 48, 66))
                        cornerRadius = dp(16).toFloat()
                        setStroke(dp(1), Color.rgb(53, 76, 98))
                    }
                }
                UiMotion.transitionBackground(tab, nextBackground)
            }
            tab.elevation = if (active) dp(3).toFloat() else 0f
        }
    }

    private data class EvaluatedMatch(
        val league: String, val home: String, val away: String, val score: String,
        val predicted: String, val actual: String, val correct: Boolean,
        val date: String, val confidence: Double
    )

    private data class StatsBandRow(val label: String, val n: Int, val hits: Int)
    private data class StatsRoiAggregate(
        var count: Int = 0, var wins: Int = 0, var losses: Int = 0, var pushes: Int = 0,
        var profit: Double = 0.0, var turnover: Double = 0.0,
        var oddsTotal: Double = 0.0, var oddsCount: Int = 0
    )
    private val statsRoiMarketLabels = linkedMapOf(
        "1x" to "1X · хозяева или ничья",
        "x2" to "X2 · гости или ничья",
        "over25" to "ТБ 2,5 · всего",
        "homeOver15" to "ИТБ хозяев 1,5",
        "awayOver15" to "ИТБ гостей 1,5",
        "homeOver05" to "ИТБ хозяев 0,5",
        "awayOver05" to "ИТБ гостей 0,5",
        "bttsYes" to "ОЗ · да"
    )
    private data class StatsMetricRow(
        val name: String, val n: Int, val hits: Int, val brier: Double,
        val logLoss: Double, val bands: List<StatsBandRow>
    )
    @Volatile private var statsMetricsCacheKey: String? = null
    @Volatile private var statsMetricsCache: List<StatsMetricRow> = emptyList()
    @Volatile private var statsMetricsError: String? = null
    private val statsCalculationInProgress = AtomicBoolean(false)
    private var selectedStatsPeriod = "ALL"
    // Open the statistics screen on the TOP report by default.
    private var selectedStatsSource = "TOP"
    private data class StatsBetInput(
        val id: String, val betDay: String, val date: String, val createdAt: Long,
        val source: String, val status: String, val stake: Double, val odds: Double,
        val market: String, val marketKey: String, val league: String, val isCoupon: Boolean,
        val isTopSignal: Boolean
    )
    private data class StatsBetViewCache(
        val key: String, val current: BetAnalyticsReport
    )
    @Volatile private var statsBetViewCache: StatsBetViewCache? = null
    @Volatile private var statsBetCalculationError: String? = null
    private val statsBetCalculationInProgress = AtomicBoolean(false)
    private val statsBetCacheGeneration = AtomicLong(0L)
    private val statsFilterButtons = linkedMapOf<String, TextView>()
    // Keep the intended stats scroll offset while a newly selected filter is calculated.
    private var pendingStatsScrollRestore: Int? = null

    private fun animateContentRefresh(refresh: () -> Unit) {
        if (!::matchesContainer.isInitialized) {
            refresh()
            return
        }
        UiMotion.animateContentChange(matchesContainer, dp(6).toFloat(), refresh)
    }

    private fun hideLineHeadingImmediately() {
        lineHeadingView.animate().cancel()
        lineHeadingView.visibility = View.GONE
        lineHeadingView.alpha = 1f
        lineHeadingView.translationY = 0f
    }

    private fun animateStakeModeVisibility(view: View, show: Boolean) {
        // Use the shared app-wide fade transition while preserving the panel's contents.
        UiMotion.animateVisibility(view, show, 0f)
    }

    private fun animateStakeModeHint(view: TextView, text: String) {
        UiMotion.animateTextChange(view, text)
    }

    private data class TopFilterPreset(
        val key: String, val label: String, val probability: Double, val edgePp: Double, val ev: Double
    )
    private val topFilterPresets = listOf(
        TopFilterPreset("basic", "Базовый", 0.60, 5.0, 0.06),
        TopFilterPreset("enhanced", "Усиленный", 0.65, 7.0, 0.07),
        TopFilterPreset("strict", "Строгий", 0.70, 8.0, 0.08)
    )
    private fun selectedTopFilterKey(): String =
        settingsPrefs.getString("top_quality_filter", "basic")?.takeIf { key -> topFilterPresets.any { it.key == key } } ?: "basic"
    private fun selectedTopFilter(): TopFilterPreset = topFilterPresets.first { it.key == selectedTopFilterKey() }

    private fun selectTopFilter(key: String) {
        if (topFilterPresets.none { it.key == key } || key == selectedTopFilterKey()) return
        val previousScrollY = if (::mainScrollView.isInitialized) mainScrollView.scrollY else 0
        settingsPrefs.edit().putString("top_quality_filter", key).apply()
        headerFinancialsDirty = true
        // Only the statistics report depends on this filter. Keep other tab caches
        // intact and rebuild without the global fade/translation animation.
        tabViewCache.remove("stats|ALL")
        render()
        mainScrollView.post {
            mainScrollView.postOnAnimation {
                if (currentTab == "stats") mainScrollView.scrollTo(0, previousScrollY)
            }
        }
    }

    private fun addTopFilterSelector(parent: LinearLayout, heading: String) {
        addText(parent, heading, 10, true, muted)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        topFilterPresets.forEach { preset ->
            val button = TextView(this).apply {
                text = preset.label
                gravity = Gravity.CENTER
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(5), dp(10), dp(5), dp(10))
                styleStatsFilterButton(this, selectedTopFilterKey() == preset.key)
                setOnClickListener { selectTopFilter(preset.key) }
            }
            row.addView(button, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                setMargins(dp(3), dp(5), dp(3), dp(5))
            })
        }
        parent.addView(row)
        val preset = selectedTopFilter()
        addText(parent, String.format(Locale.US,
            "Вероятность ≥ %.0f%% · Edge ≥ %.0f п.п. · EV ≥ %.0f%% · коэффициент ≥ 1,50",
            preset.probability * 100.0, preset.edgePp, preset.ev * 100.0), 10, false, muted)
    }

    private fun topFilterTierLabel(probability: Double, edgePp: Double, ev: Double, odds: Double): String {
        if (!probability.isFinite() || !edgePp.isFinite() || !ev.isFinite() || !odds.isFinite() || odds < 1.50) {
            return "Вне фильтров ТОП"
        }
        return when {
            probability >= 0.70 && edgePp >= 8.0 && ev >= 0.08 -> "СТРОГИЙ"
            probability >= 0.65 && edgePp >= 7.0 && ev >= 0.07 -> "УСИЛЕННЫЙ"
            probability >= 0.60 && edgePp >= 5.0 && ev >= 0.06 -> "БАЗОВЫЙ"
            else -> "Вне фильтров ТОП"
        }
    }

    private fun topSignalPassesFilter(signal: JSONObject, match: JSONObject, preset: TopFilterPreset = selectedTopFilter()): Boolean {
        val odds = topSignalOdds(signal, match, minOdds = 1.50) ?: return false
        val probability = signal.optDouble("modelProbability", Double.NaN)
        val edge = if (signal.optBoolean("paperOnly")) signal.optDouble("edgePp", Double.NaN)
            else (probability - 1.0 / odds) * 100.0 + signal.optDouble("formAdjustmentPp", 0.0)
        val ev = probability * odds - 1.0
        return probability.isFinite() && probability >= preset.probability &&
            edge.isFinite() && edge >= preset.edgePp && ev.isFinite() && ev >= preset.ev
    }

    private fun renderTopFilterPerformanceStats(parent: LinearLayout, now: Long, marketFilter: Set<String>): LinearLayout {
        // Actual results include all eligible saved TOP bets, regardless of
        // signal-quality tier. Market and period controls still scope the report.
        return terminalSection(parent, "ФАКТИЧЕСКИЙ РЕЗУЛЬТАТ",
            "ВСЕ ЗАВЕРШЁННЫЕ СТАВКИ ТОП · ФИЛЬТРЫ РЫНКОВ И ПЕРИОДА")
    }

    private fun styleStatsFilterButton(button: TextView, selected: Boolean) {
        button.setTextColor(if (selected) Color.rgb(28, 22, 13) else Color.WHITE)
        button.background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            if (selected) intArrayOf(Color.rgb(244, 211, 145), Color.rgb(196, 151, 76))
            else intArrayOf(Color.rgb(25, 42, 63), Color.rgb(17, 29, 47))
        ).apply {
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), if (selected) accent else Color.rgb(55, 72, 93))
        }
    }

    private fun updateStatsFilterButtonStyles() {
        statsFilterButtons.forEach { (key, button) ->
            val selected = if (key.startsWith("source:")) {
                selectedStatsSource == key.substringAfter("source:")
            } else {
                selectedStatsPeriod == key.substringAfter("period:")
            }
            styleStatsFilterButton(button, selected)
        }
    }

    private fun changeStatsFilter(update: () -> Unit) {
        // Keep the current report and layout visible while the next filter is calculated.
        tabScrollPositions["stats|ALL"] = mainScrollView.scrollY
        update()
        headerFinancialsDirty = true
        statsBetCacheGeneration.incrementAndGet()
        updateStatsFilterButtonStyles()
        val now = System.currentTimeMillis()
        val key = listOf(selectedStatsPeriod, selectedStatsSource,
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.format(Date(now))).joinToString("|")
        requestStatsBetCalculation(key, bets, selectedStatsPeriod, selectedStatsSource, now)
    }

    private fun restorePendingStatsScrollPosition() {
        val requestedY = pendingStatsScrollRestore ?: return
        // Wait until the rebuilt report has been measured; the loading placeholder
        // is shorter and would otherwise clamp scrollY to zero.
        mainScrollView.post {
            mainScrollView.postOnAnimation {
                if (currentTab != "stats" || pendingStatsScrollRestore != requestedY) return@postOnAnimation
                val contentHeight = mainScrollView.getChildAt(0)?.height ?: 0
                val maxScroll = (contentHeight - mainScrollView.height).coerceAtLeast(0)
                val restoredY = requestedY.coerceAtMost(maxScroll)
                mainScrollView.scrollTo(0, restoredY)
                tabScrollPositions["stats|ALL"] = restoredY
                pendingStatsScrollRestore = null
            }
        }
    }

    private fun invalidateStatsBetCache() {
        headerFinancialsDirty = true
        statsBetCacheGeneration.incrementAndGet()
        statsBetViewCache = null
        statsBetCalculationError = null
    }

    private fun requestStatsBetCalculation(key: String, sourceBets: JSONArray, period: String, source: String, now: Long) {
        if (!statsBetCalculationInProgress.compareAndSet(false, true)) return
        val generation = statsBetCacheGeneration.get()
        val snapshot = try {
            val inputs = mutableListOf<StatsBetInput>()
            val topSelections = topPredictionSelections()
            for (index in 0 until sourceBets.length()) {
                val bet = sourceBets.optJSONObject(index) ?: continue
                val matchId = bet.optString("matchId").trim()
                val marketKey = bet.optString("marketKey")
                val isTopSignal = matchId.isNotBlank() && StatsPredictionScope.key(matchId, marketKey) in topSelections
                inputs.add(StatsBetInput(
                    bet.optString("id"), bet.optString("betDay"), bet.optString("date"),
                    bet.optLong("createdAt", 0L), bet.optString("source"), bet.optString("status"),
                    bet.optDouble("stake", Double.NaN), bet.optDouble("odds", Double.NaN),
                    bet.optString("market"), marketKey, bet.optString("league"),
                    marketKey == "COUPON", isTopSignal
                ))
            }
            inputs
        } catch (error: Throwable) {
            statsBetCalculationInProgress.set(false)
            android.util.Log.e("IQMatchStats", "Unable to snapshot bet history statistics", error)
            statsBetCalculationError = error.javaClass.simpleName
            return
        }
        thread(name = "terminal-bet-analytics") {
            var calculationError: String? = null
            val calculated = try {
                val bounds = statsPeriodBounds(period, now)
                val records = snapshot.mapNotNull { item ->
                    val day = betStatsDate(item) ?: return@mapNotNull null
                    AnalyticsBet(item.id, day, item.source, item.status, item.stake, item.odds,
                        item.market.ifBlank { item.marketKey }, item.league, item.isCoupon,
                        isTopSignal = item.isTopSignal, marketKey = item.marketKey)
                }
                val current = BetAnalyticsCalculator.calculate(records, bounds.first, bounds.second, source)
                StatsBetViewCache(key, current)
            } catch (error: Throwable) {
                android.util.Log.e("IQMatchStats", "Unable to calculate terminal betting analytics", error)
                calculationError = error.javaClass.simpleName
                StatsBetViewCache(key, BetAnalyticsCalculator.calculate(emptyList(), 0L, Long.MAX_VALUE, source))
            }
            runOnUiThread {
                val isLatestRequest = generation == statsBetCacheGeneration.get()
                statsBetCalculationInProgress.set(false)
                if (!isLatestRequest) {
                    // A newer filter or history change arrived during this calculation.
                    // Discard the stale snapshot and calculate only the latest selection.
                    if (currentTab == "stats") {
                        val latestNow = System.currentTimeMillis()
                        val latestKey = listOf(selectedStatsPeriod, selectedStatsSource,
                            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                                timeZone = java.util.TimeZone.getTimeZone("UTC")
                            }.format(Date(latestNow))).joinToString("|")
                        requestStatsBetCalculation(latestKey, bets, selectedStatsPeriod, selectedStatsSource, latestNow)
                    }
                    return@runOnUiThread
                }
                statsBetViewCache = calculated
                statsBetCalculationError = calculationError
                // A cached stats screen may have been detached while this calculation
                // ran. Always invalidate it, even if the user is on another tab now.
                tabViewCache.remove("stats|ALL")
                if (currentTab == "stats") {
                    // Rebuild without a fade; keep the existing scroll position.
                    render()
                }
            }
        }
    }

    private fun betStatsDate(bet: StatsBetInput): Long? {
        // Open bets must appear immediately in the period when the user recorded them,
        // even when the fixture is scheduled in the future. Settled bets use fixture date.
        if (bet.status == "PENDING") {
            StatsPredictionScope.matchDateMillis(bet.betDay)?.let { return it }
            if (bet.createdAt > 0L) {
                val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.format(Date(bet.createdAt))
                return StatsPredictionScope.matchDateMillis(day)
            }
        }
        return StatsPredictionScope.matchDateMillis(bet.date)
    }

    private fun statsPeriodBounds(period: String, now: Long = System.currentTimeMillis()): Pair<Long, Long> {
        // Use complete UTC fixture dates: WEEK is today plus the six preceding calendar days.
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"), Locale.US).apply {
            timeInMillis = now
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val from = cal.timeInMillis
        when (period) {
            "WEEK" -> cal.add(java.util.Calendar.DAY_OF_YEAR, -6)
            "MONTH" -> cal.add(java.util.Calendar.MONTH, -1)
            "QUARTER" -> cal.add(java.util.Calendar.MONTH, -3)
            "HALF" -> cal.add(java.util.Calendar.MONTH, -6)
            "YEAR" -> cal.add(java.util.Calendar.YEAR, -1)
            else -> return 0L to Long.MAX_VALUE
        }
        val end = from + java.util.concurrent.TimeUnit.DAYS.toMillis(1) - 1L
        return cal.timeInMillis to end
    }

    private fun terminalSection(parent: LinearLayout, title: String, subtitle: String = "", borderless: Boolean = false): LinearLayout {
        val box = card(parent)
        if (borderless) {
            // TOP chart and market breakdown sit on the shared parent card background.
            box.background = null
            box.setPadding(0, 0, 0, 0)
        }
        box.addView(label(title.uppercase(Locale.ROOT), 10, true, gold).apply {
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.10f
        })
        if (subtitle.isNotBlank()) box.addView(label(subtitle, 9, false, muted).apply {
            typeface = Typeface.MONOSPACE
        })
        return box
    }

    private fun terminalMetric(parent: LinearLayout, name: String, value: String, tint: Int) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(7), dp(7), dp(4), dp(7)) }
        col.addView(label(name.uppercase(Locale.ROOT), 8, true, muted).apply { typeface = Typeface.MONOSPACE })
        col.addView(label(value, 15, true, tint).apply { typeface = Typeface.create("monospace", Typeface.BOLD) })
        parent.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun terminalSummary(parent: LinearLayout, title: String, summary: AnalyticsSlice) {
        val box = terminalSection(parent, title, "РАССЧИТАНО: " + summary.settled + " · ОЖИДАЮТ: " + summary.pending)
        val first = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        terminalMetric(first, "ЧИСТАЯ ПРИБЫЛЬ", fmt(summary.profit), if (summary.profit >= 0) accent else Color.rgb(210, 112, 108))
        terminalMetric(first, "ROI · ДОХОДНОСТЬ", String.format(Locale.US, "%.2f%%", summary.roi), if (summary.roi >= 0) accent else Color.rgb(210, 112, 108))
        terminalMetric(first, "ДОЛЯ ПОБЕД", String.format(Locale.US, "%.1f%%", summary.winRate), Color.WHITE)
        box.addView(first)
        val second = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        terminalMetric(second, "В / П / ВОЗВРАТ", summary.wins.toString() + "/" + summary.losses + "/" + summary.pushes, Color.WHITE)
        terminalMetric(second, "ОБОРОТ", fmt(summary.turnover), Color.WHITE)
        terminalMetric(second, "СРЕДНИЙ КЭФ.", if (summary.averageOdds > 0) String.format(Locale.US, "%.2f", summary.averageOdds) else "—", Color.WHITE)
        box.addView(second)
    }

    private fun addTerminalEquityChart(
        parent: LinearLayout, points: List<AnalyticsPoint>, showRoi: Boolean = false, startingBalance: Double? = null,
        borderless: Boolean = false
    ) {
        val box = when {
            showRoi -> terminalSection(parent, "ДИНАМИКА ROI", "НАКОПИТЕЛЬНАЯ ДОХОДНОСТЬ · ПРИБЫЛЬ / ОБОРОТ × 100%", borderless)
            startingBalance != null -> terminalSection(parent, "ДИНАМИКА УСЛОВНОГО БАНКА",
                String.format(Locale.US, "СТАРТ %.0f ЕД. · 1 ЕД. НА КАЖДЫЙ СИГНАЛ", startingBalance), borderless)
            else -> terminalSection(parent, "ДИНАМИКА ПРИБЫЛИ", "ТОЛЬКО РАССЧИТАННЫЕ СТАВКИ · НЕ БАЛАНС СЧЁТА", borderless)
        }
        if (points.isEmpty()) {
            box.addView(label("Нет рассчитанных ставок за выбранный период.", 11, false, muted))
            return
        }
        val chart = object : View(this) {
            private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat(); strokeCap = Paint.Cap.ROUND }
            private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(80, 105, 116); strokeWidth = dp(1).toFloat() }
            private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = muted; textSize = dp(9).toFloat(); typeface = Typeface.MONOSPACE }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val left = dp(43).toFloat(); val right = width - dp(8).toFloat()
                val top = dp(12).toFloat(); val bottom = height - dp(22).toFloat()
                if (right <= left || bottom <= top) return
                var totalProfit = 0.0
                var totalTurnover = 0.0
                val values = points.map {
                    totalProfit += it.profit
                    totalTurnover += it.turnover
                    if (showRoi) if (totalTurnover > 0.0) totalProfit / totalTurnover * 100.0 else 0.0
                    else totalProfit + (startingBalance ?: 0.0)
                }
                val rawLow = if (startingBalance != null) values.minOrNull() ?: startingBalance
                    else minOf(0.0, values.minOrNull() ?: 0.0)
                val rawHigh = if (startingBalance != null) values.maxOrNull() ?: startingBalance
                    else maxOf(0.0, values.maxOrNull() ?: 0.0)
                val rawSpan = (rawHigh - rawLow).coerceAtLeast(1.0)
                val roughStep = rawSpan / 4.0
                val magnitude = Math.pow(10.0, kotlin.math.floor(kotlin.math.log10(roughStep)))
                val normalizedStep = roughStep / magnitude
                val stepFactor = when {
                    normalizedStep <= 1.0 -> 1.0
                    normalizedStep <= 2.0 -> 2.0
                    normalizedStep <= 5.0 -> 5.0
                    else -> 10.0
                }
                val step = stepFactor * magnitude
                val low = kotlin.math.floor(rawLow / step) * step
                val high = kotlin.math.ceil(rawHigh / step) * step
                val span = (high - low).coerceAtLeast(step)
                fun chartY(value: Double): Float =
                    bottom - ((value - low) / span * (bottom - top)).toFloat()
                for (i in 0..4) {
                    val value = high - step * i
                    val y = chartY(value)
                    canvas.drawLine(left, y, right, y, grid)
                    val axisLabel = if (showRoi) String.format(Locale.US, "%.1f%%", value)
                        else if (step < 1.0) String.format(Locale.US, "%.1f", value)
                        else String.format(Locale.US, "%.0f", value)
                    canvas.drawText(axisLabel, 0f, y + dp(3), txt)
                }
                val zeroY = chartY(0.0)
                val zeroLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(145, 157, 168)
                    strokeWidth = dp(1).toFloat()
                }
                canvas.drawLine(left, zeroY, right, zeroY, zeroLine)
                val strokeColor = if ((values.lastOrNull() ?: 0.0) >= 0) accent else Color.rgb(230, 105, 101)
                val area = android.graphics.Path()
                val linePath = android.graphics.Path()
                // Include the zero-profit starting point so even a single settled day
                // produces a visible segment instead of a path containing only moveTo().
                val plottedValues = listOf(0.0) + values
                plottedValues.forEachIndexed { i, value ->
                    val x = left + (right - left) * i / (plottedValues.size - 1).toFloat()
                    val y = chartY(value)
                    if (i == 0) {
                        linePath.moveTo(x, y)
                        area.moveTo(x, zeroY)
                        area.lineTo(x, y)
                    } else {
                        linePath.lineTo(x, y)
                        area.lineTo(x, y)
                    }
                }
                area.lineTo(right, zeroY)
                area.close()
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = strokeColor
                    alpha = 58
                    style = Paint.Style.FILL
                }
                canvas.drawPath(area, fill)
                line.color = strokeColor
                canvas.drawPath(linePath, line)
                val firstPointDate = points.minOfOrNull { it.dayMillis }?.let { day ->
                    SimpleDateFormat("dd.MM.yyyy", Locale.US).format(Date(day))
                } ?: "—"
                canvas.drawText(firstPointDate, left, height - dp(4).toFloat(), txt)
                canvas.drawText("СЕЙЧАС", right - dp(38), height - dp(4).toFloat(), txt)
            }
        }
        box.addView(chart, LinearLayout.LayoutParams(-1, dp(170)))
    }

    private fun terminalBreakdown(parent: LinearLayout, title: String, rows: List<AnalyticsBreakdown>, limit: Int = 8, showAverageOdds: Boolean = false, borderless: Boolean = false) {
        val box = terminalSection(parent, title, borderless = borderless)
        if (showAverageOdds) {
            val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(2), 0, dp(4)) }
            header.addView(label("РЫНОК", 8, true, muted), LinearLayout.LayoutParams(0, -2, 1.5f))
            header.addView(label("СТАВКИ", 8, true, muted), LinearLayout.LayoutParams(0, -2, 0.8f))
            header.addView(label("СР.КЭФ", 8, true, muted).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(0, -2, 0.55f))
            header.addView(label("ROI", 8, true, muted).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(0, -2, 0.65f))
            header.addView(label("Руб", 8, true, muted).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(0, -2, 0.65f))
            box.addView(header)
        }
        if (rows.isEmpty()) {
            box.addView(label("Недостаточно рассчитанных данных.", 11, false, muted))
            return
        }
        rows.take(limit).forEachIndexed { index, item ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(5), 0, dp(5)) }
            row.addView(label((index + 1).toString() + ". " + item.label, 10, true, Color.WHITE), LinearLayout.LayoutParams(0, -2, 1.5f))
            row.addView(label(item.count.toString() + " · " + item.wins + "/" + item.losses, 9, false, muted).apply { typeface = Typeface.MONOSPACE }, LinearLayout.LayoutParams(0, -2, 0.8f))
            if (showAverageOdds) {
                row.addView(label(if (item.count > 0) String.format(Locale.US, "%.2f", item.averageOdds) else "—", 9, true, Color.WHITE).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE }, LinearLayout.LayoutParams(0, -2, 0.55f))
            }
            row.addView(label(if (item.count > 0) String.format(Locale.US, "%+.1f%%", item.roi) else "—", 9, true, when { item.count == 0 -> muted; item.roi > 0 -> accent; item.roi < 0 -> Color.rgb(210, 112, 108); else -> Color.WHITE }).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE }, LinearLayout.LayoutParams(0, -2, 0.7f))
            row.addView(label(fmt(item.profit), 9, true, if (item.profit >= 0) accent else Color.rgb(210, 112, 108)).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE }, LinearLayout.LayoutParams(0, -2, 0.65f))
            box.addView(row)
        }
    }

    private fun renderMarketProbabilityRoi(parent: LinearLayout, title: String, rows: List<JSONObject>, source: String) {
        val periodLabel = if (source == "TOP") "ПО ФАКТИЧЕСКИМ БУМАЖНЫМ СТАВКАМ" else "ПО ИСТОРИЧЕСКИМ КОТИРОВКАМ MELBET · 1 ЕДИНИЦА НА ПРОГНОЗ"
        val section = terminalSection(parent, title, periodLabel)
        val bandLabels = if (source == "TOP") listOf("60–69%", "70–79%", "80%+") else
            listOf("50–59%", "60–69%", "70–79%", "80%+")
        statsRoiMarketLabels.forEach { (marketKey, marketLabel) ->
            val marketRows = rows.filter { it.optString("market_key", it.optString("marketKey")) == marketKey }
            val total = StatsRoiAggregate()
            val bands = bandLabels.map { StatsRoiAggregate() }
            marketRows.forEach rowLoop@ { row ->
                val status = row.optString("status").uppercase(Locale.ROOT)
                if (status != "SETTLED" && status !in setOf("WON", "LOST", "PUSH")) return@rowLoop
                val odds = row.optDouble(if (source == "TOP") "odds" else "price", Double.NaN)
                if (!odds.isFinite() || odds <= 1.0) return@rowLoop
                val stake = if (source == "TOP") row.optDouble("stake", Double.NaN) else 1.0
                if (!stake.isFinite() || stake <= 0.0) return@rowLoop
                val profit = if (source == "TOP") when (status) {
                    "WON" -> stake * (odds - 1.0)
                    "LOST" -> -stake
                    "PUSH" -> 0.0
                    else -> 0.0
                } else row.optDouble("profit_units", Double.NaN)
                if (!profit.isFinite()) return@rowLoop
                total.count++
                total.turnover += stake
                total.profit += profit
                total.oddsTotal += odds
                total.oddsCount++
                when {
                    status == "WON" || (status == "SETTLED" && row.optString("result").equals("WIN", true)) -> total.wins++
                    status == "LOST" || (status == "SETTLED" && row.optString("result").equals("LOSS", true)) -> total.losses++
                    status == "PUSH" || (status == "SETTLED" && row.optString("result").equals("PUSH", true)) -> total.pushes++
                }
                val probability = row.optDouble(if (source == "TOP") "probability" else "model_probability", Double.NaN)
                val bandIndex = if (probability.isFinite()) StatsPredictionScope.confidenceBand(source, probability) else null
                if (bandIndex != null && bandIndex in bands.indices) {
                    val band = bands[bandIndex]
                    band.count++
                    band.turnover += stake
                    band.profit += profit
                    band.oddsTotal += odds
                    band.oddsCount++
                    when {
                        status == "WON" || (status == "SETTLED" && row.optString("result").equals("WIN", true)) -> band.wins++
                        status == "LOST" || (status == "SETTLED" && row.optString("result").equals("LOSS", true)) -> band.losses++
                        status == "PUSH" || (status == "SETTLED" && row.optString("result").equals("PUSH", true)) -> band.pushes++
                    }
                }
            }
            val marketCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9), dp(7), dp(9), dp(7))
                background = rounded(Color.rgb(13, 25, 41), 10)
            }
            val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            titleRow.addView(label(marketLabel, 10, true, Color.WHITE), LinearLayout.LayoutParams(0, -2, 1.2f))
            val totalRoi = if (total.turnover > 0.0) total.profit / total.turnover * 100.0 else Double.NaN
            titleRow.addView(label(
                if (totalRoi.isFinite()) String.format(Locale.US, "%+.2f%%", totalRoi) else "ROI —",
                11, true, when { !totalRoi.isFinite() -> muted; totalRoi > 0 -> accent; totalRoi < 0 -> Color.rgb(210, 112, 108); else -> Color.WHITE }
            ).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE })
            marketCard.addView(titleRow)
            marketCard.addView(label(
                "Рассчитано: ${total.count} · ср. кэф.: ${if (total.oddsCount > 0) String.format(Locale.US, "%.2f", total.oddsTotal / total.oddsCount) else "—"} · W/L/P: ${total.wins}/${total.losses}/${total.pushes}",
                9, false, muted
            ))
            val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(5), 0, dp(2)) }
            header.addView(label("ВЕРОЯТНОСТЬ", 8, true, muted), LinearLayout.LayoutParams(0, -2, 1f))
            header.addView(label("МАТЧИ", 8, true, muted).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(dp(43), -2))
            header.addView(label("СР.КЭФ", 8, true, muted).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(dp(55), -2))
            header.addView(label("ROI", 8, true, muted).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(dp(64), -2))
            marketCard.addView(header)
            bands.forEachIndexed { index, band ->
                val bandRoi = if (band.turnover > 0.0) band.profit / band.turnover * 100.0 else Double.NaN
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(3), 0, dp(3)) }
                row.addView(label(bandLabels[index], 9, true, Color.WHITE), LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(label(band.count.toString(), 9, false, muted).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE }, LinearLayout.LayoutParams(dp(43), -2))
                row.addView(label(if (band.oddsCount > 0) String.format(Locale.US, "%.2f", band.oddsTotal / band.oddsCount) else "—", 9, true, Color.WHITE).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE }, LinearLayout.LayoutParams(dp(55), -2))
                row.addView(label(if (bandRoi.isFinite()) String.format(Locale.US, "%+.2f%%", bandRoi) else "—", 9, true,
                    when { !bandRoi.isFinite() -> muted; bandRoi > 0 -> accent; bandRoi < 0 -> Color.rgb(210, 112, 108); else -> Color.WHITE }
                ).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE }, LinearLayout.LayoutParams(dp(64), -2))
                marketCard.addView(row)
            }
            section.addView(marketCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        }
    }

    private fun renderBetPerformanceStats(json: JSONObject) {
        val now = System.currentTimeMillis()
        // Keep the analytics cache key stable for the whole local calendar day.
        // Including bounds.first (which contains the current time down to milliseconds)
        // caused every render to invalidate a calculation that had just completed.
        val key = listOf(selectedStatsPeriod, selectedStatsSource,
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.format(Date(now))).joinToString("|")
        val cached = statsBetViewCache
        if (cached?.key != key) {
            if (!statsBetCalculationInProgress.get()) {
                requestStatsBetCalculation(key, bets, selectedStatsPeriod, selectedStatsSource, now)
            }
            // Keep the last complete report on screen while the new filter is calculated.
            // Replacing it with a short loading card changes the scroll content height abruptly.
            if (cached == null) {
                val loading = terminalSection(matchesContainer, "РАСЧЁТ АНАЛИТИКИ", "СБОР ДАННЫХ → ПРОВЕРКА → РАСЧЁТ")
                loading.addView(label("Рассчитываем показатели в фоновом режиме…", 12, true, Color.WHITE))
                loading.addView(label("История ставок не изменяется. Приложение остаётся отзывчивым.", 10, false, muted))
                return
            }
        }

        val controls = terminalSection(matchesContainer, "ФИЛЬТРЫ ОТЧЁТА", "ПЕРИОД / ИСТОЧНИК")
        statsFilterButtons.clear()
        // Keep the report source selector at the top; time periods follow beneath it.
        val sourceRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("TOP" to "ТОП", "ALL" to "ВСЕ").forEach { option ->
            val active = selectedStatsSource == option.first
            val button = TextView(this).apply {
                text = option.second; gravity = Gravity.CENTER; textSize = 10f; typeface = Typeface.MONOSPACE
                setPadding(dp(8), dp(10), dp(8), dp(10))
                styleStatsFilterButton(this, active)
                setOnClickListener { if (selectedStatsSource != option.first) changeStatsFilter { selectedStatsSource = option.first } }
            }
            statsFilterButtons["source:${option.first}"] = button
            sourceRow.addView(button, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
        }
        controls.addView(sourceRow)
        // Единый выбор рынков применяется и к архивной статистике ТОП, и к графикам/сводкам ниже.
        val savedChartMarketFilter = settingsPrefs
            .getStringSet("stats_chart_market_filter_keys", emptySet())
            .orEmpty()
            .toSet()
        val topStatsSection = if (selectedStatsSource == "TOP")
            renderTopFilterPerformanceStats(matchesContainer, now, savedChartMarketFilter) else null
        val periods = listOf(listOf("WEEK" to "7 ДН", "MONTH" to "1 МЕС", "QUARTER" to "3 МЕС"),
            listOf("HALF" to "6 МЕС", "YEAR" to "1 ГОД", "ALL" to "ВСЁ ВРЕМЯ"))
        periods.forEach { options ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            options.forEach { option ->
                val active = selectedStatsPeriod == option.first
                val button = TextView(this).apply {
                    text = option.second; gravity = Gravity.CENTER; textSize = 11f; typeface = Typeface.MONOSPACE
                    setPadding(dp(8), dp(10), dp(8), dp(10))
                    styleStatsFilterButton(this, active)
                    setOnClickListener { if (selectedStatsPeriod != option.first) changeStatsFilter { selectedStatsPeriod = option.first } }
                }
                statsFilterButtons["period:${option.first}"] = button
                row.addView(button, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
            }
            controls.addView(row)
        }

        val chartMarketRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(2))
        }
        addText(chartMarketRow, "РЫНКИ СТАТИСТИКИ", 9, true, muted)
        val chartMarketButton = TextView(this).apply {
            text = if (savedChartMarketFilter.isEmpty()) "Все рынки" else "Выбрано: ${savedChartMarketFilter.size}"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setTextColor(if (savedChartMarketFilter.isEmpty()) muted else Color.rgb(28, 31, 36))
            background = if (savedChartMarketFilter.isEmpty()) rounded(surface, 14)
                else GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.rgb(244, 211, 145), Color.rgb(196, 151, 76))).apply {
                    cornerRadius = dp(14).toFloat()
                }
            setOnClickListener {
                val keys = statsRoiMarketLabels.keys.toList()
                val draft = savedChartMarketFilter.toMutableSet()
                val labels = keys.map { statsRoiMarketLabels[it] ?: it }.toTypedArray()
                val checked = keys.map { it in draft }.toBooleanArray()
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Рынки графика")
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        if (isChecked) draft.add(keys[which]) else draft.remove(keys[which])
                    }
                    .setPositiveButton("Применить") { _, _ ->
                        val previousScrollY = mainScrollView.scrollY
                        settingsPrefs.edit().putStringSet("stats_chart_market_filter_keys", draft.toSet()).apply()
                        headerFinancialsDirty = true
                        renderedKey = null
                        animateContentRefresh {
                            render()
                            mainScrollView.post { mainScrollView.scrollTo(0, previousScrollY) }
                        }
                    }
                    .setNeutralButton("Все рынки") { _, _ ->
                        val previousScrollY = mainScrollView.scrollY
                        settingsPrefs.edit().putStringSet("stats_chart_market_filter_keys", emptySet()).apply()
                        headerFinancialsDirty = true
                        renderedKey = null
                        animateContentRefresh {
                            render()
                            mainScrollView.post { mainScrollView.scrollTo(0, previousScrollY) }
                        }
                    }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
        }
        chartMarketRow.addView(chartMarketButton, LinearLayout.LayoutParams(-2, -2).apply {
            setMargins(dp(10), 0, 0, 0)
        })
        controls.addView(chartMarketRow)

        val report = cached!!.current
        if (selectedStatsSource == "TOP") statsBetCalculationError?.let { code ->
            val warning = terminalSection(matchesContainer, "ПРЕДУПРЕЖДЕНИЕ О ДАННЫХ")
            warning.addView(label("Расчёт завершён с ошибкой: " + code + ". Проверьте исходную историю.", 11, true, gold))
        }
        val periodBounds = statsPeriodBounds(selectedStatsPeriod, now)
        if (selectedStatsSource == "ALL") {
            // ALL is based on the settled archive of the eight prediction markets,
            // never on saved paper bets. TOP retains its existing AI_MANUAL calculation.
            val roiData = json.optJSONObject("marketRoi")
            val periodReport = roiData?.optJSONObject("periods")?.optJSONObject(selectedStatsPeriod)
            val settledCount = periodReport?.optInt("settled", 0) ?: 0
            val roi = periodReport?.optDouble("roi", Double.NaN) ?: Double.NaN
            val averageOdds = periodReport?.optDouble("averageOdds", Double.NaN) ?: Double.NaN
            val roiColor = when {
                roi.isFinite() && roi > 0.0 -> accent
                roi.isFinite() && roi < 0.0 -> Color.rgb(210, 112, 108)
                else -> Color.WHITE
            }
            val summaryCard = terminalSection(matchesContainer, "ДОХОДНОСТЬ И СРЕДНИЙ КЭФФИЦИЕНТ")
            val metricsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val roiMetric = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            roiMetric.addView(label("ROI", 9, true, muted))
            roiMetric.addView(label(
                if (settledCount > 0 && roi.isFinite()) String.format(Locale.US, "%.2f%%", roi) else "—",
                25, true, roiColor
            ).apply { typeface = Typeface.create("monospace", Typeface.BOLD) })
            metricsRow.addView(roiMetric, LinearLayout.LayoutParams(0, -2, 1f))
            val oddsMetric = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            oddsMetric.addView(label("СРЕДНИЙ КОЭФФИЦИЕНТ", 9, true, muted))
            oddsMetric.addView(label(
                if (settledCount > 0 && averageOdds.isFinite() && averageOdds > 0.0)
                    String.format(Locale.US, "%.2f", averageOdds) else "—",
                25, true, Color.WHITE
            ).apply { typeface = Typeface.create("monospace", Typeface.BOLD) })
            metricsRow.addView(oddsMetric, LinearLayout.LayoutParams(0, -2, 1f))
            summaryCard.addView(metricsRow)
            val countsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            terminalMetric(countsRow, "РАССЧИТАНО", settledCount.toString(), Color.WHITE)
            terminalMetric(countsRow, "ПОБЕДЫ", (periodReport?.optInt("wins", 0) ?: 0).toString(), accent)
            terminalMetric(countsRow, "ПОРАЖЕНИЯ", (periodReport?.optInt("losses", 0) ?: 0).toString(), Color.rgb(210, 112, 108))
            terminalMetric(countsRow, "ВОЗВРАТЫ", (periodReport?.optInt("pushes", 0) ?: 0).toString(), Color.WHITE)
            summaryCard.addView(countsRow)
            summaryCard.addView(label(
                "Все восемь рынков общей сводки · вероятность модели от 50% · только исторические коэффициенты MelBet · 1 условная единица на прогноз. Прогнозы без исторической котировки в ROI не входят.",
                9, false, muted
            ))
            if (roiData == null) {
                summaryCard.addView(label("Архив исторических коэффициентов пока недоступен. Текущие коэффициенты вместо исторических не используются.", 9, true, gold))
            }
            val roiRows = mutableListOf<JSONObject>()
            val archivedRows = roiData?.optJSONArray("records") ?: JSONArray()
            for (index in 0 until archivedRows.length()) {
                val row = archivedRows.optJSONObject(index) ?: continue
                val day = StatsPredictionScope.matchDateMillis(row.optString("kickoff_utc")) ?: continue
                if (day !in periodBounds.first..periodBounds.second) continue
                if (!row.optString("bookmaker").equals("MELBET", true)) continue
                if (!row.optString("status").equals("SETTLED", true)) continue
                roiRows.add(row)
            }
            // Build the ALL-filter equity curve from the same settled historical MelBet
            // records and eligibility rules used by the market ROI breakdown below.
            val dailyRoiTotals = sortedMapOf<Long, Pair<Double, Double>>()
            roiRows.forEach { row ->
                val marketKey = row.optString("market_key")
                if (savedChartMarketFilter.isNotEmpty() && marketKey !in savedChartMarketFilter) return@forEach
                val probability = row.optDouble("model_probability", Double.NaN)
                val price = row.optDouble("price", Double.NaN)
                val profitUnits = row.optDouble("profit_units", Double.NaN)
                val day = StatsPredictionScope.matchDateMillis(row.optString("kickoff_utc"))
                if (day != null && StatsPredictionScope.confidenceBand("ALL", probability) != null &&
                    price.isFinite() && price > 1.0 && profitUnits.isFinite()) {
                    val previous = dailyRoiTotals[day] ?: (0.0 to 0.0)
                    dailyRoiTotals[day] = (previous.first + profitUnits) to (previous.second + 1.0)
                }
            }
            addTerminalEquityChart(matchesContainer,
                dailyRoiTotals.map { (day, totals) -> AnalyticsPoint(day, totals.first, totals.second) },
                showRoi = true)
            renderMarketProbabilityRoi(matchesContainer, "ROI ПО РЫНКАМ И ВЕРОЯТНОСТЯМ", roiRows, "ALL")
        } else {
            val summaryReport = topFilteredAnalyticsReport(selectedStatsPeriod, now)
            val summaryOverall = summaryReport.overall
            val hero = topStatsSection ?: matchesContainer
            val pnlColor = if (summaryOverall.profit >= 0) accent else Color.rgb(210, 112, 108)
            hero.addView(label((if (summaryOverall.profit > 0) "+" else "") + fmt(summaryOverall.profit), 29, true, pnlColor).apply { typeface = Typeface.create("monospace", Typeface.BOLD) })
            hero.addView(label("ЧИСТАЯ ПРИБЫЛЬ / УБЫТОК", 9, true, muted).apply { typeface = Typeface.MONOSPACE })
            val heroRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            terminalMetric(heroRow, "ROI · ДОХОДНОСТЬ", String.format(Locale.US, "%.2f%%", summaryOverall.roi), pnlColor)
            terminalMetric(heroRow, "ДОЛЯ ПОБЕД", String.format(Locale.US, "%.1f%%", summaryOverall.winRate), Color.WHITE)
            terminalMetric(heroRow, "РАССЧИТАНО", summaryOverall.settled.toString(), Color.WHITE)
            hero.addView(heroRow)
            // Reuse the exact TOP-eligible, period-scoped and market-filtered snapshot
            // used by the overall result so pending counts cannot drift from turnover.
            val pendingSummary = BetAnalyticsCalculator.summarizePendingTop(
                topFilteredAnalyticsRecords(selectedStatsPeriod, now),
                periodBounds.first,
                periodBounds.second
            )
            val second = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            terminalMetric(second, "В ОБОРОТЕ", fmt(pendingSummary.stake), Color.WHITE)
            terminalMetric(second, "СРЕДНИЙ КЭФ.", if (summaryOverall.averageOdds > 0) String.format(Locale.US, "%.2f", summaryOverall.averageOdds) else "—", Color.WHITE)
            terminalMetric(second, "ОТКРЫТЫЕ СТАВКИ", pendingSummary.count.toString(), gold)
            hero.addView(second)
            val pendingPotential = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            terminalMetric(pendingPotential, "ВОЗМОЖНАЯ ВЫПЛАТА", if (pendingSummary.count > 0) fmt(pendingSummary.payout) else "—", accent)
            terminalMetric(pendingPotential, "ВОЗМОЖНАЯ ЧИСТАЯ ПРИБЫЛЬ", if (pendingSummary.count > 0) fmt(pendingSummary.netProfit) else "—", accent)
            hero.addView(pendingPotential)
            hero.addView(label("Открытые ставки и возможная выплата рассчитаны за выбранный период по тем же правилам отбора, что и статистика ТОП.", 9, false, muted))
            val bankRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            terminalMetric(bankRow, "СРЕДНЯЯ СТАВКА", if (summaryOverall.averageStake > 0) fmt(summaryOverall.averageStake) else "—", Color.WHITE)
            terminalMetric(bankRow, "ТЕКУЩАЯ СЕРИЯ", summaryReport.currentStreak, Color.WHITE)
            hero.addView(bankRow)
            val streakRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            terminalMetric(streakRow, "ЛУЧШАЯ СЕРИЯ ПОБЕД", summaryReport.longestWinStreak.toString(), accent)
            terminalMetric(streakRow, "ХУДШАЯ СЕРИЯ ПОРАЖЕНИЙ", summaryReport.longestLossStreak.toString(), Color.rgb(210, 112, 108))
            hero.addView(streakRow)

            // The chart is derived from the exact same validated, deduplicated TOP
            // snapshot as the headline ROI. This prevents quality/date/source rules
            // from drifting between the chart and the reported settled count.
            val chartTopDaily = summaryOverall.points.associate {
                it.dayMillis to (it.profit to it.turnover)
            }.toSortedMap()
            addTerminalEquityChart(topStatsSection ?: matchesContainer,
                chartTopDaily.map { (day, totals) -> AnalyticsPoint(day, totals.first, totals.second) },
                borderless = true)
package app.uniclipboard.engine.lsposed

import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Standalone native Android settings screen for UniClipboard-LSPosed (`Unic LSP`).
 *
 * Launched from:
 * 1. LSPosed Manager module settings gear (`de.robv.android.xposed.category.MODULE_SETTINGS`)
 * 2. Android launcher long-press App Shortcut (`app.uniclipboard.engine.action.LSP_SETTINGS`)
 *
 * Uses pure Android SDK widgets with zero React Native / upstream UI edits so upstream merges
 * never conflict. All toggles persist via [LspConfigStore] (`:sync` provider) and hot-reload
 * immediately in both `:sync` and `system_server`.
 */
class LspSettingsActivity : Activity() {

  private val ioExecutor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "UnicLspSettingsIO").apply { isDaemon = true }
  }
  private val mainHandler = Handler(Looper.getMainLooper())

  private var isBinding = false
  private var isDarkTheme = false

  private lateinit var statusDotView: View
  private lateinit var statusTitleView: TextView
  private lateinit var statusDetailView: TextView
  private lateinit var refreshButton: TextView

  private lateinit var switchSuppressPasteToast: Switch
  private lateinit var switchScreenshotAutoCopy: Switch
  private lateinit var switchLockscreenSync: Switch
  private lateinit var switchScreenOffMulticast: Switch

  private val delayedPingRead = Runnable { loadConfig(pingHook = false) }

  private data class Palette(
    val pageBg: Int,
    val cardBg: Int,
    val cardStroke: Int,
    val divider: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val accent: Int,
    val accentBg: Int,
    val okColor: Int,
    val warnColor: Int,
  )

  private lateinit var palette: Palette

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    val nightMask = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    isDarkTheme = nightMask == Configuration.UI_MODE_NIGHT_YES
    palette = if (isDarkTheme) {
      Palette(
        pageBg = Color.parseColor("#0F1115"),
        cardBg = Color.parseColor("#181C23"),
        cardStroke = Color.parseColor("#262C36"),
        divider = Color.parseColor("#232933"),
        textPrimary = Color.parseColor("#F3F4F6"),
        textSecondary = Color.parseColor("#9CA3AF"),
        accent = Color.parseColor("#60A5FA"),
        accentBg = Color.parseColor("#1E293B"),
        okColor = Color.parseColor("#22C55E"),
        warnColor = Color.parseColor("#F59E0B"),
      )
    } else {
      Palette(
        pageBg = Color.parseColor("#F3F5F8"),
        cardBg = Color.parseColor("#FFFFFF"),
        cardStroke = Color.parseColor("#E5E7EB"),
        divider = Color.parseColor("#EEF0F4"),
        textPrimary = Color.parseColor("#111827"),
        textSecondary = Color.parseColor("#6B7280"),
        accent = Color.parseColor("#2563EB"),
        accentBg = Color.parseColor("#EFF6FF"),
        okColor = Color.parseColor("#16A34A"),
        warnColor = Color.parseColor("#D97706"),
      )
    }

    configureSystemBars()
    setContentView(buildContentView())
  }

  override fun onResume() {
    super.onResume()
    loadConfig(pingHook = true)
  }

  override fun onDestroy() {
    mainHandler.removeCallbacks(delayedPingRead)
    ioExecutor.shutdownNow()
    super.onDestroy()
  }

  private fun configureSystemBars() {
    @Suppress("DEPRECATION")
    window.statusBarColor = palette.pageBg
    @Suppress("DEPRECATION")
    window.navigationBarColor = palette.pageBg

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      window.decorView.post {
        val controller = window.insetsController ?: return@post
        val lightFlags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
          WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        controller.setSystemBarsAppearance(if (isDarkTheme) 0 else lightFlags, lightFlags)
      }
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isDarkTheme) {
      @Suppress("DEPRECATION")
      window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
        View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
    }
  }

  private fun buildContentView(): View {
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(palette.pageBg)
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.MATCH_PARENT,
      )
    }

    val basePadH = dp(16)
    val basePadV = dp(12)
    root.setPadding(basePadH, basePadV, basePadH, basePadV)
    root.setOnApplyWindowInsetsListener { v, insets ->
      val topInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        insets.getInsets(WindowInsets.Type.systemBars()).top
      } else {
        @Suppress("DEPRECATION")
        insets.systemWindowInsetTop
      }
      val bottomInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        insets.getInsets(WindowInsets.Type.systemBars()).bottom
      } else {
        @Suppress("DEPRECATION")
        insets.systemWindowInsetBottom
      }
      v.setPadding(basePadH, basePadV + topInset, basePadH, basePadV + bottomInset)
      insets
    }

    // Header bar
    val header = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      ).apply { bottomMargin = dp(14) }
    }

    val backBtn = TextView(this).apply {
      text = "←"
      setTextColor(palette.textPrimary)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
      setPadding(dp(6), dp(6), dp(12), dp(6))
      setOnClickListener { finish() }
    }
    header.addView(backBtn)

    val titleView = TextView(this).apply {
      text = "Unic LSP 增强设置"
      setTextColor(palette.textPrimary)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
      setTypeface(typeface, Typeface.BOLD)
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    header.addView(titleView)

    refreshButton = TextView(this).apply {
      text = "刷新状态"
      setTextColor(palette.accent)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
      setTypeface(typeface, Typeface.BOLD)
      background = roundedRect(palette.accentBg, dp(16), Color.TRANSPARENT)
      setPadding(dp(12), dp(6), dp(12), dp(6))
      setOnClickListener {
        loadConfig(pingHook = true)
        Toast.makeText(this@LspSettingsActivity, "正在检测 LSPosed Hook 状态…", Toast.LENGTH_SHORT).show()
      }
    }
    header.addView(refreshButton)
    root.addView(header)

    val scroll = ScrollView(this).apply {
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        0,
        1f,
      )
      isVerticalScrollBarEnabled = false
    }

    val content = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      )
    }

    // 1. Live Hook Status Card
    content.addView(buildStatusCard())

    // 2. Switches Section Label
    content.addView(
      TextView(this).apply {
        text = "功能开关"
        setTextColor(palette.textSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(typeface, Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.MATCH_PARENT,
          LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
          topMargin = dp(18)
          bottomMargin = dp(8)
          leftMargin = dp(4)
        }
      },
    )

    // 3. Switches Card
    val switchCard = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = roundedRect(palette.cardBg, dp(16), palette.cardStroke)
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      )
    }

    switchSuppressPasteToast = addSwitchRow(
      container = switchCard,
      title = "屏蔽系统「已粘贴剪贴板」提示",
      subtitle = "隐藏 Unic 后台读取剪贴板时触发的系统 Toast 提示消息",
      key = LspConfigStore.KEY_SUPPRESS_PASTE_TOAST,
      addDivider = true,
    )
    switchScreenshotAutoCopy = addSwitchRow(
      container = switchCard,
      title = "截屏自动复制到剪贴板并同步",
      subtitle = "系统完成截屏后自动写入剪贴板，支持跨设备同步与直接粘贴",
      key = LspConfigStore.KEY_SCREENSHOT_AUTO_COPY,
      addDivider = true,
    )
    switchLockscreenSync = addSwitchRow(
      container = switchCard,
      title = "锁屏状态下允许后台剪贴板同步",
      subtitle = "仅放行 Unic 自身在锁屏期间读写剪贴板；关闭后解锁仍支持后台同步",
      key = LspConfigStore.KEY_LOCKSCREEN_SYNC,
      addDivider = true,
    )
    switchScreenOffMulticast = addSwitchRow(
      container = switchCard,
      title = "息屏自动释放 MulticastLock 省电",
      subtitle = "灭屏期间自动释放组播锁降低待机耗电，亮屏后自动恢复发现",
      key = LspConfigStore.KEY_SCREEN_OFF_RELEASE_MULTICAST,
      addDivider = false,
    )
    content.addView(switchCard)

    // 4. Footer Note
    content.addView(
      TextView(this).apply {
        text = "说明：所有开关均通过本机受保护通道实时热生效，无需重启手机或应用；桌面长按 Unic 图标或点击 LSPosed 模块右侧齿轮均可随时进入此页面。"
        setTextColor(palette.textSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setLineSpacing(dp(3).toFloat(), 1f)
        layoutParams = LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.MATCH_PARENT,
          LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
          topMargin = dp(14)
          bottomMargin = dp(20)
          leftMargin = dp(4)
          rightMargin = dp(4)
        }
      },
    )

    scroll.addView(content)
    root.addView(scroll)
    return root
  }

  private fun buildStatusCard(): View {
    val card = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      background = roundedRect(palette.cardBg, dp(16), palette.cardStroke)
      setPadding(dp(16), dp(14), dp(16), dp(14))
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      )
    }

    statusDotView = View(this).apply {
      background = circleDrawable(palette.warnColor)
      layoutParams = LinearLayout.LayoutParams(dp(11), dp(11)).apply {
        rightMargin = dp(12)
      }
    }
    card.addView(statusDotView)

    val textCol = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }

    statusTitleView = TextView(this).apply {
      text = "正在检测 LSPosed 模块状态…"
      setTextColor(palette.textPrimary)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
      setTypeface(typeface, Typeface.BOLD)
    }
    textCol.addView(statusTitleView)

    statusDetailView = TextView(this).apply {
      text = "正在与 system_server 通信校验钩子状态"
      setTextColor(palette.textSecondary)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = dp(3) }
    }
    textCol.addView(statusDetailView)

    card.addView(textCol)
    return card
  }

  private fun addSwitchRow(
    container: LinearLayout,
    title: String,
    subtitle: String,
    key: String,
    addDivider: Boolean,
  ): Switch {
    val row = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(16), dp(14), dp(14), dp(14))
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      )
    }

    val textCol = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        rightMargin = dp(12)
      }
    }

    val titleTv = TextView(this).apply {
      text = title
      setTextColor(palette.textPrimary)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
      setTypeface(typeface, Typeface.BOLD)
    }
    textCol.addView(titleTv)

    val subTv = TextView(this).apply {
      text = subtitle
      setTextColor(palette.textSecondary)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
      setLineSpacing(dp(2).toFloat(), 1f)
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = dp(3) }
    }
    textCol.addView(subTv)

    val sw = Switch(this).apply {
      isChecked = true
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val checkedStates = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(
          checkedStates,
          intArrayOf(
            palette.accent,
            if (isDarkTheme) Color.parseColor("#CBD5E1") else Color.parseColor("#F9FAFB"),
          ),
        )
        trackTintList = ColorStateList(
          checkedStates,
          intArrayOf(
            Color.argb(115, Color.red(palette.accent), Color.green(palette.accent), Color.blue(palette.accent)),
            if (isDarkTheme) Color.parseColor("#374151") else Color.parseColor("#CBD5E1"),
          ),
        )
      }
      setOnCheckedChangeListener { _, isChecked ->
        if (isBinding) return@setOnCheckedChangeListener
        saveToggle(key, isChecked)
      }
    }

    row.setOnClickListener { sw.toggle() }
    row.addView(textCol)
    row.addView(sw)
    container.addView(row)

    if (addDivider) {
      val div = View(this).apply {
        setBackgroundColor(palette.divider)
        layoutParams = LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.MATCH_PARENT,
          dp(1),
        ).apply {
          leftMargin = dp(16)
          rightMargin = dp(16)
        }
      }
      container.addView(div)
    }

    return sw
  }

  private fun loadConfig(pingHook: Boolean) {
    ioExecutor.execute {
      val cfg = LspConfigStore.fetchViaProvider(applicationContext)
      if (pingHook) {
        LspConfigStore.pingHookViaProvider(applicationContext)
      }
      mainHandler.post {
        if (isFinishing || isDestroyed) return@post
        bindConfig(cfg)
        if (pingHook) {
          mainHandler.removeCallbacks(delayedPingRead)
          mainHandler.postDelayed(delayedPingRead, 280L)
        }
      }
    }
  }

  private fun saveToggle(key: String, value: Boolean) {
    ioExecutor.execute {
      val updated = LspConfigStore.updateViaProvider(applicationContext, key, value)
      mainHandler.post {
        if (isFinishing || isDestroyed) return@post
        bindConfig(updated)
        // Re-read shortly after notifyChange so hook heartbeat timestamp refreshes
        mainHandler.removeCallbacks(delayedPingRead)
        mainHandler.postDelayed(delayedPingRead, 280L)
      }
    }
  }

  private fun bindConfig(cfg: LspConfig) {
    isBinding = true
    try {
      switchSuppressPasteToast.isChecked = cfg.suppressPasteToast
      switchScreenshotAutoCopy.isChecked = cfg.screenshotAutoCopy
      switchLockscreenSync.isChecked = cfg.lockscreenSync
      switchScreenOffMulticast.isChecked = cfg.screenOffReleaseMulticast
    } finally {
      isBinding = false
    }

    if (cfg.hookActive) {
      statusDotView.background = circleDrawable(palette.okColor)
      statusTitleView.text = if (cfg.hookCount > 0) {
        "LSPosed Hook 运行中（已挂载 ${cfg.hookCount} 个系统钩子）"
      } else {
        "LSPosed Hook 运行中"
      }
      val seenText = if (cfg.hookLastSeenMs > 0L) {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        "最近热同步：${fmt.format(Date(cfg.hookLastSeenMs))} · 配置修改即时生效"
      } else {
        "已连接 system_server · 配置修改即时生效"
      }
      statusDetailView.text = seenText
    } else {
      statusDotView.background = circleDrawable(palette.warnColor)
      statusTitleView.text = "未检测到 system_server Hook 响应"
      statusDetailView.text = "请在 LSPosed 管理器中启用模块、勾选「系统框架」并重启设备；开关配置仍会保存待生效"
    }
  }

  private fun roundedRect(fillColor: Int, radiusPx: Int, strokeColor: Int): GradientDrawable =
    GradientDrawable().apply {
      shape = GradientDrawable.RECTANGLE
      cornerRadius = radiusPx.toFloat()
      setColor(fillColor)
      if (strokeColor != Color.TRANSPARENT) {
        setStroke(dp(1), strokeColor)
      }
    }

  private fun circleDrawable(fillColor: Int): GradientDrawable =
    GradientDrawable().apply {
      shape = GradientDrawable.OVAL
      setColor(fillColor)
    }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(
      TypedValue.COMPLEX_UNIT_DIP,
      value.toFloat(),
      resources.displayMetrics,
    ).toInt()
}

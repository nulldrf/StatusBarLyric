/*
 * StatusBarLyric
 * Copyright (C) 2021-2022 fkj@fkj233.cn
 * https://github.com/Block-Network/StatusBarLyric
 *
 * This software is free opensource software: you can redistribute it
 * and/or modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either
 * version 3 of the License, or any later version and our eula as
 * published by Block-Network contributors.
 *
 * This software is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * and eula along with this software.  If not, see
 * <https://www.gnu.org/licenses/>
 * <https://github.com/Block-Network/StatusBarLyric/blob/main/LICENSE>.
 */

package statusbar.lyric.hook.module

import android.annotation.SuppressLint
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.PowerManager
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Point
import android.graphics.PorterDuff
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Parcel
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.toColorInt
import androidx.core.util.Consumer
import com.hchen.superlyricapi.LyricListener
import com.hchen.superlyricapi.LyricView
import com.hchen.superlyricapi.SessionSnapshot
import com.hchen.superlyricapi.SuperLyric
import com.hchen.superlyricapi.model.Stop
import io.github.kyuubiran.ezxhelper.core.finder.ConstructorFinder.`-Static`.constructorFinder
import io.github.kyuubiran.ezxhelper.core.finder.MethodFinder.`-Static`.methodFinder
import io.github.kyuubiran.ezxhelper.core.helper.ObjectHelper.`-Static`.objectHelper
import io.github.kyuubiran.ezxhelper.core.util.ClassUtil.loadClassOrNull
import io.github.kyuubiran.ezxhelper.xposed.EzXposed
import io.github.kyuubiran.ezxhelper.xposed.EzXposed.moduleRes
import io.github.kyuubiran.ezxhelper.xposed.dsl.HookFactory
import io.github.kyuubiran.ezxhelper.xposed.dsl.HookFactory.`-Static`.createHook
import statusbar.lyric.R
import statusbar.lyric.config.XposedOwnSP
import statusbar.lyric.config.XposedOwnSP.config
import statusbar.lyric.hook.BaseHook
import statusbar.lyric.hook.module.xiaomi.FocusNotifyController
import statusbar.lyric.hook.module.xiaomi.XiaomiHooks
import statusbar.lyric.tools.BlurTools.cornerRadius
import statusbar.lyric.tools.BlurTools.setBackgroundBlur
import statusbar.lyric.tools.LogTools.log
import statusbar.lyric.tools.LyricScrollPlan
import statusbar.lyric.tools.LyricTempoTracker
import statusbar.lyric.tools.LyricViewTools
import statusbar.lyric.tools.LyricViewTools.cancelAnimation
import statusbar.lyric.tools.LyricViewTools.hideView
import statusbar.lyric.tools.LyricViewTools.randomAnima
import statusbar.lyric.tools.LyricViewTools.showView
import statusbar.lyric.tools.WordTiming
import statusbar.lyric.tools.Tools.base64ToBitmap
import statusbar.lyric.tools.Tools.callMethod
import statusbar.lyric.tools.Tools.existField
import statusbar.lyric.tools.Tools.getObjectField
import statusbar.lyric.tools.Tools.getObjectFieldIfExist
import statusbar.lyric.tools.Tools.getObjectOrNullAs
import statusbar.lyric.tools.Tools.goMainThread
import statusbar.lyric.tools.Tools.ifNotNull
import statusbar.lyric.tools.Tools.isLandscape
import statusbar.lyric.tools.Tools.isNot
import statusbar.lyric.tools.Tools.isNotNull
import statusbar.lyric.tools.Tools.isTargetView
import statusbar.lyric.tools.Tools.observableChange
import statusbar.lyric.tools.Tools.shell
import statusbar.lyric.tools.XiaomiUtils.isHyperOS
import statusbar.lyric.view.LyricSwitchView
import statusbar.lyric.view.TitleDialog
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

class SystemUILyric : BaseHook() {
    private val context: Context by lazy { EzXposed.appContext }

    private var lastLyric: String = ""
    private var lastColor: Int by observableChange(Color.WHITE) { oldValue, newValue ->
        if (oldValue == newValue) return@observableChange
        "Changing Color: $newValue".log()
        goMainThread {
            if (config.lyricColor.isEmpty() && config.lyricGradientColor.isEmpty()) {
                lyricView.setTextColor(newValue)
            }
            if (config.iconColor.isEmpty()) {
                iconView.setColorFilter(newValue, PorterDuff.Mode.SRC_IN)
            }
        }
    }
    private var title: String by observableChange("") { _, newValue ->
        if (!config.titleShowWithSameLyric && lastLyric == newValue) return@observableChange
        goMainThread {
            titleDialog.apply {
                if (newValue.isEmpty()) {
                    hideTitle()
                } else {
                    showTitle(newValue.trim())
                }
            }
        }
    }
    private var lastBase64Icon: String by observableChange("") { _, newValue ->
        goMainThread {
            base64ToBitmap(newValue).isNotNull {
                iconView.showView()
                iconView.setImageBitmap(it)
            }.isNot {
                iconView.hideView()
            }
            "Changing Icon".log()
        }
    }
    private var canLoad: Boolean = true
    private var isScreenLocked: Boolean = false
    private var iconSwitch: Boolean = config.iconSwitch

    @Volatile
    var isMusicPlaying: Boolean = false

    @Volatile
    var isHiding: Boolean = false
    private var isRandomAnima: Boolean = false
    private var autoHideController: Any? = null
    private val isReady: Boolean get() = this@SystemUILyric::clockView.isInitialized

    private var theoreticalWidth: Int = 0
    private var point: Point = Point(0, 0)

    private fun String.toColorIntOrNull(): Int? = runCatching { trim().toColorInt() }.getOrNull()

    private fun parseColors(raw: String): List<Int> =
        raw.split(",").mapNotNull { part ->
            val t = part.trim()
            if (t.isEmpty()) null else t.toColorIntOrNull()
        }

    private val displayMetrics: DisplayMetrics by lazy { context.resources.displayMetrics }
    private val displayWidth: Int by lazy { displayMetrics.widthPixels }
    private val displayHeight: Int by lazy { displayMetrics.heightPixels }


    private lateinit var clockView: TextView
    private lateinit var targetView: ViewGroup


    private val lyricView: LyricSwitchView by lazy {
        object : LyricSwitchView(context) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (config.lyricGradientColor.isNotEmpty()) {
                    val colors = parseColors(config.lyricGradientColor)
                    when {
                        colors.isEmpty() -> {
                            setLinearGradient(null)
                            setTextColor(Color.WHITE)
                        }
                        colors.size < 2 -> {
                            setLinearGradient(null)
                            setTextColor(colors[0])
                        }
                        else -> {
                            val textShader = LinearGradient(
                                0f, 0f, width.toFloat().coerceAtLeast(1f),
                                0f, colors.toIntArray(), null, Shader.TileMode.CLAMP
                            )
                            setLinearGradient(textShader)
                        }
                    }
                }
            }
        }.apply {
            if (!isReady) return@apply
            setTypeface(clockView.typeface)
            setSingleLine(true)
            setMaxLines(1)
        }
    }
    private val iconView: ImageView by lazy {
        ImageView(context).apply {
            visibility = View.GONE
        }
    }
    private val lyricLayout: LinearLayout by lazy {
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            addView(iconView)
            addView(lyricView)
            visibility = View.GONE
        }
    }
    private val titleDialog by lazy {
        TitleDialog(context)
    }

    //////////////////////////////Hook//////////////////////////////////////
    private var defaultDisplay: Any? = null
    private var centralSurfacesImpl: Any? = null
    private var notificationIconArea: View? = null
    private var statusBatteryContainer: View? = null

    @SuppressLint("DiscouragedApi", "NewApi")
    override fun init() {
        "Initializing Hook".log()
        statusbar.lyric.hook.MainHook.onApplicationContextReady { appContext ->
            registerSuperLyric(appContext.applicationContext ?: appContext)
        }

        loadClassOrNull(config.textViewClassName).isNotNull {
            TextView::class.java.methodFinder().filterByName("onLayout").single()
                .createHook {
                    after { hookParam ->
                        if (!canLoad) return@after

                        val view = (hookParam.thisObject as View)
                        if (view.isTargetView()) {
                            clockView = view as TextView
                            targetView = (clockView.parent as LinearLayout).apply {
                                gravity = Gravity.CENTER
                            }
                            canLoad = false
                            lyricInit()
                        }
                    }
                }

            View::class.java.methodFinder().filterByName("onDetachedFromWindow").single()
                .createHook {
                    after { hookParam ->
                        val view = (hookParam.thisObject as View)
                        if (isReady && view === clockView) {
                            "Running onDetachedFromWindow".log()
                            statusbar.lyric.tools.Tools.resetTargetViewIndex()
                            statusBatteryContainer = null
                            canLoad = true
                            updateLyricState(showLyric = false, showFocus = false)
                        }
                    }
                }

            View::class.java.methodFinder().filterByName("setVisibility").single()
                .createHook {
                    before { param ->
                        val view = param.thisObject as View
                        val existing = statusBatteryContainer
                        if (existing != null && !existing.isAttachedToWindow) {
                            statusBatteryContainer = null
                        }
                        if (statusBatteryContainer.isNotNull()) {
                            if (statusBatteryContainer != view) return@before
                            if (!isMusicPlaying) return@before

                            val visibility = param.args[0] == View.VISIBLE
                            if (visibility) {
                                updateLyricState()
                            } else {
                                updateLyricState(showLyric = false)
                            }
                        } else if (view.id != View.NO_ID && (!isReady || view.rootView === clockView.rootView)) {
                            val idName =
                                runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
                            if (idName.isNotNull() && idName == "system_icons") {
                                statusBatteryContainer = view
                            }
                        }
                    }
                }
        }.isNot {
            moduleRes.getString(R.string.load_class_empty).log()
            return
        }

        if (config.limitVisibilityChange) {
            runCatching { moduleRes.getString(R.string.limit_visibility_change).log() }
            View::class.java.methodFinder().filterByName("setVisibility").single().createHook {
                before { hookParam ->
                    if (isReady && isMusicPlaying && !isHiding && !isScreenLocked && lyricLayout.visibility == View.VISIBLE) {
                        if (hookParam.args[0] == View.VISIBLE) {
                            val view = hookParam.thisObject as View
                            if (
                                (clockView == view && config.hideTime) ||
                                (notificationIconArea == view && config.hideNotificationIcon) ||
                                (XiaomiHooks.getCarrierLabel() == view && config.hideCarrier) ||
                                (XiaomiHooks.getMiuiNetworkSpeedView() == view && config.mMiuiHideNetworkSpeed) ||
                                (XiaomiHooks.getPadClockView() == view && config.hideTime)
                            ) {
                                hookParam.args[0] = View.GONE
                            }
                        }
                    }
                }
            }
        }

        // 状态栏图标颜色更改
        runCatching {
            loadClassOrNull("com.android.systemui.statusbar.phone.DarkIconDispatcherImpl").isNotNull {
                it.methodFinder().filterByName("applyDarkIntensity").filterNonAbstract().firstOrNull()?.createHook {
                    after { hookParam ->
                        if (!isMusicPlaying) return@after

                        val mIconTint =
                            hookParam.thisObject.objectHelper().getObjectOrNullAs<Int>("mIconTint")
                        lastColor = mIconTint ?: Color.BLACK
                    }
                }
            }
        }

        if (config.hideNotificationIcon) {
            runCatching { moduleRes.getString(R.string.hide_notification_icon).log() }
            fun HookFactory.hideNoticeIcon(mode: Int) {
                after { hookParam ->
                    runCatching {
                        val fieldName =
                            if (mode == 0) "mNotificationIconArea" else "mNotificationIconAreaInner"
                        val found = hookParam.thisObject.getObjectFieldIfExist(fieldName) as? View
                        if (found != null) {
                            notificationIconArea = found
                        }
                    }
                }
            }

            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    loadClassOrNull("com.android.systemui.statusbar.phone.fragment.CollapsedStatusBarFragment").isNotNull {
                        it.methodFinder().filterByName("onViewCreated").firstOrNull()?.createHook {
                            hideNoticeIcon(1)
                        }
                    }
                } else {
                    loadClassOrNull("com.android.systemui.statusbar.phone.NotificationIconAreaController").isNotNull {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            it.constructorFinder().firstOrNull()?.createHook {
                                hideNoticeIcon(0)
                            }
                        } else {
                            it.methodFinder().filterByName("initializeNotificationAreaViews").firstOrNull()
                                ?.createHook {
                                    hideNoticeIcon(0)
                                }
                        }
                    }
                }
            }
        }

        // 触摸监听
        runCatching {
            loadClassOrNull("com.android.systemui.statusbar.phone.PhoneStatusBarView").isNotNull {
                it.methodFinder().filterByName("onTouchEvent").firstOrNull()?.createHook {
                    before { hookParam ->
                        val motionEvent = hookParam.args[0] as? MotionEvent ?: return@before
                        when (motionEvent.action) {
                            MotionEvent.ACTION_DOWN -> {
                                point = Point(motionEvent.rawX.toInt(), motionEvent.rawY.toInt())
                            }

                            MotionEvent.ACTION_MOVE -> {
                            }

                            MotionEvent.ACTION_UP -> {
                                val isMove =
                                    abs(point.y - motionEvent.rawY.toInt()) > 50 || abs(point.x - motionEvent.rawX.toInt()) > 50
                                val isLongChick = motionEvent.eventTime - motionEvent.downTime > 500
                                when (isMove) {
                                    true -> {
                                        if (config.slideStatusBarCutSongs) {
                                            if (isMusicPlaying) {
                                                if (isHiding) return@before

                                                if (abs(point.y - motionEvent.rawY.toInt()) <= config.slideStatusBarCutSongsYRadius) {
                                                    val i = point.x - motionEvent.rawX.toInt()
                                                    if (abs(i) > config.slideStatusBarCutSongsXRadius) {
                                                        runCatching {
                                                            moduleRes.getString(R.string.slide_status_bar_cut_songs)
                                                                .log()
                                                        }
                                                        if (i > 0) {
                                                            shell("input keyevent 87", false)
                                                        } else {
                                                            shell("input keyevent 88", false)
                                                        }
                                                        hookParam.result = true
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    false -> {
                                        when (isLongChick) {
                                            true -> {
                                                if (config.longClickStatusBarStop) {
                                                    if (isHiding) return@before

                                                    runCatching {
                                                        moduleRes.getString(R.string.long_click_status_bar_stop)
                                                            .log()
                                                    }
                                                    shell("input keyevent 85", false)
                                                    hookParam.result = true
                                                }
                                            }

                                            false -> {
                                                if (config.clickStatusBarToHideLyric || FocusNotifyController.isOS2FocusNotifyShowing) {
                                                    if (!isMusicPlaying) return@before
                                                    if (FocusNotifyController.isOS1FocusNotifyShowing) return@before

                                                    runCatching {
                                                        moduleRes.getString(R.string.click_status_bar_to_hide_lyric)
                                                            .log()
                                                    }
                                                    if (isHiding) {
                                                        if (FocusNotifyController.canControlFocusNotify()) {
                                                            if (FocusNotifyController.shouldOpenFocusNotify(
                                                                    motionEvent
                                                                )
                                                            ) {
                                                                "Should open focus notify".log()
                                                                return@before
                                                            }
                                                        }
                                                        FocusNotifyController.isInteraction = false
                                                        hookParam.result = true
                                                        updateLyricState()
                                                        autoHideStatusBarInFullScreenModeIfNeed()
                                                    } else {
                                                        val x = motionEvent.x.toInt()
                                                        val y = motionEvent.y.toInt()
                                                        val left = lyricLayout.left
                                                        val top = lyricLayout.top
                                                        val right = lyricLayout.right
                                                        val bottom = lyricLayout.bottom
                                                        if (x in left..right && y in top..bottom) {
                                                            FocusNotifyController.isInteraction = true
                                                            hookParam.result = true
                                                            updateLyricState(showLyric = false)
                                                            autoHideStatusBarInFullScreenModeIfNeed()
                                                        }
                                                        "Change to hide LyricView: $isHiding".log()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 屏幕状态
        runCatching {
            loadClassOrNull("com.android.systemui.statusbar.phone.CentralSurfacesImpl").isNotNull {
                it.constructorFinder().singleOrNull().ifNotNull { constructor ->
                    constructor.createHook {
                        after { hook ->
                            runCatching {
                                centralSurfacesImpl = hook.thisObject
                                autoHideController = hook.thisObject.getObjectFieldIfExist("mAutoHideController")
                                val mStatusBarModeRepository = hook.thisObject.getObjectFieldIfExist("mStatusBarModeRepository")
                                defaultDisplay = mStatusBarModeRepository?.getObjectFieldIfExist("defaultDisplay")
                            }
                        }
                    }
                }
            }
        }

        runCatching {
            loadClassOrNull("com.android.systemui.SystemUIApplication").isNotNull { clazz ->
                clazz.methodFinder().filterByName("onConfigurationChanged").firstOrNull()?.createHook {
                    after { hookParam ->
                        "onConfigurationChanged".log()
                        val newConfig = hookParam.args[0] as? Configuration ?: return@after

                        if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE ||
                            newConfig.orientation == Configuration.ORIENTATION_PORTRAIT
                        ) {
                            if (!isReady) return@after
                            updateLyricState()
                        }
                    }
                }
            }
        }

        XiaomiHooks.init(this)
    }

    private fun lyricInit() {
        goMainThread(1) {
            "LyricView init".log()
            runCatching { (lyricLayout.parent as ViewGroup).removeView(lyricLayout) }
            if (config.viewLocation == 0) {
                targetView.addView(lyricLayout, 0)
            } else {
                targetView.addView(lyricLayout)
            }
            if (isHyperOS && config.mHyperOSTexture) {
                val blurRadio = config.mHyperOSTextureRadio
                val cornerRadius = cornerRadius(config.mHyperOSTextureCorner.toFloat())
                val bgColor = config.mHyperOSTextureBgColor.toColorIntOrNull() ?: "#15818181".toColorInt()
                val blendModes = arrayOf(
                    intArrayOf(106, bgColor),
                    intArrayOf(3, bgColor)
                )
                lyricLayout.setBackgroundBlur(blurRadio, cornerRadius, blendModes)
            }
            ensureSuperLyricRegistered(pullLatest = true)
            if (isMusicPlaying && lastLyric.isNotEmpty()) {
                changeIcon(playingApp, "")
                updateLyricState()
            }
        }

        updateConfig(1)
    }

    private var statusBarShowing: Boolean = true

    // 适合考虑状态的更新
    fun updateLyricState(showLyric: Boolean = true, showFocus: Boolean = true, delay: Int = 0) {
        if (
            isInFullScreenMode() &&
            (context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
                context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
        ) {
            if (statusBarShowing && showLyric && canShowLyric()) {
                showLyric(lastLyric, delay)
                FocusNotifyController.hideFocusNotifyIfNeed()
                "StatusBar state is showing".log()
            } else {
                hideLyric(force = !isMusicPlaying)
                if (showFocus)
                    FocusNotifyController.showFocusNotifyIfNeed()
                if (!statusBarShowing) "StatusBar state is hiding".log()
            }
        } else {
            if (showLyric && canShowLyric()) {
                showLyric(lastLyric, delay)
                FocusNotifyController.hideFocusNotifyIfNeed()
            } else {
                hideLyric(force = !isMusicPlaying)
                if (showFocus)
                    FocusNotifyController.showFocusNotifyIfNeed()
            }
        }
    }

    private fun canShowLyric(): Boolean {
        return isMusicPlaying && !FocusNotifyController.isOS1FocusNotifyShowing && !FocusNotifyController.isInteraction
    }

    private fun isInFullScreenMode(): Boolean {
        return runCatching {
            var inFullScreen = false

            if (centralSurfacesImpl.existField("mIsFullscreen")) {
                inFullScreen = centralSurfacesImpl?.getObjectField("mIsFullscreen") as? Boolean ?: false
                statusBarShowing = centralSurfacesImpl?.getObjectField("mTransientShown") as? Boolean ?: true
            } else if (defaultDisplay.existField("isInFullscreenMode")) {
                val isInFullscreenMode = defaultDisplay?.getObjectField("isInFullscreenMode")
                inFullScreen = isInFullscreenMode?.getObjectField("$\$delegate_0")
                    ?.callMethod("getValue") as? Boolean ?: false

                val isTransientShown = defaultDisplay?.getObjectField("isTransientShown")
                statusBarShowing =
                    isTransientShown?.getObjectField("$\$delegate_0")?.callMethod("getValue") as? Boolean ?: true
            }

            inFullScreen
        }.getOrDefault(false)
    }

    @Volatile
    private var lastUserPresentWallMs: Long = 0L

    @Volatile
    private var lastLyricReceivedWallMs: Long = 0L

    private var inactiveAudioChecks: Int = 0

    private fun isActuallyScreenLocked(): Boolean {
        if (!config.hideLyricWhenLockScreen) return false
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isInteractive) return true
            // Right after ACTION_USER_PRESENT fires, Samsung One UI's KeyguardManager can briefly
            // report isKeyguardLocked == true while the dismiss animation runs.
            if (lastUserPresentWallMs > 0L && (SystemClock.elapsedRealtime() - lastUserPresentWallMs) < 800L) {
                return false
            }
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km != null && km.isKeyguardLocked
        }.getOrDefault(isScreenLocked)
    }

    private fun isSystemAudioPlaying(): Boolean {
        return runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.isMusicActive ?: true
        }.getOrDefault(true)
    }

    private fun autoHideStatusBarInFullScreenModeIfNeed() {
        if (autoHideController == null) return
        if (!isInFullScreenMode()) return

        autoHideController!!.callMethod("touchAutoHide")
    }

    private val superLyricExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "StatusBarLyric-SuperLyric").apply { isDaemon = true }
    }
    private var lastArtist: String = ""
    private var lastAlbum: String = ""
    private var playingApp: String = ""
    private var updateConfig: UpdateConfig = UpdateConfig()
    private var screenLockReceiver: ScreenLockReceiver = ScreenLockReceiver()
    private val remotePrefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (isReady) {
            updateConfig()
        }
    }
    private val timeoutRestore: Int = 0
    private val audioWatchdog: Int = 1
    private val handler: Handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                audioWatchdog -> {
                    if (!isMusicPlaying) return
                    if (isSystemAudioPlaying()) {
                        inactiveAudioChecks = 0
                        sendEmptyMessageDelayed(audioWatchdog, 3500L)
                    } else {
                        inactiveAudioChecks++
                        val silentMs = SystemClock.elapsedRealtime() - lastLyricReceivedWallMs
                        if (inactiveAudioChecks >= 2 && silentMs >= 5000L) {
                            "Audio inactive for ${silentMs}ms; forcing status bar restore".log()
                            handleStopEvent("")
                        } else {
                            sendEmptyMessageDelayed(audioWatchdog, 2500L)
                        }
                    }
                }

                timeoutRestore -> {
                    if (!config.timeoutRestore || !isMusicPlaying) return
                    // If the music app was force-closed or stopped abruptly without sending onStop,
                    // AudioManager.isMusicActive will already be false even if SuperLyric holds a stale frame.
                    if (!isSystemAudioPlaying()) {
                        "Timeout restore: system audio inactive".log()
                        handleStopEvent("")
                        return
                    }
                    superLyricExecutor.execute {
                        val status = runCatching { SuperLyric.status() }.getOrDefault(SuperLyric.ServiceStatus.UNAVAILABLE)
                        if (status == SuperLyric.ServiceStatus.UNAVAILABLE || status == SuperLyric.ServiceStatus.DENIED) {
                            post {
                                if (!isMusicPlaying) return@post
                                "Timeout restore (status=$status)".log()
                                handleStopEvent("")
                            }
                            return@execute
                        }
                        val receiver = SuperLyric.receiver()
                        val stillRegistered = runCatching { receiver.isRegistered(superLyricV4Listener) }.getOrDefault(true)
                        val snapshot = runCatching { receiver.latest() }.getOrElse { SessionSnapshot.Unavailable }
                        post {
                            if (!isMusicPlaying) return@post
                            when (snapshot) {
                                is SessionSnapshot.Active -> {
                                    val latest = snapshot.view
                                    if (latest.state != com.hchen.superlyricapi.model.PlaybackState.PAUSED &&
                                        latest.state != com.hchen.superlyricapi.model.PlaybackState.STOPPED &&
                                        isSystemAudioPlaying()
                                    ) {
                                        // Never unbind/rebind while screen is locked (hiding is expected on lockscreen
                                        // and unbinding clears SuperLyricApi's LyricCache!).
                                        if (isActuallyScreenLocked()) {
                                            removeMessages(timeoutRestore)
                                            sendEmptyMessageDelayed(timeoutRestore, 15000L)
                                            return@post
                                        }
                                        val doc = latest.lyric
                                        val line = latest.line ?: doc.lines.firstOrNull()
                                        val latestText = line?.text.orEmpty().ifEmpty { doc.title }
                                        val diverged = latestText.isNotEmpty() && latestText != lastLyric
                                        val hiddenUnexpectedly = isHiding || (isReady && lyricLayout.visibility != View.VISIBLE)
                                        if (!stillRegistered || diverged || hiddenUnexpectedly) {
                                            "SuperLyric state check on unlocked screen (registered=$stillRegistered, diverged=$diverged, hidden=$hiddenUnexpectedly)".log()
                                            if (!stillRegistered || diverged) {
                                                ensureSuperLyricRegistered(
                                                    pullLatest = true,
                                                    retriesLeft = 3,
                                                    forceRebind = stillRegistered && diverged
                                                )
                                            }
                                            applySuperLyricView(latest)
                                        } else {
                                            removeMessages(timeoutRestore)
                                            sendEmptyMessageDelayed(timeoutRestore, 15000L)
                                        }
                                    } else {
                                        "Timeout restore".log()
                                        handleStopEvent("")
                                    }
                                }

                                is SessionSnapshot.Ended -> {
                                    "Timeout restore (session ended: ${snapshot.stop.reason})".log()
                                    handleStopEvent(snapshot.stop.publisher.orEmpty())
                                }

                                SessionSnapshot.Idle, SessionSnapshot.Unavailable -> {
                                    "Timeout restore ($snapshot)".log()
                                    handleStopEvent("")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    private var lastRunnable: Runnable? = null
    private data class TitlePayload(val packageName: String, val title: String)
    private val showTitleConsumer: Consumer<TitlePayload> = Consumer { value ->
        if (!isMusicPlaying) return@Consumer
        if (playingApp != value.packageName) return@Consumer

        this@SystemUILyric.title = value.title
    }

    private data class LyricTimingContext(
        val songKey: String = "",
        val playbackSpeed: Float = 1.0f,
        val positionMs: Long = 0L,
        val lineIndex: Int = -1,
        val lineStartMs: Long = 0L,
        val lineEndMs: Long = 0L,
        val nextLineStartMs: Long = 0L,
        val songDurationMs: Long = 0L,
        val legacyDelayMs: Int = 0,
        val words: List<WordTiming> = emptyList(),
        val receivedWallMs: Long = 0L
    )

    private val tempoTracker = LyricTempoTracker()
    private var lastTimingContext = LyricTimingContext()

    private fun handleStopEvent(packageName: String) {
        if (playingApp.isNotEmpty() && packageName.isNotEmpty() && playingApp != packageName) return

        lastLyric = ""
        playingApp = ""
        isMusicPlaying = false
        inactiveAudioChecks = 0
        tempoTracker.reset()
        lastTimingContext = LyricTimingContext()
        if (lastRunnable.isNotNull()) handler.removeCallbacks(lastRunnable!!)
        lastRunnable = null
        handler.removeMessages(timeoutRestore)
        handler.removeMessages(audioWatchdog)
        if (!isReady) return
        updateLyricState(showLyric = false)
    }

    private fun handleLyricEvent(
        packageName: String,
        lyric: String,
        delay: Int,
        hasMetadata: Boolean,
        title: String,
        artist: String,
        album: String,
        base64Icon: String,
        timing: LyricTimingContext? = null
    ) {
        if (packageName.isNotEmpty()) {
            playingApp = packageName
        }
        if (hasMetadata) {
            if (config.titleSwitch) {
                if (lastArtist != artist || lastAlbum != album) {
                    lastArtist = artist
                    lastAlbum = album

                    if (lastRunnable.isNotNull()) handler.removeCallbacks(lastRunnable!!)
                    val payload = TitlePayload(playingApp, title)
                    lastRunnable = Runnable { showTitleConsumer.accept(payload) }

                    ("Title: $title, Artist: $lastArtist, Album: $lastAlbum").log()
                }
            }
        }
        if (lyric.isEmpty()) return
        val nowWall = SystemClock.elapsedRealtime()
        isMusicPlaying = true
        lastLyric = lyric
        lastLyricReceivedWallMs = nowWall
        inactiveAudioChecks = 0
        val songKey = "${playingApp}|${title}|${artist}"
        lastTimingContext = timing ?: LyricTimingContext(
            songKey = songKey,
            legacyDelayMs = delay,
            receivedWallMs = nowWall
        )
        if (!isReady) return

        if (lastRunnable.isNotNull()) {
            handler.postDelayed(lastRunnable!!, 800)
            lastRunnable = null
        }

        changeIcon(playingApp, base64Icon)
        updateLyricState(delay = delay)
        val timeoutMs = maxOf(15000L, delay.toLong() + 5000L)
        handler.removeMessages(timeoutRestore)
        handler.sendEmptyMessageDelayed(timeoutRestore, timeoutMs)
        handler.removeMessages(audioWatchdog)
        handler.sendEmptyMessageDelayed(audioWatchdog, 3500L)
    }

    private fun applySuperLyricView(view: LyricView) {
        val state = view.state
        if (state == com.hchen.superlyricapi.model.PlaybackState.BUFFERING) return
        if (state == com.hchen.superlyricapi.model.PlaybackState.PAUSED ||
            state == com.hchen.superlyricapi.model.PlaybackState.STOPPED
        ) {
            handleStopEvent(view.publisher.orEmpty())
            return
        }
        val doc = view.lyric
        val line = view.line ?: doc.lines.firstOrNull()
        val lyricText = line?.text.orEmpty().ifEmpty { doc.title }
        val lineStart = line?.start ?: 0L
        val lineEnd = line?.end ?: 0L
        val nextLineStart = view.upcoming.firstOrNull()?.start ?: 0L
        val words = line?.words?.map { WordTiming(it.text, it.start, it.end) }.orEmpty()
        val delayMs = if (lineEnd > lineStart) (lineEnd - lineStart).toInt() else 0
        val hasMeta = doc.title.isNotEmpty() || doc.artist.isNotEmpty() || doc.album.isNotEmpty()
        val publisher = view.publisher.orEmpty()
        val songKey = "$publisher|${doc.id.ifEmpty { "${doc.title}|${doc.artist}" }}"

        val currentPosMs = view.positionAt()

        // Mid-line playback speed or position sync for the exact same displayed line:
        // only short-circuit when lyricLayout is actually visible and attached to targetView.
        val isSameLineSync = isReady && !isHiding && isMusicPlaying &&
            lyricLayout.visibility == View.VISIBLE && lyricLayout.parent === targetView &&
            lyricText.isNotEmpty() && lyricText == lastLyric &&
            lineStart > 0L && lineStart == lastTimingContext.lineStartMs &&
            view.index == lastTimingContext.lineIndex
        if (isSameLineSync) {
            lastLyricReceivedWallMs = SystemClock.elapsedRealtime()
            inactiveAudioChecks = 0
            lastTimingContext = lastTimingContext.copy(
                playbackSpeed = view.speed,
                positionMs = currentPosMs
            )
            if (config.dynamicLyricSpeed) {
                goMainThread {
                    lyricView.syncPlaybackPosition(currentPosMs, view.speed)
                }
            }
            val timeoutMs = maxOf(15000L, delayMs.toLong() + 5000L)
            handler.removeMessages(timeoutRestore)
            handler.sendEmptyMessageDelayed(timeoutRestore, timeoutMs)
            return
        }

        val timing = LyricTimingContext(
            songKey = songKey,
            playbackSpeed = view.speed,
            positionMs = currentPosMs,
            lineIndex = view.index,
            lineStartMs = lineStart,
            lineEndMs = lineEnd,
            nextLineStartMs = nextLineStart,
            songDurationMs = doc.duration,
            legacyDelayMs = delayMs,
            words = words,
            receivedWallMs = SystemClock.elapsedRealtime()
        )
        handleLyricEvent(
            packageName = publisher,
            lyric = lyricText,
            delay = delayMs,
            hasMetadata = hasMeta,
            title = doc.title,
            artist = doc.artist,
            album = doc.album,
            base64Icon = "",
            timing = timing
        )
    }

    private val superLyricV4Listener = object : LyricListener {
        override fun onLyric(view: LyricView) {
            // Return from Binder thread immediately so SuperLyric's 500ms SubscriberBudget never evicts us.
            handler.post { applySuperLyricView(view) }
        }

        override fun onStop(stop: Stop) {
            val publisher = stop.publisher.orEmpty()
            handler.post { handleStopEvent(publisher) }
        }
    }

    /**
     * Legacy SuperLyric 1.x / 2.x broadcast binder fallback (`com.hchen.superlyricapi.ISuperLyric`).
     */
    private val legacySuperLyricBinder = object : Binder() {
        private val descriptor = "com.hchen.superlyricapi.ISuperLyric"
        private val transactionOnStop = IBinder.FIRST_CALL_TRANSACTION + 0
        private val transactionOnSuperLyric = IBinder.FIRST_CALL_TRANSACTION + 1

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return when (code) {
                IBinder.INTERFACE_TRANSACTION -> {
                    reply?.writeString(descriptor)
                    true
                }
                transactionOnStop -> {
                    data.enforceInterface(descriptor)
                    if (data.readInt() != 0) {
                        data.readString() // lyric
                        val pkg = data.readString().orEmpty()
                        data.readString() // base64Icon
                        data.readInt() // delay
                        @Suppress("DEPRECATION")
                        data.readParcelable<MediaMetadata>(MediaMetadata::class.java.classLoader)
                        @Suppress("DEPRECATION")
                        val playbackState = data.readParcelable<PlaybackState>(PlaybackState::class.java.classLoader)
                        if (playbackState?.state != PlaybackState.STATE_BUFFERING) {
                            handler.post { handleStopEvent(pkg) }
                        }
                    }
                    reply?.writeNoException()
                    true
                }
                transactionOnSuperLyric -> {
                    data.enforceInterface(descriptor)
                    if (data.readInt() != 0) {
                        val lyricText = data.readString().orEmpty()
                        val pkg = data.readString().orEmpty()
                        val icon = data.readString().orEmpty()
                        val delayMs = data.readInt()
                        @Suppress("DEPRECATION")
                        val metadata = data.readParcelable<MediaMetadata>(MediaMetadata::class.java.classLoader)
                        val titleText = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
                        val artistText = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
                        val albumText = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
                        val hasMeta = metadata != null
                        handler.post {
                            handleLyricEvent(
                                packageName = pkg,
                                lyric = lyricText,
                                delay = delayMs,
                                hasMetadata = hasMeta,
                                title = titleText,
                                artist = artistText,
                                album = albumText,
                                base64Icon = icon
                            )
                        }
                    }
                    reply?.writeNoException()
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    private fun ensureSuperLyricRegistered(
        pullLatest: Boolean = false,
        retriesLeft: Int = 15,
        forceRebind: Boolean = false
    ) {
        superLyricExecutor.execute {
            runCatching {
                val receiver = SuperLyric.receiver()
                if (forceRebind) {
                    runCatching { receiver.unregister(superLyricV4Listener) }
                }
                val result = receiver.register(superLyricV4Listener)
                statusbar.lyric.hook.MainHook.logAlways(
                    "SuperLyric receiver register result=$result, forceRebind=$forceRebind, status=${SuperLyric.status()}, serverApi=${SuperLyric.serverApiVersion()}"
                )
                val accepted = result == com.hchen.superlyricapi.Receiver.RegisterResult.OK ||
                    result == com.hchen.superlyricapi.Receiver.RegisterResult.UNCONFIRMED
                if (accepted) {
                    if (pullLatest) {
                        when (val snapshot = receiver.latest()) {
                            is SessionSnapshot.Active -> handler.post { applySuperLyricView(snapshot.view) }
                            is SessionSnapshot.Ended -> handler.post { handleStopEvent(snapshot.stop.publisher.orEmpty()) }
                            SessionSnapshot.Idle, SessionSnapshot.Unavailable -> Unit
                        }
                    }
                } else if (retriesLeft > 0) {
                    handler.postDelayed({
                        ensureSuperLyricRegistered(pullLatest = true, retriesLeft = retriesLeft - 1)
                    }, 2000L)
                }
            }.onFailure {
                statusbar.lyric.hook.MainHook.logAlways("SuperLyric receiver register failed", it)
                if (retriesLeft > 0) {
                    handler.postDelayed({
                        ensureSuperLyricRegistered(pullLatest = true, retriesLeft = retriesLeft - 1)
                    }, 2000L)
                }
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerSuperLyric(context: Context) {
        ensureSuperLyricRegistered(pullLatest = true)

        // Legacy SuperLyric 1.x / 2.x broadcast fallback
        runCatching {
            val intent = Intent("Super_Lyric").apply {
                putExtras(Bundle().apply {
                    putBinder("super_lyric_binder", legacySuperLyricBinder)
                })
            }
            context.sendBroadcast(intent)
        }.onFailure {
            it.log()
        }

        XposedOwnSP.remotePrefs?.registerOnSharedPreferenceChangeListener(remotePrefChangeListener)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(
                updateConfig,
                IntentFilter("updateConfig"),
                Context.RECEIVER_EXPORTED
            )
        } else {
            context.registerReceiver(updateConfig, IntentFilter("updateConfig"))
        }

        val screenLockFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(
                screenLockReceiver,
                screenLockFilter,
                Context.RECEIVER_EXPORTED
            )
        } else {
            context.registerReceiver(screenLockReceiver, screenLockFilter)
        }

        "Register SuperLyric".log()
    }

    // 适用于直接显示歌词，不需要考虑其他类似焦点通知的状态
    private fun showLyric(lyric: String, delay: Int = 0) {
        isScreenLocked = isActuallyScreenLocked()
        if (!isReady || !isMusicPlaying || lyric.isEmpty() || isScreenLocked) return

        "Showing LyricView".log()
        goMainThread {
            if (lyricLayout.parent !== targetView) {
                runCatching { (lyricLayout.parent as? ViewGroup)?.removeView(lyricLayout) }
                if (config.viewLocation == 0) {
                    targetView.addView(lyricLayout, 0)
                } else {
                    targetView.addView(lyricLayout)
                }
            }
            isHiding = false
            lastColor = clockView.currentTextColor
            lyricLayout.cancelAnimation()
            lyricLayout.showView()
            if (config.hideTime) {
                clockView.hideView()
                XiaomiHooks.getPadClockView()?.hideView()
            }
            if (config.hideNotificationIcon) notificationIconArea?.hideView()
            XiaomiHooks.getMiuiNetworkSpeedView()?.hideView()
            XiaomiHooks.getCarrierLabel()?.hideView()

            lyricView.apply {
                val lyricWidth = getLyricWidth(lyric)
                width = lyricWidth
                val overflow = theoreticalWidth - lyricWidth
                "Lyric width: $lyricWidth, Theoretical width: $theoreticalWidth, overflow: $overflow".log()
                if (config.dynamicLyricSpeed) {
                    val plan = tempoTracker.buildDynamicPlan(
                        songKey = lastTimingContext.songKey,
                        lyricText = lyric,
                        nowWallMs = lastTimingContext.receivedWallMs.takeIf { it > 0L }
                            ?: SystemClock.elapsedRealtime(),
                        playbackSpeedRaw = lastTimingContext.playbackSpeed,
                        positionMs = lastTimingContext.positionMs,
                        lineStartMs = lastTimingContext.lineStartMs,
                        lineEndMs = lastTimingContext.lineEndMs,
                        nextLineStartMs = lastTimingContext.nextLineStartMs,
                        songDurationMs = lastTimingContext.songDurationMs,
                        legacyDelayMs = if (delay > 0) delay else lastTimingContext.legacyDelayMs,
                        words = lastTimingContext.words,
                        animationDurationMs = config.animationDuration.toLong(),
                        targetWidthPx = lyricWidth
                    )
                    setScrollPlan(plan)
                    "Dynamic scroll plan: durationWallMs=${plan.durationWallMs}, speed=${plan.playbackSpeed}, words=${plan.words.size}, width=$lyricWidth".log()
                } else {
                    val speedPxPerSec = config.lyricSpeed.coerceAtLeast(1) * 60f
                    setScrollPlan(
                        LyricScrollPlan.Fixed(
                            speedPxPerSec = speedPxPerSec,
                            leadHoldMs = config.animationDuration.toLong() + 450L,
                            targetWidthPx = lyricWidth
                        )
                    )
                }
                if (isRandomAnima) {
                    val animation = randomAnima
                    val interpolator = config.lyricInterpolator
                    val duration = config.animationDuration
                    inAnimation =
                        LyricViewTools.switchViewInAnima(animation, interpolator, duration)
                    outAnimation = LyricViewTools.switchViewOutAnima(animation, duration)
                }
                setText(lyric)
            }
        }
    }

    // 更改图标
    private fun changeIcon(packageName: String, base64Icon: String) {
        if (!iconSwitch) return
        if (!isMusicPlaying) return

        lastBase64Icon = config.changeAllIcons.ifEmpty {
            if (base64Icon.isNotEmpty()) {
                base64Icon
            } else {
                config.getDefaultIcon(packageName)
            }
        }
    }

    // 适用于不考虑状态的隐藏
    private fun hideLyric(force: Boolean = false) {
        if (!isReady) return
        val needsRestore = lyricLayout.visibility != View.GONE ||
            (config.hideTime && clockView.visibility != View.VISIBLE) ||
            (config.hideNotificationIcon && notificationIconArea != null && notificationIconArea?.visibility != View.VISIBLE)
        if (!force && isHiding && !needsRestore) return
        isHiding = true

        "Hiding LyricView (force=$force, needsRestore=$needsRestore)".log()
        goMainThread {
            lyricLayout.hideView(false)
            lyricView.setText("")
            clockView.showView()
            if (config.titleSwitch) titleDialog.hideTitle()
            notificationIconArea?.showView()
            XiaomiHooks.getPadClockView()?.showView()
            XiaomiHooks.getCarrierLabel()?.showView()
            XiaomiHooks.getMiuiNetworkSpeedView()?.showView()
            XiaomiHooks.getNotificationBigTime()?.visibility = View.VISIBLE
        }
    }

    private fun updateConfig(delay: Long = 0L) {
        "Updating Config".log()
        config.update()
        statusbar.lyric.tools.LogTools.init(config.outLog)
        goMainThread(delay) {
            if (!isReady) return@goMainThread
            lyricView.apply {
                setTextSize(
                    TypedValue.COMPLEX_UNIT_SHIFT,
                    if (config.lyricSize == 0) clockView.textSize else config.lyricSize.toFloat()
                )
                setMargins(
                    config.lyricStartMargins,
                    config.lyricTopMargins,
                    config.lyricEndMargins,
                    config.lyricBottomMargins
                )
                val gradientColors = if (config.lyricGradientColor.isNotEmpty()) {
                    parseColors(config.lyricGradientColor)
                } else {
                    emptyList()
                }
                if (gradientColors.size >= 2) {
                    val shaderWidth = width.toFloat().takeIf { it > 0f }
                        ?: theoreticalWidth.toFloat().coerceAtLeast(1f)
                    setLinearGradient(
                        LinearGradient(
                            0f, 0f, shaderWidth,
                            0f, gradientColors.toIntArray(), null, Shader.TileMode.CLAMP
                        )
                    )
                } else {
                    setLinearGradient(null)
                    if (gradientColors.size == 1) {
                        setTextColor(gradientColors[0])
                    } else if (config.lyricColor.isEmpty()) {
                        setTextColor(clockView.currentTextColor)
                    } else {
                        setTextColor(config.lyricColor.toColorIntOrNull() ?: clockView.currentTextColor)
                    }
                }
                setLetterSpacings(config.lyricLetterSpacing / 100f)
                setStrokeWidth(config.lyricStrokeWidth / 100f)
                if (!config.dynamicLyricSpeed) setScrollSpeed(config.lyricSpeed.toFloat())
                val bgColors = if (config.lyricBackgroundColor.isNotEmpty()) {
                    parseColors(config.lyricBackgroundColor)
                } else {
                    emptyList()
                }
                when {
                    bgColors.isEmpty() -> {
                        setBackgroundColor(Color.TRANSPARENT)
                    }
                    bgColors.size == 1 -> {
                        if (config.lyricBackgroundRadius != 0) {
                            setBackgroundColor(Color.TRANSPARENT)
                            background = GradientDrawable().apply {
                                cornerRadius = config.lyricBackgroundRadius.toFloat()
                                setColor(bgColors[0])
                            }
                        } else {
                            setBackgroundColor(bgColors[0])
                        }
                    }
                    else -> {
                        val gradientDrawable = GradientDrawable(
                            GradientDrawable.Orientation.LEFT_RIGHT, bgColors.toIntArray()
                        ).apply {
                            if (config.lyricBackgroundRadius != 0) {
                                cornerRadius = config.lyricBackgroundRadius.toFloat()
                            }
                        }
                        background = gradientDrawable
                    }
                }

                val animation = config.lyricAnimation
                isRandomAnima = animation == 11
                if (!isRandomAnima) {
                    val interpolator = config.lyricInterpolator
                    val duration = config.animationDuration
                    inAnimation =
                        LyricViewTools.switchViewInAnima(animation, interpolator, duration)
                    outAnimation = LyricViewTools.switchViewOutAnima(animation, duration)
                }
                runCatching {
                    val file = File("${context.filesDir.path}/font")
                    if (file.exists() && file.canRead()) {
                        setTypeface(Typeface.createFromFile(file))
                    }
                }
            }
            if (!config.iconSwitch) {
                iconView.hideView()
                iconSwitch = false
            } else {
                iconView.showView()
                iconSwitch = true
                iconView.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.MATCH_PARENT
                    ).apply {
                        setMargins(
                            config.iconStartMargins,
                            config.iconTopMargins,
                            0,
                            config.iconBottomMargins
                        )
                        if (config.iconSize == 0) {
                            val defaultSize = if (clockView.height > 0) {
                                clockView.height / 2
                            } else {
                                statusbar.lyric.tools.Tools.dp2px(context, 14f)
                            }
                            width = defaultSize
                            height = defaultSize
                        } else {
                            width = config.iconSize
                            height = config.iconSize
                        }
                    }
                    val tintColor = if (config.iconColor.isEmpty()) {
                        clockView.currentTextColor
                    } else {
                        config.iconColor.toColorIntOrNull() ?: clockView.currentTextColor
                    }
                    setColorFilter(tintColor, PorterDuff.Mode.SRC_IN)
                    val iconBg = if (config.iconBgColor.isEmpty()) {
                        Color.TRANSPARENT
                    } else {
                        config.iconBgColor.toColorIntOrNull() ?: Color.TRANSPARENT
                    }
                    setBackgroundColor(iconBg)
                }
            }
        }
    }

    private fun computeAvailableAnchorWidth(): Int {
        return runCatching {
            val screenWidth = context.resources.displayMetrics.widthPixels
            if (screenWidth <= 0) return 0

            val isRtl = targetView.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val targetLoc = IntArray(2)
            targetView.getLocationOnScreen(targetLoc)

            val iconOccupied = if (iconSwitch && iconView.visibility != View.GONE) {
                val iconW = iconView.width.takeIf { it > 0 }
                    ?: iconView.layoutParams?.width?.takeIf { it > 0 }
                    ?: 0
                iconW + config.iconStartMargins.coerceAtLeast(0)
            } else {
                0
            }
            val clockOccupied = if (!config.hideTime && clockView.visibility == View.VISIBLE && clockView.width > 0) {
                clockView.width
            } else {
                0
            }
            val startMargin = config.lyricStartMargins.coerceAtLeast(0)
            val endMargin = config.lyricEndMargins.coerceAtLeast(0)
            val safetyGapPx = statusbar.lyric.tools.Tools.dp2px(context, 4f)
            val statusBarBottom = maxOf(targetView.height + targetLoc[1], statusbar.lyric.tools.Tools.dp2px(context, 48f))
            val minClearance = statusbar.lyric.tools.Tools.dp2px(context, 32f)

            val rootInsets = targetView.rootWindowInsets ?: clockView.rootWindowInsets
            val cutoutRects = rootInsets?.displayCutout?.boundingRects.orEmpty()

            if (!isRtl) {
                val originX = if (lyricLayout.isAttachedToWindow && lyricLayout.width > 0) {
                    val lLoc = IntArray(2)
                    lyricLayout.getLocationOnScreen(lLoc)
                    lLoc[0] + iconOccupied + startMargin
                } else {
                    targetLoc[0] + targetView.paddingLeft + clockOccupied + iconOccupied + startMargin
                }

                var rightLimit = screenWidth - endMargin

                // 1. Camera cutout boundary to the right of the anchor
                for (rect in cutoutRects) {
                    if (rect.top < statusBarBottom && rect.left > originX + minClearance) {
                        rightLimit = min(rightLimit, rect.left - safetyGapPx - endMargin)
                    }
                }

                // 2. Right-side system icons (Wi-Fi / signal / battery)
                val battery = statusBatteryContainer
                if (battery != null && battery.isAttachedToWindow && battery.visibility == View.VISIBLE && battery.width > 0) {
                    val bLoc = IntArray(2)
                    battery.getLocationOnScreen(bLoc)
                    if (bLoc[0] > originX + minClearance) {
                        rightLimit = min(rightLimit, bLoc[0] - safetyGapPx - endMargin)
                    }
                }

                // 3. Constrained (non-wrap) parent container bounds in the status bar hierarchy
                var parent = targetView.parent as? ViewGroup
                var depth = 0
                while (parent != null && depth < 3) {
                    val lpW = parent.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT
                    if (parent.width > 0 && lpW != ViewGroup.LayoutParams.WRAP_CONTENT) {
                        val pLoc = IntArray(2)
                        parent.getLocationOnScreen(pLoc)
                        val parentRight = pLoc[0] + parent.width - parent.paddingRight - endMargin
                        if (parentRight > originX + minClearance) {
                            rightLimit = min(rightLimit, parentRight)
                        }
                    }
                    parent = parent.parent as? ViewGroup
                    depth++
                }

                (rightLimit - originX).coerceAtLeast(0)
            } else {
                val originRightX = if (lyricLayout.isAttachedToWindow && lyricLayout.width > 0) {
                    val lLoc = IntArray(2)
                    lyricLayout.getLocationOnScreen(lLoc)
                    lLoc[0] + lyricLayout.width - iconOccupied - startMargin
                } else {
                    targetLoc[0] + targetView.width - targetView.paddingRight - clockOccupied - iconOccupied - startMargin
                }

                var leftLimit = endMargin

                for (rect in cutoutRects) {
                    if (rect.top < statusBarBottom && rect.right < originRightX - minClearance) {
                        leftLimit = maxOf(leftLimit, rect.right + safetyGapPx + endMargin)
                    }
                }

                val battery = statusBatteryContainer
                if (battery != null && battery.isAttachedToWindow && battery.visibility == View.VISIBLE && battery.width > 0) {
                    val bLoc = IntArray(2)
                    battery.getLocationOnScreen(bLoc)
                    val bRight = bLoc[0] + battery.width
                    if (bRight < originRightX - minClearance) {
                        leftLimit = maxOf(leftLimit, bRight + safetyGapPx + endMargin)
                    }
                }

                var parent = targetView.parent as? ViewGroup
                var depth = 0
                while (parent != null && depth < 3) {
                    val lpW = parent.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT
                    if (parent.width > 0 && lpW != ViewGroup.LayoutParams.WRAP_CONTENT) {
                        val pLoc = IntArray(2)
                        parent.getLocationOnScreen(pLoc)
                        val parentLeft = pLoc[0] + parent.paddingLeft + endMargin
                        if (parentLeft < originRightX - minClearance) {
                            leftLimit = maxOf(leftLimit, parentLeft)
                        }
                    }
                    parent = parent.parent as? ViewGroup
                    depth++
                }

                (originRightX - leftLimit).coerceAtLeast(0)
            }
        }.getOrDefault(0)
    }

    private fun getLyricWidth(lyric: String): Int {
        "Getting Lyric Width".log()
        val measured = kotlin.math.ceil(lyricView.measureTextWidth(lyric)).toInt()
        val textWidth = if (measured > 0) {
            measured
        } else {
            val textView = TextView(context).apply {
                setTextSize(
                    TypedValue.COMPLEX_UNIT_SHIFT,
                    if (config.lyricSize == 0) clockView.textSize else config.lyricSize.toFloat()
                )
                setTypeface(clockView.typeface)
                letterSpacing = config.lyricLetterSpacing / 100f
                paint.strokeWidth = config.lyricStrokeWidth / 100f
            }
            kotlin.math.ceil(textView.paint.measureText(lyric)).toInt()
        }
        theoreticalWidth = textWidth

        val anchorAvailable = computeAvailableAnchorWidth()
        val fallbackAvailable = (targetView.width - config.lyricStartMargins - config.lyricEndMargins).coerceAtLeast(0)
        val availableWidth = if (anchorAvailable > 0) anchorAvailable else fallbackAvailable
        "Available anchor width: anchor=$anchorAvailable, fallback=$fallbackAvailable, textWidth=$textWidth".log()

        return if (config.lyricWidth == 0) {
            if (availableWidth > 0) min(textWidth, availableWidth) else textWidth
        } else {
            val scaled = scaleWidth()
            val maxBox = if (availableWidth > 0) min(scaled, availableWidth) else scaled
            if (config.fixedLyricWidth) {
                maxBox
            } else {
                min(textWidth, maxBox)
            }
        }
    }

    private fun scaleWidth(): Int {
        "Scale Width".log()
        val currentWidth = context.resources.displayMetrics.widthPixels.takeIf { it > 0 }
            ?: if (context.isLandscape()) displayHeight else displayWidth
        return (config.lyricWidth / 100f * currentWidth).toInt()
    }

    inner class UpdateConfig : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getStringExtra("type")) {
                "normal" -> {
                    if (!isReady) return
                    updateConfig()
                }

                "change_font" -> {}
                "reset_font" -> {}
            }
        }
    }

    private var unlockRecovery450: Runnable? = null
    private var unlockRecovery1200: Runnable? = null

    private fun cancelUnlockRecovery() {
        unlockRecovery450?.let { handler.removeCallbacks(it) }
        unlockRecovery1200?.let { handler.removeCallbacks(it) }
        unlockRecovery450 = null
        unlockRecovery1200 = null
    }

    private fun scheduleUnlockRecovery() {
        cancelUnlockRecovery()

        val pass1 = Runnable {
            if (!isReady) return@Runnable
            isScreenLocked = isActuallyScreenLocked()
            if (isScreenLocked) return@Runnable
            if (isMusicPlaying && lastLyric.isNotEmpty() && (isHiding || lyricLayout.visibility != View.VISIBLE)) {
                "Unlock recovery (+450ms): re-showing lyric".log()
                updateLyricState()
            } else if (isSystemAudioPlaying()) {
                ensureSuperLyricRegistered(pullLatest = true, retriesLeft = 2, forceRebind = false)
            }
        }
        val pass2 = Runnable {
            if (!isReady) return@Runnable
            isScreenLocked = isActuallyScreenLocked()
            if (isScreenLocked) return@Runnable
            if (isSystemAudioPlaying() && (!isMusicPlaying || isHiding || lyricLayout.visibility != View.VISIBLE)) {
                "Unlock recovery (+1200ms): audio active but lyric hidden; forcing SuperLyric rebind".log()
                ensureSuperLyricRegistered(pullLatest = true, retriesLeft = 2, forceRebind = true)
                if (isMusicPlaying && lastLyric.isNotEmpty()) {
                    updateLyricState()
                }
            }
        }
        unlockRecovery450 = pass1
        unlockRecovery1200 = pass2
        handler.postDelayed(pass1, 450L)
        handler.postDelayed(pass2, 1200L)
    }

    inner class ScreenLockReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    cancelUnlockRecovery()
                    lastUserPresentWallMs = 0L
                    isScreenLocked = true
                    "isScreenLocked: true (ACTION_SCREEN_OFF)".log()
                    if (config.hideLyricWhenLockScreen) {
                        updateLyricState(showLyric = false)
                    }
                }

                Intent.ACTION_USER_PRESENT -> {
                    lastUserPresentWallMs = SystemClock.elapsedRealtime()
                    isScreenLocked = false
                    "isScreenLocked: false (ACTION_USER_PRESENT)".log()
                    ensureSuperLyricRegistered(pullLatest = true, retriesLeft = 3, forceRebind = false)
                    if (isMusicPlaying && lastLyric.isNotEmpty()) {
                        updateLyricState()
                    }
                    scheduleUnlockRecovery()
                }

                Intent.ACTION_SCREEN_ON -> {
                    isScreenLocked = isActuallyScreenLocked()
                    "isScreenLocked: $isScreenLocked (ACTION_SCREEN_ON)".log()
                    if (!isScreenLocked) {
                        ensureSuperLyricRegistered(pullLatest = true, retriesLeft = 2, forceRebind = false)
                        if (isMusicPlaying && lastLyric.isNotEmpty()) {
                            updateLyricState()
                        }
                    }
                    // Also schedule recovery in case screen woke before lock delay or unlocked without ACTION_USER_PRESENT.
                    scheduleUnlockRecovery()
                }
            }
        }
    }
}

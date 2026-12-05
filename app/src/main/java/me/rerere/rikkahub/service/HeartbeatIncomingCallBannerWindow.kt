package me.rerere.rikkahub.service

import android.app.KeyguardManager
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.MainThread
import me.rerere.rikkahub.R
import org.koin.core.context.GlobalContext
import kotlin.math.abs
import kotlin.math.roundToInt

internal object HeartbeatIncomingCallBannerWindow {
    private const val TAG = "VoiceCallFlow"
    private var visible: Banner? = null
    private var dismissedInvitationId: String? = null
    private var failedInvitationId: String? = null

    /** A user-dismissed banner still handles presentation, so a refresh does not raise a second alert. */
    @MainThread
    fun show(context: Context, invitation: VoiceCallInviteDeadline, onPresentationLost: () -> Unit): Boolean {
        val id = invitation.id
        if (dismissedInvitationId == id) return true
        if (failedInvitationId == id) return false
        if (visible?.invitationId == id) return true
        val appContext = context.applicationContext
        if (invitation.heartbeatCaller == null || !isUnlockedAndInteractive(appContext)) return false
        if (!Settings.canDrawOverlays(appContext)) return false
        visible?.let { hide(it.invitationId) }
        var banner: Banner? = null
        return try {
            val windowContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val display = appContext.getSystemService(DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return false
                appContext.createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            } else {
                appContext
            }
            val windows = windowContext.getSystemService(WindowManager::class.java) ?: return false
            val newBanner = Banner(windowContext, windows, invitation, onPresentationLost)
            banner = newBanner
            newBanner.attach()
            visible = newBanner
            Log.i(TAG, "heartbeat overlay shown")
            true
        } catch (error: RuntimeException) {
            banner?.close()
            Log.w(TAG, "heartbeat overlay attach rejected error=${error::class.simpleName}")
            false
        }
    }

    @MainThread
    fun hide(invitationId: String) {
        val banner = visible?.takeIf { it.invitationId == invitationId } ?: return
        visible = null
        banner.close()
    }

    private fun dismiss(id: String) {
        if (visible?.invitationId != id) return
        dismissedInvitationId = id
        hide(id)
    }

    private class Banner(
        private val context: Context,
        private val windows: WindowManager,
        private val invitation: VoiceCallInviteDeadline,
        private val onPresentationLost: () -> Unit,
    ) : ComponentCallbacks {
        val invitationId: String get() = invitation.id
        private var attached = false
        private var configurationListenerRegistered = false
        private val view = heartbeatCallCard(
            context,
            invitation.heartbeatCaller?.name.orEmpty(),
            expanded = false,
            onDecline = {
                hide(invitation.id)
                GlobalContext.getOrNull()?.get<ChatService>()?.declineHeartbeatVoiceCall(invitation.id)
            },
            onAnswer = {
                val intent = VoiceCallNotifications.heartbeatAnswerIntent(context, invitation)
                if (intent != null) {
                    try {
                        context.applicationContext.startActivity(intent)
                        // Foreground lifecycle hides the banner when RouteActivity starts. Some ROMs
                        // can discard the launch without throwing, in which case the actions remain available.
                    } catch (error: RuntimeException) {
                        Log.w(TAG, "heartbeat overlay answer rejected error=${error::class.simpleName}")
                    }
                }
            },
        ).apply {
            setOnClickListener { dismiss(invitation.id) }
            installUpwardDismissGesture()
        }
        private val layout = WindowManager.LayoutParams(
            0,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }

        fun attach() {
            setWindowGeometry()
            view.setOnApplyWindowInsetsListener { _, insets ->
                view.post { refreshSize() }
                insets
            }
            windows.addView(view, layout)
            attached = true
            context.registerComponentCallbacks(this)
            configurationListenerRegistered = true
            view.requestApplyInsets()
        }

        fun close() {
            if (configurationListenerRegistered) {
                runCatching { context.unregisterComponentCallbacks(this) }
                configurationListenerRegistered = false
            }
            if (!attached && !view.isAttachedToWindow) return
            attached = false
            runCatching { windows.removeViewImmediate(view) }
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            view.post { refreshSize() }
        }

        override fun onLowMemory() = Unit

        private fun refreshSize() {
            if (!attached) return
            try {
                if (setWindowGeometry()) windows.updateViewLayout(view, layout)
            } catch (error: RuntimeException) {
                Log.w(TAG, "heartbeat overlay resize rejected error=${error::class.simpleName}")
                failedInvitationId = invitation.id
                hide(invitation.id)
                onPresentationLost()
            }
        }

        @Suppress("DEPRECATION")
        private fun setWindowGeometry(): Boolean {
            val boundsWidth: Int
            val insetLeft: Int
            val insetRight: Int
            val insetTop: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val metrics = windows.currentWindowMetrics
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                boundsWidth = metrics.bounds.width()
                insetLeft = insets.left
                insetRight = insets.right
                insetTop = insets.top
            } else {
                val statusBar = context.resources.getIdentifier("status_bar_height", "dimen", "android")
                val statusHeight = if (statusBar == 0) 0 else context.resources.getDimensionPixelSize(statusBar)
                val cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    view.rootWindowInsets?.displayCutout
                } else {
                    null
                }
                boundsWidth = context.resources.displayMetrics.widthPixels
                insetLeft = cutout?.safeInsetLeft ?: 0
                insetRight = cutout?.safeInsetRight ?: 0
                insetTop = maxOf(statusHeight, cutout?.safeInsetTop ?: 0)
            }
            val width = (boundsWidth - insetLeft - insetRight - context.heartbeatCallDp(24))
                .coerceAtMost(context.heartbeatCallDp(420))
            val x = (insetLeft - insetRight) / 2
            val y = insetTop + context.heartbeatCallDp(8)
            check(width > 0)
            if (layout.width == width && layout.x == x && layout.y == y) return false
            layout.width = width
            layout.x = x
            layout.y = y
            return true
        }
    }
}

internal fun isUnlockedAndInteractive(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

internal fun heartbeatCallCard(
    context: Context,
    caller: String,
    expanded: Boolean,
    onDecline: () -> Unit,
    onAnswer: () -> Unit,
): LinearLayout = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    val inset = context.heartbeatCallDp(if (expanded) 24 else 12)
    setPadding(inset, inset, inset, inset)
    background = callShape(Color.rgb(25, 33, 45), context.heartbeatCallDp(24).toFloat())
    elevation = context.heartbeatCallDp(6).toFloat()
    val identity = LinearLayout(context).apply {
        orientation = if (expanded) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = if (expanded) Gravity.CENTER else Gravity.CENTER_VERTICAL
    }
    val avatarSize = context.heartbeatCallDp(if (expanded) 72 else 42)
    val initial = caller.trim().let { if (it.isEmpty()) "•" else it.substring(0, it.offsetByCodePoints(0, 1)) }
    identity.addView(TextView(context).apply {
        text = initial
        textSize = if (expanded) 27f else 18f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(223, 231, 255))
        background = callShape(Color.rgb(56, 72, 117), avatarSize / 2f)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(avatarSize, avatarSize))
    val identityText = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        if (expanded) gravity = Gravity.CENTER
        addView(TextView(context).apply {
            text = caller
            textSize = if (expanded) 25f else 17f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.WHITE)
            if (expanded) gravity = Gravity.CENTER
        })
        addView(TextView(context).apply {
            text = context.getText(R.string.notification_voice_call_default_reason)
            textSize = if (expanded) 15f else 13f
            setTextColor(Color.rgb(201, 210, 229))
            if (expanded) gravity = Gravity.CENTER
        })
    }
    identity.addView(identityText, LinearLayout.LayoutParams(
        if (expanded) LinearLayout.LayoutParams.MATCH_PARENT else 0,
        LinearLayout.LayoutParams.WRAP_CONTENT,
        if (expanded) 0f else 1f,
    ).apply {
        if (expanded) topMargin = context.heartbeatCallDp(14) else marginStart = context.heartbeatCallDp(10)
    })
    addView(identity, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    addView(LinearLayout(context).apply {
        gravity = if (expanded) Gravity.CENTER else Gravity.END
        val decline = callButton(context, R.string.heartbeat_voice_call_decline, Color.rgb(125, 44, 67), onDecline)
        val answer = callButton(context, R.string.heartbeat_voice_call_answer, Color.rgb(18, 103, 82), onAnswer)
        val weight = if (expanded) 1f else 0f
        val width = if (expanded) 0 else LinearLayout.LayoutParams.WRAP_CONTENT
        addView(decline, LinearLayout.LayoutParams(width, LinearLayout.LayoutParams.WRAP_CONTENT, weight))
        addView(answer, LinearLayout.LayoutParams(width, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
            marginStart = context.heartbeatCallDp(8)
        })
    }, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = context.heartbeatCallDp(if (expanded) 24 else 8) })
}

private fun callButton(context: Context, label: Int, color: Int, action: () -> Unit) = Button(context).apply {
    setText(label)
    setAllCaps(false)
    setTextColor(Color.WHITE)
    textSize = 14f
    minimumHeight = context.heartbeatCallDp(48)
    minimumWidth = context.heartbeatCallDp(64)
    val horizontal = context.heartbeatCallDp(12)
    setPadding(horizontal, context.heartbeatCallDp(4), horizontal, context.heartbeatCallDp(4))
    backgroundTintList = null
    background = RippleDrawable(
        ColorStateList.valueOf(Color.argb(45, 255, 255, 255)),
        callShape(color, context.heartbeatCallDp(16).toFloat()),
        null,
    )
    setOnClickListener { action() }
}

private fun callShape(color: Int, radius: Float) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
}

internal fun Context.heartbeatCallDp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

private fun View.installUpwardDismissGesture() {
    var startX = 0f
    var startY = 0f
    val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    val swipeDistance = context.heartbeatCallDp(24)
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
            }
            MotionEvent.ACTION_UP -> {
                val dx = abs(event.rawX - startX)
                val dy = event.rawY - startY
                if ((dx <= touchSlop && abs(dy) <= touchSlop) || (dy < -swipeDistance && abs(dy) > dx)) {
                    view.performClick()
                }
            }
        }
        true
    }
}

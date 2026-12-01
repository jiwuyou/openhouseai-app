package com.wuxianpi.openhouse.feature

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.wuxianpi.openhouse.feature.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A bounded, in-app first-use guide that never covers DeepSeek's bottom tabs. */
class FirstUseGuideOverlay(
    context: Context,
    private val callbacks: Callbacks,
) : FrameLayout(context) {
    enum class Step { INTRO, LOGIN, BALANCE, RECHARGE, API_KEYS, PASTE_KEY, ENTER_RESCUE, BACKGROUND }

    interface Callbacks {
        fun openDeepSeekLogin()
        fun openDeepSeekApiKeys()
        fun openDeepSeekUsage()
        fun openDeepSeekRecharge()
        fun openRescue()
        fun isBackgroundRunningAllowed(): Boolean
        fun requestBackgroundRunning()
        fun onDismissGuide()
    }

    private val card = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(10), dp(16), dp(14))
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.oh_panel))
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), ContextCompat.getColor(context, R.color.oh_border))
        }
        elevation = dp(8).toFloat()
    }
    private val header = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val dragHandle = TextView(context).apply {
        text = "⠿  首次使用引导"
        setTextColor(ContextCompat.getColor(context, R.color.oh_text))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, 0, 0, dp(8))
        layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener { if (isExpanded) collapse() else expand() }
    }
    private val closeButton = TextView(context).apply {
        text = "×"
        setTextColor(ContextCompat.getColor(context, R.color.oh_text))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        gravity = Gravity.CENTER
        contentDescription = "退出首次安装引导"
        setPadding(dp(8), 0, 0, dp(8))
        setOnClickListener { confirmDismiss() }
    }
    private val status = TextView(context).apply {
        setTextColor(ContextCompat.getColor(context, R.color.oh_text_secondary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setLineSpacing(0f, 1.15f)
    }
    private val actions = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private var editKey: EditText? = null
    private var step = Step.INTRO
    private var isExpanded = true
    private var downX = 0f
    private var downY = 0f
    private var startX = 0f
    private var startY = 0f
    private var dragging = false
    private val stateStore = FirstUseGuideStateStore(context)

    init {
        visibility = View.GONE
        addView(card, FrameLayout.LayoutParams(dp(304), LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            rightMargin = dp(12)
        })
        header.addView(dragHandle)
        header.addView(closeButton, LinearLayout.LayoutParams(dp(32), dp(42)))
        card.addView(header, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(status, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(actions, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        dragHandle.setOnTouchListener(::handleDrag)
        render()
    }

    fun show(initialStep: Step = stateStore.loadStep()) {
        step = initialStep
        stateStore.saveStep(step)
        isExpanded = true
        visibility = View.VISIBLE
        val params = card.layoutParams as FrameLayout.LayoutParams
        params.width = dp(304)
        params.height = LayoutParams.WRAP_CONTENT
        card.layoutParams = params
        dragHandle.text = "⠿  首次使用引导"
        status.visibility = View.VISIBLE
        actions.visibility = View.VISIBLE
        card.visibility = View.VISIBLE
        post { placeDefaultIfNeeded() }
        render()
    }

    fun hide() {
        visibility = View.GONE
        editKey = null
    }

    fun setStep(next: Step) {
        step = next
        stateStore.saveStep(next)
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
        render()
    }

    fun step(): Step = step

    fun refreshStatus() {
        if (visibility == View.VISIBLE) render()
    }

    private fun render() {
        status.text = when (step) {
            Step.BACKGROUND -> if (callbacks.isBackgroundRunningAllowed()) {
                "系统已允许 OpenHouse 忽略电池优化。Android 或手机厂商仍可能结束后台进程；这不能保证服务永不被回收。接下来配置 DeepSeek。"
            } else {
                "建议允许 OpenHouse 在后台运行，减少服务被暂停的情况。拒绝或跳过后仍可继续前台使用，但切到后台时服务可能暂停或被系统结束。"
            }
            Step.INTRO -> "进入维修助手后可直接通过 DeepSeek 账号授权。无需先创建 API Key；Key 仅作为独立备用配置。"
            Step.LOGIN -> "请先登录 DeepSeek。登录完成后返回这里继续。"
            Step.BALANCE -> "请确认账户中有可用余额。OpenHouse 不读取 DeepSeek 私有支付接口。"
            Step.RECHARGE -> "账户余额不足或无法确认，请先完成充值。"
            Step.API_KEYS -> "请创建一个 API Key，复制完整密钥后返回这里。"
            Step.PASTE_KEY -> "API Key 是独立备用方式。请在维修助手的模型设置中输入；首启引导不接收或传递密钥。"
            Step.ENTER_RESCUE -> "进入维修助手后，点击顶部 DeepSeek 账号完成授权。"
        }
        actions.removeAllViews()
        editKey = null
        when (step) {
            Step.BACKGROUND -> {
                if (!callbacks.isBackgroundRunningAllowed()) {
                    addAction("打开后台运行设置") { callbacks.requestBackgroundRunning(); render() }
                    addAction("跳过并继续") { setStep(Step.INTRO) }
                } else {
                    addAction("继续配置 DeepSeek") { setStep(Step.INTRO) }
                }
            }
            Step.INTRO -> {
                addAction("进入维修助手登录 DeepSeek 账号") { setStep(Step.ENTER_RESCUE); callbacks.openRescue() }
                addAction("API Key 备用配置说明") { setStep(Step.PASTE_KEY) }
            }
            Step.LOGIN -> {
                addAction("打开 DeepSeek 登录页面") { callbacks.openDeepSeekLogin() }
                addAction("我已经登录，查看余额") { setStep(Step.BALANCE); callbacks.openDeepSeekUsage() }
            }
            Step.BALANCE -> {
                addAction("查看余额") { callbacks.openDeepSeekUsage() }
                addAction("去充值") { setStep(Step.RECHARGE); callbacks.openDeepSeekRecharge() }
                addAction("余额已足够，打开 API Keys") { setStep(Step.API_KEYS); callbacks.openDeepSeekApiKeys() }
            }
            Step.RECHARGE -> {
                addAction("选择充值方式") { callbacks.openDeepSeekRecharge() }
                addAction("我已完成充值，打开 API Keys") { setStep(Step.API_KEYS); callbacks.openDeepSeekApiKeys() }
            }
            Step.API_KEYS -> {
                addAction("打开 API Keys 页面") { callbacks.openDeepSeekApiKeys() }
                addAction("我已经复制，粘贴 Key") { setStep(Step.PASTE_KEY) }
            }
            Step.PASTE_KEY -> {
                addAction("进入维修助手，在模型设置中配置备用 Key") { callbacks.openRescue() }
            }
            Step.ENTER_RESCUE -> addAction("返回首次使用说明") { setStep(Step.INTRO) }
        }
        addAction("收起") { collapse() }
        addAction("退出引导") { confirmDismiss() }
        card.visibility = if (isExpanded) View.VISIBLE else View.GONE
    }

    private fun addAction(label: String, action: () -> Unit) {
        actions.addView(Button(context).apply {
            text = label
            isAllCaps = false
            setTextColor(ContextCompat.getColor(context, R.color.oh_text))
            setBackgroundResource(R.drawable.oh_button_background)
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(44)).apply {
            topMargin = dp(6)
        })
    }

    private fun pasteClipboard(input: EditText) {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val text = manager.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        if (text.isBlank()) input.error = "剪贴板没有可用内容" else input.setText(text.trim())
    }

    private fun collapse() {
        isExpanded = false
        card.visibility = View.GONE
        val params = card.layoutParams as FrameLayout.LayoutParams
        params.width = dp(54)
        params.height = dp(54)
        card.layoutParams = params
        card.visibility = View.VISIBLE
        dragHandle.text = "引导"
        status.visibility = View.GONE
        actions.visibility = View.GONE
    }

    private fun expand() {
        isExpanded = true
        val params = card.layoutParams as FrameLayout.LayoutParams
        params.width = dp(304)
        params.height = LayoutParams.WRAP_CONTENT
        card.layoutParams = params
        dragHandle.text = "⠿  首次使用引导"
        status.visibility = View.VISIBLE
        actions.visibility = View.VISIBLE
        render()
    }

    private fun confirmDismiss() {
        AlertDialog.Builder(context)
            .setTitle("退出首次安装引导？")
            .setMessage(
                "首次安装尚未完成。现在退出后，WuxianPi 可能无法使用。\n\n" +
                    "以后可从左上角侧栏 → 首次使用重新打开引导；进入维修模式后，也可从首次安装入口继续。",
            )
            .setNegativeButton("继续引导", null)
            .setPositiveButton("确认退出") { _, _ ->
                stateStore.markPaused()
                callbacks.onDismissGuide()
                hide()
            }
            .show()
    }

    private fun handleDrag(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX; downY = event.rawY
                startX = card.translationX; startY = card.translationY
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX; val dy = event.rawY - downY
                if (!dragging && (abs(dx) > dp(6) || abs(dy) > dp(6))) dragging = true
                if (dragging) {
                    card.translationX = startX + dx
                    card.translationY = startY + dy
                    clampCard()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) snapCard()
                else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    if (isExpanded) collapse() else expand()
                }
                return true
            }
        }
        return false
    }

    private fun placeDefaultIfNeeded() {
        if (card.translationX == 0f && card.translationY == 0f) {
            card.translationX = 0f
            card.translationY = 0f
            clampCard()
        }
    }

    private fun snapCard() {
        clampCard()
        val parentWidth = width.toFloat()
        val cardWidth = card.width.toFloat()
        val target = if (card.translationX + cardWidth / 2f > parentWidth / 2f) {
            0f
        } else {
            -(parentWidth - cardWidth - dp(12))
        }
        animate().setDuration(150).translationX(target).start()
    }

    private fun clampCard() {
        val safeBottom = dp(88)
        val maxX = 0f
        val minX = -(width - card.width - dp(12)).toFloat().coerceAtLeast(0f)
        val maxY = (height - card.height - safeBottom).toFloat().coerceAtLeast(0f)
        val minY = dp(12).toFloat()
        card.translationX = min(maxX, max(minX, card.translationX))
        card.translationY = min(maxY, max(minY, card.translationY))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}

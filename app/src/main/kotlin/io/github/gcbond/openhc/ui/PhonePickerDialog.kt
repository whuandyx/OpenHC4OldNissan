package io.github.gcbond.openhc.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import io.github.gcbond.openhc.wireless.AnwPhoneChoices
import io.github.gcbond.openhc.wireless.PhoneLabel

/** A row has exactly one action. Removal requires a separate mode and a confirmation. */
internal class PhonePickerDialog(
    private val host: Activity,
    known: List<String>,
    private val connect: (String) -> Unit,
    private val scan: () -> Unit,
    private val forget: (String) -> Unit,
) : Dialog(host) {
    private var phones = known.reversed()
    private val names = phones.associateWith { PhoneLabel.of(host, it) }
    private var editing = false
    private var pending: String? = null

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setCanceledOnTouchOutside(true)
        setOnKeyListener { _, code, event ->
            if (code != KeyEvent.KEYCODE_BACK || !editing) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) goBack()
            true
        }
        render()
    }

    override fun onStart() {
        super.onStart()
        val width = minOf(host.dp(600f), (host.resources.displayMetrics.widthPixels * 0.90f).toInt())
        window?.setLayout(width, WRAP_CONTENT)
    }

    private fun goBack() {
        when {
            pending != null -> pending = null
            editing -> editing = false
            else -> return dismiss()
        }
        render()
    }

    private fun render(): Unit = with(context) {
        val selected = pending
        val pad = dp(22f)
        val panel = column().apply {
            background = roundedBackground(Palette.Card, 24f, Palette.CardBorder)
            setPadding(pad, pad, pad, pad)
        }
        val title = when {
            selected != null -> "移除回连记录？"
            editing -> "管理手机"
            else -> "选择手机回连"
        }
        panel.addView(textView(title, 23f, bold = true))
        val list = column()
        val footer = row().apply { gravity = Gravity.CENTER_VERTICAL }
        fun button(label: String, action: () -> Unit) = pillButton(host, label, primary = false, onClick = action).apply {
            minWidth = dp(104f)
            minHeight = dp(52f)
        }
        if (selected != null) {
            list.addView(textView(names.getValue(selected) + "  ·  " + AnwPhoneChoices.suffix(phones, selected), 19f, bold = true))
            list.addView(textView("仅移除 OpenHC 回连记录，保留原厂蓝牙配对和 HiCar 认证。", 16f, Palette.Text2)
                .apply { setPadding(0, dp(12f), 0, 0) })
            footer.addView(button("取消") { goBack() })
        } else if (phones.isEmpty()) {
            list.addView(textView("还没有连接过手机，请先扫码。", 18f, Palette.Text2))
            footer.addView(button("关闭") { dismiss() })
        } else {
            phones.forEachIndexed { index, address ->
                val recent = index == 0 && !editing
                val suffix = AnwPhoneChoices.suffix(phones, address)
                val item = row().apply {
                    minimumHeight = dp(84f)
                    setPadding(dp(20f), dp(14f), dp(20f), dp(14f))
                    background = StateListDrawable().apply {
                        addState(intArrayOf(android.R.attr.state_pressed), roundedBackground(Palette.Button, 16f))
                        addState(intArrayOf(android.R.attr.state_focused), roundedBackground(Palette.Tint, 16f, Palette.Accent))
                        addState(intArrayOf(), roundedBackground(if (recent) Palette.Tint else Palette.Background, 16f))
                    }
                    isFocusable = true
                }
                val info = column()
                info.addView(textView(names.getValue(address), 21f, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                val detail = (if (recent) "上次连接   ·   " else "") + "蓝牙尾号  $suffix"
                info.addView(textView(detail, 15f, Palette.Text2).apply { setPadding(0, dp(6f), 0, 0) })
                item.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                item.addView(textView(if (editing) "移除…" else "回连", 18f,
                    if (editing) Palette.Warn else Palette.Accent, true).apply { setPadding(dp(12f), 0, 0, 0) })
                item.setOnClickListener {
                    if (!isShowing || !item.isShown) return@setOnClickListener
                    if (editing) {
                        pending = address
                        render()
                    } else {
                        dismiss()
                        connect(address)
                    }
                }
                list.addView(item, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (index > 0) topMargin = dp(12f)
                })
            }
            if (!editing) footer.addView(button("管理手机") { editing = true; render() })
        }
        panel.addView(ScrollView(host).apply { addView(list) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f).apply {
                topMargin = dp(18f)
                bottomMargin = dp(20f)
            })
        footer.addView(android.view.View(host), LinearLayout.LayoutParams(0, 1, 1f))
        val action = when {
            selected != null -> button("确认移除") {
                if (pending == selected) {
                    pending = null
                    forget(selected)
                    phones = AnwPhoneChoices.without(phones, selected)
                    editing = phones.isNotEmpty()
                    render()
                }
            }.apply { setTextColor(Palette.Warn) }
            phones.isEmpty() -> button("扫码连接") { dismiss(); scan() }
            editing -> button("完成") { goBack() }
            else -> button("关闭") { dismiss() }
        }
        footer.addView(action)
        panel.addView(footer, MATCH_PARENT, WRAP_CONTENT)
        this@PhonePickerDialog.setContentView(panel)
    }
}

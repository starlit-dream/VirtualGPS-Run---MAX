package com.starlit.vrun.xposed

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.starlit.vrun.xposed.config.ConfigStore
import com.starlit.vrun.xposed.config.ModuleConfig

/**
 * 极简设置页：纯代码构建 View，不使用 Compose 与 XML 布局。
 * 可修改模拟开关、配速、闭环开关与路线 JSON。
 */
class SettingsActivity : Activity() {

    private lateinit var store: ConfigStore
    private lateinit var enabledSwitch: Switch
    private lateinit var paceInput: EditText
    private lateinit var loopSwitch: Switch
    private lateinit var routeInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        store = ConfigStore.local(this)
        val config = store.read()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }

        root.addView(TextView(this).apply {
            text = "VGPS Xposed 模块设置"
            textSize = 20f
        })

        enabledSwitch = Switch(this).apply {
            text = "启用模拟"
            isChecked = config.enabled
        }
        root.addView(enabledSwitch)

        loopSwitch = Switch(this).apply {
            text = "闭环路线（每圈轻微偏移）"
            isChecked = config.loop
        }
        root.addView(loopSwitch)

        root.addView(TextView(this).apply {
            text = "配速（秒/公里）"
            setPadding(0, dp(12), 0, 0)
        })
        paceInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(config.paceSecPerKm.toString())
        }
        root.addView(paceInput)

        root.addView(TextView(this).apply {
            text = "路线 JSON（留空使用内置矩形路线）"
            setPadding(0, dp(12), 0, 0)
        })
        routeInput = EditText(this).apply {
            minLines = 4
            gravity = android.view.Gravity.TOP
            setText(config.routeJson)
        }
        root.addView(
            routeInput,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(160),
            ),
        )

        root.addView(
            Button(this).apply {
                text = "保存"
                setOnClickListener { save() }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16) },
        )

        setContentView(
            ScrollView(this).apply {
                addView(root)
            },
        )
    }

    private fun save() {
        val pace = paceInput.text.toString().toIntOrNull()
            ?.coerceIn(ConfigStore.MIN_PACE, ConfigStore.MAX_PACE)
            ?: ConfigStore.DEFAULT_PACE

        val config = ModuleConfig(
            enabled = enabledSwitch.isChecked,
            paceSecPerKm = pace,
            loop = loopSwitch.isChecked,
            routeJson = routeInput.text.toString(),
        )
        store.write(config)
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}

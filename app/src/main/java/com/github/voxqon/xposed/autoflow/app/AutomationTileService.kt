package com.github.voxqon.xposed.autoflow.app

import android.app.Activity
import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.github.voxqon.xposed.autoflow.R
import com.google.android.material.button.MaterialButton

class AutomationTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        AutomationPauseUi.toggle(this)
        refresh()
    }

    private fun refresh() {
        val paused = AppPrefs.automationPaused(this)
        qsTile?.apply {
            label = if (paused) "恢复自动化" else "暂停自动化"
            state = if (paused) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            updateTile()
        }
    }
}

internal object AutomationPauseUi {
    fun toggle(context: Context) = AppPrefs.setAutomationPaused(context, !AppPrefs.automationPaused(context))

    fun bind(activity: Activity, onToggled: (() -> Unit)? = null) {
        activity.findViewById<TextView>(R.id.btnAutomationPause).setOnClickListener {
            toggle(activity)
            refresh(activity)
            onToggled?.invoke()
        }
        refresh(activity)
    }

    fun refresh(activity: Activity) {
        val paused = AppPrefs.automationPaused(activity)
        val view = activity.findViewById<TextView>(R.id.btnAutomationPause)
        view.text = when {
            paused -> "已暂停 · 点击恢复"
            activity is MainActivity && activity.resources.configuration.fontScale > 1.3f -> "暂停"
            else -> "运行中 · 暂停"
        }
        if (activity is MainActivity) view.visibility = if (paused) View.GONE else View.VISIBLE
        if (view is MaterialButton) {
            val iconRes = if (paused) R.drawable.ic_play else R.drawable.ic_pause
            val colorRes = if (paused) R.color.accent_warning else R.color.accent_success
            val color = ContextCompat.getColor(activity, colorRes)
            view.setIconResource(iconRes)
            view.setIconTintResource(colorRes)
            view.setTextColor(color)
        }
        activity.findViewById<View?>(R.id.bannerAutomationPaused)?.visibility =
            if (paused) View.VISIBLE else View.GONE
    }
}

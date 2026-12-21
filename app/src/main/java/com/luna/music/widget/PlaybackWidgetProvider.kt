package com.luna.music.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.luna.music.MainActivity
import com.luna.music.R
import com.luna.music.playback.PlayerBridge

/**
 * 桌面播放控制小组件：显示当前歌曲 + 上一首 / 播放暂停 / 下一首，点击卡片打开应用。
 * 状态变化由 PlayerBridge 通过 [updateAll] 推送刷新。
 */
class PlaybackWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetIds.forEach { updateWidget(context, appWidgetManager, it) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val appCtx = context.applicationContext
        when (intent.action) {
            ACTION_TOGGLE -> {
                PlayerBridge.connect(appCtx)
                PlayerBridge.toggle()
            }
            ACTION_NEXT -> {
                PlayerBridge.connect(appCtx)
                PlayerBridge.next()
            }
            ACTION_PREV -> {
                PlayerBridge.connect(appCtx)
                PlayerBridge.previous()
            }
        }
        updateAll(appCtx)
    }

    companion object {
        const val ACTION_TOGGLE = "com.luna.music.widget.TOGGLE"
        const val ACTION_NEXT = "com.luna.music.widget.NEXT"
        const val ACTION_PREV = "com.luna.music.widget.PREV"

        fun updateAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(context, PlaybackWidgetProvider::class.java))
            if (ids.isEmpty()) return
            ids.forEach { updateWidget(context, mgr, it) }
        }

        private fun updateWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val song = PlayerBridge.currentSong.value
            val playing = PlayerBridge.isPlaying.value
            val views = RemoteViews(context.packageName, R.layout.widget_playback)
            views.setTextViewText(R.id.widget_title, song?.title ?: context.getString(R.string.app_name))
            views.setTextViewText(R.id.widget_artist, song?.artist ?: context.getString(R.string.widget_idle))
            views.setImageViewResource(
                R.id.widget_toggle,
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            )
            views.setOnClickPendingIntent(R.id.widget_prev, broadcast(context, ACTION_PREV, 101))
            views.setOnClickPendingIntent(R.id.widget_toggle, broadcast(context, ACTION_TOGGLE, 102))
            views.setOnClickPendingIntent(R.id.widget_next, broadcast(context, ACTION_NEXT, 103))
            views.setOnClickPendingIntent(R.id.widget_root, openApp(context, 104))
            mgr.updateAppWidget(widgetId, views)
        }

        private fun broadcast(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, PlaybackWidgetProvider::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun openApp(context: Context, requestCode: Int): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
            return PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}

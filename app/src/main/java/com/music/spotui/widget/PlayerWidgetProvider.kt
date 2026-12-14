package com.music.spotui.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.widget.RemoteViews
import androidx.media3.session.MediaController
import androidx.palette.graphics.Palette
import androidx.media3.session.SessionToken
import com.bumptech.glide.Glide
import com.music.spotui.MainActivity
import com.music.spotui.R
import com.music.spotui.di.CurrentSongState
import com.music.spotui.ui.notification.PlaybackService
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Home-screen widget: cover, title/artist and previous / play-pause / next.
 *
 * It renders from [CurrentSongState] (refreshed by [requestUpdate], which the state
 * holder calls on every track / play-state change) and sends the buttons through a
 * [MediaController] on [PlaybackService], so next/previous use the in-app queue exactly
 * like the notification and Android Auto do.
 */
class PlayerWidgetProvider : AppWidgetProvider() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface StateEntryPoint {
        fun currentSongState(): CurrentSongState
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        requestUpdate(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_PREV, ACTION_PLAY_PAUSE, ACTION_NEXT -> handleControl(context, intent.action!!)
            else -> super.onReceive(context, intent)
        }
    }

    private fun handleControl(context: Context, action: String) {
        val app = context.applicationContext
        val pending = goAsync()
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            try {
                val controller = future.get()
                when (action) {
                    ACTION_PREV -> controller.seekToPrevious()
                    ACTION_NEXT -> controller.seekToNext()
                    else -> if (controller.isPlaying) controller.pause() else controller.play()
                }
                // Commands are queued to the session; release once they are sent.
                MediaController.releaseFuture(future)
            } catch (e: Exception) {
                // No live player (app was killed): open the app instead of doing nothing.
                openApp(app)
            } finally {
                pending.finish()
            }
        }, ContextCompatExecutor)
    }

    private fun openApp(context: Context) {
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    companion object {
        const val ACTION_PREV = "com.music.spotui.widget.PREV"
        const val ACTION_PLAY_PAUSE = "com.music.spotui.widget.PLAY_PAUSE"
        const val ACTION_NEXT = "com.music.spotui.widget.NEXT"

        private val ContextCompatExecutor = java.util.concurrent.Executor { it.run() }
        private val worker = Executors.newSingleThreadExecutor()
        private const val COVER_PX = 256
        private const val DEFAULT_BG = 0xFF202020.toInt()
        @Volatile private var cachedBg: Int = DEFAULT_BG

        // Cover is only re-downloaded when the URL changes.
        @Volatile private var cachedCoverUrl: String = ""
        @Volatile private var cachedCover: Bitmap? = null

        /** Re-render every placed widget from the current playback state. Cheap when none are placed. */
        fun requestUpdate(context: Context) {
            val app = context.applicationContext
            val manager = AppWidgetManager.getInstance(app)
            val ids = manager.getAppWidgetIds(ComponentName(app, PlayerWidgetProvider::class.java))
            if (ids.isEmpty()) return
            worker.execute {
                runCatching { render(app, manager, ids) }
            }
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val state = EntryPointAccessors
                .fromApplication(context, StateEntryPoint::class.java)
                .currentSongState()
            val title = state.title.value
            val artist = state.singer.value
            val coverUrl = state.coverUri.value
            val playing = state.playingState.value
            val hasTrack = title.isNotBlank()

            val views = RemoteViews(context.packageName, R.layout.widget_player)
            views.setTextViewText(
                R.id.widget_title,
                if (hasTrack) title else context.getString(R.string.widget_nothing_playing),
            )
            views.setTextViewText(
                R.id.widget_artist,
                if (hasTrack) artist else context.getString(R.string.widget_open_app),
            )
            views.setImageViewResource(
                R.id.widget_play,
                if (playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
            )

            val cover = if (hasTrack) loadCover(context, coverUrl) else null
            if (cover != null) views.setImageViewBitmap(R.id.widget_cover, cover)
            else views.setImageViewResource(R.id.widget_cover, R.mipmap.ic_launcher)
            // Background follows the cover (dark shade of its dominant colour).
            views.setInt(R.id.widget_bg, "setColorFilter", if (cover != null) cachedBg else DEFAULT_BG)

            views.setOnClickPendingIntent(R.id.widget_prev, controlIntent(context, ACTION_PREV, 1))
            views.setOnClickPendingIntent(R.id.widget_play, controlIntent(context, ACTION_PLAY_PAUSE, 2))
            views.setOnClickPendingIntent(R.id.widget_next, controlIntent(context, ACTION_NEXT, 3))
            val open = PendingIntent.getActivity(
                context, 4,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            views.setOnClickPendingIntent(R.id.widget_cover, open)
            views.setOnClickPendingIntent(R.id.widget_title, open)
            views.setOnClickPendingIntent(R.id.widget_artist, open)

            manager.updateAppWidget(ids, views)
        }

        private fun controlIntent(context: Context, action: String, code: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context, code,
                Intent(context, PlayerWidgetProvider::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        private fun loadCover(context: Context, url: String): Bitmap? {
            if (url.isBlank()) return null
            if (url == cachedCoverUrl) return cachedCover
            val bitmap = runCatching {
                Glide.with(context).asBitmap().load(url)
                    .submit(COVER_PX, COVER_PX).get(10, TimeUnit.SECONDS)
            }.getOrNull()
            cachedBg = bitmap?.let { darkShade(it) } ?: DEFAULT_BG
            cachedCover = bitmap?.let { rounded(it) }
            cachedCoverUrl = url
            return cachedCover
        }

        /** A dark, slightly desaturated version of the cover's dominant colour, so white text stays readable. */
        private fun darkShade(src: Bitmap): Int {
            val base = runCatching {
                val p = Palette.from(src).maximumColorCount(12).generate()
                p.getDarkMutedColor(p.getMutedColor(p.getDominantColor(DEFAULT_BG)))
            }.getOrDefault(DEFAULT_BG)
            val hsv = FloatArray(3)
            Color.colorToHSV(base, hsv)
            hsv[1] = (hsv[1] * 0.8f).coerceAtMost(0.7f)
            hsv[2] = hsv[2].coerceIn(0.18f, 0.36f)
            return Color.HSVToColor(hsv)
        }

        /** Rounded square, since RemoteViews can't clip an ImageView on every API level. */
        private fun rounded(src: Bitmap): Bitmap {
            val size = minOf(src.width, src.height)
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = BitmapShader(
                    Bitmap.createBitmap(src, (src.width - size) / 2, (src.height - size) / 2, size, size),
                    Shader.TileMode.CLAMP, Shader.TileMode.CLAMP,
                )
            }
            val r = size * 0.08f
            Canvas(out).drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), r, r, paint)
            return out
        }
    }
}

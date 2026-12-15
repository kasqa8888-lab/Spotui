package com.music.spotui.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import android.view.View
import android.widget.RemoteViews
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.palette.graphics.Palette
import com.bumptech.glide.Glide
import com.google.common.util.concurrent.ListenableFuture
import com.music.spotui.MainActivity
import com.music.spotui.R
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.CurrentSongState
import com.music.spotui.di.SongPlayer
import com.music.spotui.ui.notification.PlaybackService
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Home-screen widget: current track (cover, title, artist), a pill with previous /
 * play-pause / next, and a row of the last played tracks you can tap to play.
 *
 * Rendering reads [CurrentSongState] (refreshed through [onTrackChanged] /
 * [requestUpdate], which the state holder calls on every track / play-state change).
 * Transport buttons go through a [MediaController] on [PlaybackService], so next/previous
 * use the in-app queue exactly like the notification and Android Auto do.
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
            ACTION_PLAY_RECENT -> handleRecent(context, intent.getIntExtra(EXTRA_SONG_ID, Int.MIN_VALUE))
            else -> super.onReceive(context, intent)
        }
    }

    private fun handleControl(context: Context, action: String) {
        val app = context.applicationContext
        // App closed, nothing loaded: play pressed => shuffle the downloaded tracks.
        if (action == ACTION_PLAY_PAUSE && nothingLoaded(app) && shufflePlayDownloads(app)) return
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
                MediaController.releaseFuture(future)
            } catch (e: Exception) {
                // No live player (app was killed): open the app instead of doing nothing.
                openApp(app)
            } finally {
                pending.finish()
            }
        }, java.util.concurrent.Executor { it.run() })
    }

    private fun nothingLoaded(app: Context): Boolean =
        EntryPointAccessors.fromApplication(app, StateEntryPoint::class.java)
            .currentSongState().title.value.isBlank()

    /**
     * Starts a random downloaded track and queues the rest of them shuffled, without
     * showing the app: connecting the controller brings up [PlaybackService] (and the
     * player) in the background, then the queue is started exactly like the in-app
     * shuffle button does. Downloaded tracks play from local files, so this works
     * offline and starts fast. Returns false only if it couldn't even try.
     */
    private fun shufflePlayDownloads(app: Context): Boolean {
        val songs = com.music.spotui.data.preferences.getDownloadedSongs(app)
            .filter { com.music.spotui.data.preferences.downloadedPathForQuery(app, it.url) != null }
        if (songs.isEmpty()) {
            Toast.makeText(app, R.string.widget_no_downloads, Toast.LENGTH_LONG).show()
            return true
        }
        val pending = goAsync()
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            try {
                future.get() // connected: the service and the player are up
                val state = EntryPointAccessors.fromApplication(app, StateEntryPoint::class.java).currentSongState()
                val first = state.startShuffled(songs)
                if (first != null) {
                    SongPlayer.playSong(first.url, app)
                    state.updateSongState(first.coverUri, first.title, first.singer, true, first.id, 0, "Downloaded")
                }
                holdController(future)
            } catch (e: Exception) {
                openApp(app)
            } finally {
                pending.finish()
            }
        }, java.util.concurrent.Executor { it.run() })
        return true
    }

    /** A recently-played cover was tapped: queue the recent list and start that track. */
    private fun handleRecent(context: Context, songId: Int) {
        val app = context.applicationContext
        val recents = loadRecents(app)
        val idx = recents.indexOfFirst { it.id == songId }
        // Playback only runs inside the app process; if it isn't alive, open the app.
        if (idx < 0 || SongPlayer.exoPlayer == null) {
            openApp(app)
            return
        }
        val song = recents[idx]
        val state = EntryPointAccessors.fromApplication(app, StateEntryPoint::class.java).currentSongState()
        state.updateQueue(recents)
        state.updateSongState(song.coverUri, song.title, song.singer, true, song.id, idx, song.album)
        SongPlayer.playSong(song.url, app)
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
        const val ACTION_PLAY_RECENT = "com.music.spotui.widget.PLAY_RECENT"
        private const val EXTRA_SONG_ID = "song_id"

        private val worker = Executors.newSingleThreadExecutor()

        // Keeps the service bound while a widget-started queue spins up in the background
        // (so it is not torn down before playback begins), then lets go.
        private var heldController: ListenableFuture<MediaController>? = null
        private val mainHandler = Handler(Looper.getMainLooper())
        private val releaseHeld = Runnable {
            heldController?.let { MediaController.releaseFuture(it) }
            heldController = null
        }

        private fun holdController(future: ListenableFuture<MediaController>) {
            mainHandler.removeCallbacks(releaseHeld)
            heldController?.let { MediaController.releaseFuture(it) }
            heldController = future
            mainHandler.postDelayed(releaseHeld, 30_000)
        }
        private const val COVER_PX = 192
        private const val THUMB_PX = 192
        private const val DEFAULT_BG = 0xFF202020.toInt()
        private const val MAX_RECENTS = 8
        private const val SHOWN_RECENTS = 3
        private const val PREF = "player_widget"
        private const val KEY_RECENTS = "recents"

        private val recentIds = intArrayOf(
            R.id.widget_recent_0, R.id.widget_recent_1, R.id.widget_recent_2,
        )

        // Small caches so a track change doesn't re-decode every thumbnail.
        private val bitmapCache = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?) = size > 12
        }
        private val bgCache = HashMap<String, Int>()

        /** Called by the state holder when the current track / play state changes. */
        fun onTrackChanged(context: Context, track: SongsModel?, playing: Boolean) {
            if (track != null && playing && track.url.isNotBlank()) recordRecent(context, track)
            requestUpdate(context)
        }

        /** Re-render every placed widget from the current playback state. Cheap when none are placed. */
        fun requestUpdate(context: Context) {
            val app = context.applicationContext
            val manager = AppWidgetManager.getInstance(app)
            val ids = manager.getAppWidgetIds(ComponentName(app, PlayerWidgetProvider::class.java))
            if (ids.isEmpty()) return
            worker.execute { runCatching { render(app, manager, ids) } }
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val state = EntryPointAccessors
                .fromApplication(context, StateEntryPoint::class.java)
                .currentSongState()
            val title = state.title.value
            val artist = state.singer.value
            val coverUrl = state.coverUri.value
            val playing = state.playingState.value
            val currentId = state.songId.value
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

            val cover = if (hasTrack) loadRounded(context, coverUrl, COVER_PX) else null
            if (cover != null) views.setImageViewBitmap(R.id.widget_cover, cover)
            else views.setImageViewResource(R.id.widget_cover, R.mipmap.ic_launcher)
            // Background follows the cover (dark shade of its dominant colour).
            views.setInt(
                R.id.widget_bg, "setColorFilter",
                if (hasTrack) backgroundFor(context, coverUrl) else DEFAULT_BG,
            )

            // Last played tracks (not the one playing now); tap to play.
            val recents = loadRecents(context).filter { it.id != currentId }.take(SHOWN_RECENTS)
            recentIds.forEachIndexed { slot, viewId ->
                val song = recents.getOrNull(slot)
                val thumb = song?.let { loadRounded(context, it.coverUri, THUMB_PX) }
                if (song != null && thumb != null) {
                    views.setViewVisibility(viewId, View.VISIBLE)
                    views.setImageViewBitmap(viewId, thumb)
                    views.setOnClickPendingIntent(viewId, recentIntent(context, slot, song.id))
                } else {
                    views.setViewVisibility(viewId, View.INVISIBLE)
                }
            }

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
            views.setOnClickPendingIntent(R.id.widget_logo, open)

            manager.updateAppWidget(ids, views)
        }

        private fun controlIntent(context: Context, action: String, code: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context, code,
                Intent(context, PlayerWidgetProvider::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        private fun recentIntent(context: Context, slot: Int, songId: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context, 10 + slot,
                Intent(context, PlayerWidgetProvider::class.java)
                    .setAction(ACTION_PLAY_RECENT)
                    .putExtra(EXTRA_SONG_ID, songId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        // ── Recently played store ────────────────────────────────────────

        private fun recordRecent(context: Context, song: SongsModel) {
            val list = (listOf(song) + loadRecents(context).filter { it.id != song.id }).take(MAX_RECENTS)
            val arr = JSONArray()
            list.forEach {
                arr.put(JSONObject().apply {
                    put("id", it.id); put("title", it.title); put("album", it.album)
                    put("singer", it.singer); put("coverUri", it.coverUri); put("url", it.url)
                    put("spotifyTrackId", it.spotifyTrackId); put("explicit", it.explicit)
                    put("durationMs", it.durationMs)
                })
            }
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putString(KEY_RECENTS, arr.toString()).apply()
        }

        private fun loadRecents(context: Context): List<SongsModel> {
            val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getString(KEY_RECENTS, null) ?: return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).map {
                    val o = arr.getJSONObject(it)
                    SongsModel(
                        id = o.getInt("id"),
                        title = o.optString("title"),
                        album = o.optString("album"),
                        singer = o.optString("singer"),
                        coverUri = o.optString("coverUri"),
                        url = o.optString("url"),
                        spotifyTrackId = o.optString("spotifyTrackId"),
                        explicit = o.optBoolean("explicit"),
                        durationMs = o.optInt("durationMs"),
                    )
                }
            }.getOrDefault(emptyList())
        }

        // ── Images ───────────────────────────────────────────────────────

        private fun fetchRaw(context: Context, url: String, px: Int): Bitmap? = runCatching {
            Glide.with(context).asBitmap().load(url).submit(px, px).get(10, TimeUnit.SECONDS)
        }.getOrNull()

        private fun loadRounded(context: Context, url: String, px: Int): Bitmap? {
            if (url.isBlank()) return null
            val key = "$px|$url"
            synchronized(bitmapCache) { bitmapCache[key]?.let { return it } }
            val rounded = fetchRaw(context, url, px)?.let { rounded(it) } ?: return null
            synchronized(bitmapCache) { bitmapCache[key] = rounded }
            return rounded
        }

        private fun backgroundFor(context: Context, url: String): Int {
            if (url.isBlank()) return DEFAULT_BG
            synchronized(bgCache) { bgCache[url]?.let { return it } }
            val color = fetchRaw(context, url, COVER_PX)?.let { darkShade(it) } ?: return DEFAULT_BG
            synchronized(bgCache) {
                if (bgCache.size > 16) bgCache.clear()
                bgCache[url] = color
            }
            return color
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
            val r = size * 0.12f
            Canvas(out).drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), r, r, paint)
            return out
        }
    }
}

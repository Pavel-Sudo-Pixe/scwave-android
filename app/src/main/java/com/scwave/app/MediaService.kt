package com.scwave.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

object MediaBus {
    @Volatile var onCommand: ((String) -> Unit)? = null
}

class MediaService : Service() {

    companion object {
        private const val TAG = "MediaService"
        private const val CHANNEL_ID = "scwave_media"
        private const val NOTIF_ID = 1001
        private const val FALLBACK_TITLE = "Моя волна"

        @Volatile private var instance: MediaService? = null
        @Volatile private var title = ""
        @Volatile private var artist = ""
        @Volatile private var artUrl = ""
        @Volatile private var durationMs = 0L
        @Volatile private var liked = false
        @Volatile private var playing = false
        @Volatile private var artBitmap: Bitmap? = null

        private val artPool = Executors.newSingleThreadExecutor()

        /* Кэш обложек: ключ всегда https-URL, тот же, что и artUrl */
        private val artCache = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean =
                size > 30
        }

        fun updateState(
            ctx: Context,
            t: String,
            a: String,
            url: String,
            dur: Double,
            l: Boolean,
            p: Boolean
        ) {
            val safeUrl = url.replace("http://", "https://")
            val artChanged = safeUrl != artUrl

            title = t.ifEmpty { "Неизвестный трек" }
            artist = a.ifEmpty { "Неизвестный исполнитель" }
            durationMs = dur.toLong()
            liked = l
            playing = p

            if (artChanged) {
                artUrl = safeUrl
                artBitmap = null
                if (safeUrl.isNotEmpty()) {
                    val cached = synchronized(artCache) { artCache[safeUrl] }
                    if (cached != null) artBitmap = cached else loadArt(safeUrl)
                }
            }

            // Сервис уже работает в foreground, повторно стартовать его не нужно
            // (и из фона на Android 12+ это запрещено).
            if (instance == null) {
                try {
                    val intent = Intent(ctx, MediaService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        ctx.startForegroundService(intent)
                    } else {
                        ctx.startService(intent)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "startService failed", e)
                }
            }

            instance?.refresh()
        }

        fun setPlaying(p: Boolean) {
            if (playing == p) return
            playing = p
            instance?.refresh()
        }

        private fun loadArt(url: String) {
            artPool.execute {
                try {
                    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 10_000
                        readTimeout = 10_000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0")
                        setRequestProperty("Referer", "https://soundcloud.com/")
                    }
                    val code = conn.responseCode
                    if (code != HttpURLConnection.HTTP_OK) {
                        conn.disconnect()
                        Log.w(TAG, "art http $code: $url")
                        return@execute
                    }
                    val raw = conn.inputStream.use { BitmapFactory.decodeStream(it) }
                    conn.disconnect()
                    if (raw == null) return@execute

                    val max = 512
                    val scale = minOf(1f, max.toFloat() / maxOf(raw.width, raw.height))
                    val bmp = if (scale < 1f) {
                        Bitmap.createScaledBitmap(
                            raw,
                            (raw.width * scale).toInt().coerceAtLeast(1),
                            (raw.height * scale).toInt().coerceAtLeast(1),
                            true
                        )
                    } else raw

                    synchronized(artCache) { artCache[url] = bmp }

                    if (url == artUrl) {
                        artBitmap = bmp
                        instance?.refresh()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "art load failed: $url", e)
                }
            }
        }
    }

    private lateinit var session: MediaSession
    @Volatile private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()

        session = MediaSession(this, "SCWave").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { MediaBus.onCommand?.invoke("play") }
                override fun onPause() { MediaBus.onCommand?.invoke("pause") }
                override fun onSkipToNext() { MediaBus.onCommand?.invoke("next") }
                override fun onSkipToPrevious() { MediaBus.onCommand?.invoke("prev") }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cmd = intent?.getStringExtra("cmd") ?: ""
        when (cmd) {
            "play" -> MediaBus.onCommand?.invoke("play")
            "pause" -> MediaBus.onCommand?.invoke("pause")
            "playpause" -> MediaBus.onCommand?.invoke(if (playing) "pause" else "play")
            "next" -> MediaBus.onCommand?.invoke("next")
            "prev" -> MediaBus.onCommand?.invoke("prev")
            "like" -> MediaBus.onCommand?.invoke("like")
        }
        // Важно: refresh() вызывается всегда, даже без заголовка.
        // Иначе после перезапуска процесса startForeground не вызывается,
        // и Android убивает сервис с ForegroundServiceDidNotStartInTimeException.
        refresh()
        return START_NOT_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "Плеер", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Управление воспроизведением"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun openAppIntent(): PendingIntent {
        val i = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this, 0, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun actionIntent(cmd: String, reqCode: Int): PendingIntent {
        val i = Intent(this, MediaService::class.java).putExtra("cmd", cmd)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this, reqCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this, reqCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    private fun buildNotification(): Notification {
        val shownTitle = title.ifEmpty { FALLBACK_TITLE }
        val shownArtist = artist
        val isPlaying = playing
        val isLiked = liked
        val bitmap = artBitmap

        val state = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build()
        )

        if (title.isNotEmpty()) {
            val md = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, shownTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, shownArtist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
            bitmap?.let { md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
            session.setMetadata(md.build())
        }

        val prevAct = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_previous),
            "Назад",
            actionIntent("prev", 1)
        ).build()

        val playIcon = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playTitle = if (isPlaying) "Пауза" else "Играть"
        val playAct = Notification.Action.Builder(
            Icon.createWithResource(this, playIcon),
            playTitle,
            actionIntent("playpause", 2)
        ).build()

        val nextAct = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_next),
            "Дальше",
            actionIntent("next", 3)
        ).build()

        val likeIcon = if (isLiked) R.drawable.ic_like_filled else R.drawable.ic_like
        val likeTitle = if (isLiked) "Убрать лайк" else "Лайк"
        val likeAct = Notification.Action.Builder(
            Icon.createWithResource(this, likeIcon),
            likeTitle,
            actionIntent("like", 4)
        ).build()

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL_ID)
        else
            @Suppress("DEPRECATION") Notification.Builder(this)

        builder
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(shownTitle)
            .setContentText(shownArtist)
            .setContentIntent(openAppIntent())
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(isPlaying)
            .addAction(prevAct)
            .addAction(playAct)
            .addAction(nextAct)
            .addAction(likeAct)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        bitmap?.let { builder.setLargeIcon(it) }

        return builder.build()
    }

    /* Потокобезопасно: вызывается из JS-моста и из загрузчика обложек */
    @Synchronized
    fun refresh() {
        val notif = buildNotification()
        try {
            if (!foregroundStarted) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                foregroundStarted = true
            } else {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground/notify failed", e)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        instance = null
        foregroundStarted = false
        session.isActive = false
        session.release()
        super.onDestroy()
    }
}

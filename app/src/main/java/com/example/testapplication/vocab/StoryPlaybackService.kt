package com.example.testapplication.vocab

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * 故事朗读的播放服务。整篇故事是一个播放列表（一段一个 MediaItem），由 ExoPlayer 自己接续下一段，
 * 所以灭屏 / 退到后台后不依赖界面也能连播；MediaSessionService 负责前台通知、锁屏控制和耳机按键。
 *
 * 界面（StoryActivity）通过 MediaController 连接，只发指令、听状态。
 */
@OptIn(UnstableApi::class)
class StoryPlaybackService : MediaSessionService() {

    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            // 朗读类内容；true = 由播放器处理音频焦点（来电、别的 App 出声时自动暂停/压低）
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)   // 拔耳机 / 蓝牙断开时暂停
            .setWakeMode(C.WAKE_MODE_LOCAL)      // 播放期间持有 CPU 唤醒锁（素材都在本地，不需要 WiFi 锁）
            .build()

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, StoryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player)
            .setSessionActivity(open)
            .setCallback(object : MediaSession.Callback {
                // 控制器发来的 MediaItem 不一定带得过来 localConfiguration（URI），这里统一用 requestMetadata.mediaUri 补回
                override fun onAddMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
                    mediaItems.mapTo(ArrayList()) { item ->
                        val uri = item.localConfiguration?.uri ?: item.requestMetadata.mediaUri
                        if (uri == null) item else item.buildUpon().setUri(uri).build()
                    }
                )
            })
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** 用户从最近任务划掉 App：正在播就继续播，否则收掉服务。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0 || p.playbackState == Player.STATE_ENDED) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}

package ru.bz3x.assistant.car

import android.content.ComponentName
import android.content.Context
import android.os.IBinder

/** Плеер магнитолы: пауза, дальше, назад и что сейчас играет. */
class MediaCenterClient(ctx: Context) : ServiceLink(
    ctx, "MediaCenter",
    ComponentName("com.gxa.service.mediacenterservice", "com.gxa.service.mediacenterservice.MediaCenterRemoteService"),
    "com.iflytek.autofly.action.START_MEDIA_SERVICE",
) {
    class Now(val title: String, val author: String)

    @Volatile private var player: IBinder? = null
    @Volatile private var common: IBinder? = null

    override fun onLost() {
        player = null
        common = null
    }

    private fun pool(code: Int): IBinder? =
        BinderRpc.call(root, Aidl.BinderPool.queryBinder, { writeInt(code) }) { readStrongBinder() }.value

    private fun player() = player?.takeIf { it.isBinderAlive } ?: pool(PLAYER).also { player = it }
    private fun common() = common?.takeIf { it.isBinderAlive } ?: pool(COMMON).also { common = it }

    private fun act(rpc: Rpc): String? {
        val r = BinderRpc.call(player(), rpc, { writeString(CURRENT) }) { readInt() != 0 }
        return r.error ?: if (r.value == true) null else "плеер отказал"
    }

    fun play() = act(Aidl.MediaPlayer.play)
    fun pause() = act(Aidl.MediaPlayer.pause)
    fun next() = act(Aidl.MediaPlayer.playNext)
    fun prev() = act(Aidl.MediaPlayer.playPrev)

    fun playState(): Int? = BinderRpc.call(common(), Aidl.MediaCommon.getPlayState) { readInt() }.value

    /** Порядок полей MediaModel: mediaId, mediaSource, img, mediaName, lryContent, author, … */
    fun now(): Now? = BinderRpc.call(common(), Aidl.MediaCommon.getCurrentAudio) {
        if (readInt() == 0) null else {
            readString(); readString(); readString()
            val title = readString().orEmpty().trim()
            readString()
            Now(title, readString().orEmpty().trim())
        }
    }.value?.takeIf { it.title.isNotEmpty() }

    companion object {
        private const val PLAYER = 10
        private const val COMMON = 1
        private const val CURRENT = "51"
    }
}

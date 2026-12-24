package com.elementrealm.xmas.k4m8q2w7.game

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.SoundPool
import com.elementrealm.xmas.k4m8q2w7.R
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class SoundManager(private val context: Context) {
    companion object {
        const val FIRE_CAST = 0
        const val ICE_CAST = 1
        const val CHARGE = 2
        const val BOOM_FIRE = 3
        const val FREEZE = 4
        const val BLACKHOLE = 5
        const val CHIME_WIN = 6
        const val THUNDER = 7

        private val RES_IDS = intArrayOf(
            R.raw.fire_cast, R.raw.ice_cast, R.raw.charge,
            R.raw.boom_fire, R.raw.freeze, R.raw.blackhole, R.raw.chime_win, R.raw.thunder,
        )
    }

    private val pool: SoundPool
    private val sampleIds = IntArray(RES_IDS.size)
    private val loadedIds = ConcurrentHashMap<Int, Boolean>()
    private val random = Random(System.nanoTime())
    private val lastPlayMs = LongArray(RES_IDS.size)

    @Volatile var soundEnabled: Boolean = true
    @Volatile var bgmEnabled: Boolean = true
        private set

    private var mediaPlayer: MediaPlayer? = null
    private var released = false

    init {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        pool = SoundPool.Builder().setMaxStreams(12).setAudioAttributes(attrs).build()
        pool.setOnLoadCompleteListener { _, sampleId, status ->
            if (status == 0) synchronized(loadedIds) { loadedIds[sampleId] = true }
        }
        for (i in RES_IDS.indices) {
            try {
                sampleIds[i] = pool.load(context, RES_IDS[i], 1)
            } catch (_: Throwable) {
                sampleIds[i] = 0
            }
        }
    }

    fun play(index: Int, pan: Float = 0f, volume: Float = 0.85f, pitch: Float = 1f, jitter: Float = 0.06f, minIntervalMs: Int = 60) {
        if (released || !soundEnabled || index !in sampleIds.indices) return
        val sid = sampleIds[index]
        if (sid == 0 || synchronized(loadedIds) { loadedIds[sid] != true }) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastPlayMs[index] < minIntervalMs) return
        lastPlayMs[index] = now
        val theta = ((pan.coerceIn(-1f, 1f) + 1f) * 0.25f * Math.PI.toFloat())
        val lv = (cos(theta) * volume).coerceIn(0f, 1f)
        val rv = (sin(theta) * volume).coerceIn(0f, 1f)
        val rate = (pitch * (1f + (random.nextFloat() - 0.5f) * 2f * jitter)).coerceIn(0.5f, 2.0f)
        try {
            pool.play(sid, lv, rv, 1, 0, rate)
        } catch (_: Throwable) {}
    }

    fun toggleBgm(enable: Boolean): Boolean {
        bgmEnabled = enable
        try {
            if (enable) {
                if (mediaPlayer == null) {
                    mediaPlayer = MediaPlayer.create(context, R.raw.bgm_jingle)?.apply {
                        isLooping = true
                        setVolume(0.22f, 0.22f)
                    }
                }
                mediaPlayer?.let { if (!it.isPlaying) it.start() }
            } else {
                mediaPlayer?.let { if (it.isPlaying) it.pause() }
            }
        } catch (_: Throwable) {
            bgmEnabled = false
        }
        return bgmEnabled
    }

    fun release() {
        if (released) return
        released = true
        try { pool.release() } catch (_: Throwable) {}
        try {
            mediaPlayer?.release()
            mediaPlayer = null
        } catch (_: Throwable) {}
    }
}

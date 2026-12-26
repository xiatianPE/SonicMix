package com.sonicmix.playback

import java.nio.ByteBuffer

/** PCM sink injection for the single active playback engine. */
interface PcmDeckOutput {
    val sampleRate: Int
    val isPrototypeOutput: Boolean get() = false
    fun push(deck: Int, pcm: ByteBuffer, frames: Int): Boolean
    fun clearDeck(deck: Int)
    /** 当前曲目的 PCM 已全部推入。 */
    fun markEnd(deck: Int) {}
    fun bufferedFrames(deck: Int): Int = 0
}

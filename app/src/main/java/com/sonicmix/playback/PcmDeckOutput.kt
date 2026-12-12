package com.sonicmix.playback

import java.nio.ByteBuffer

/** PCM sink injection for the single active playback engine. */
interface PcmDeckOutput {
    val sampleRate: Int
    val isPrototypeOutput: Boolean get() = false
    fun push(deck: Int, pcm: ByteBuffer, frames: Int): Boolean
    fun clearDeck(deck: Int)
    fun bufferedFrames(deck: Int): Int = 0
}

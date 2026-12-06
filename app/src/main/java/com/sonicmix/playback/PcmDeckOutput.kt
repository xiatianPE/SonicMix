package com.sonicmix.playback
import java.nio.ByteBuffer
/** PCM sink injection; null keeps the existing native Oboe path. */
interface PcmDeckOutput { val sampleRate:Int; val isPrototypeOutput:Boolean get() = false; fun push(deck:Int,pcm:ByteBuffer,frames:Int):Boolean; fun clearDeck(deck:Int) }
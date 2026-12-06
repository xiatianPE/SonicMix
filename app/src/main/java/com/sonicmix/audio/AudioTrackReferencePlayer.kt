package com.sonicmix.audio
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.sonicmix.AppLog
import com.sonicmix.playback.PcmDeckOutput
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.max
class AudioTrackReferencePlayer(override val sampleRate:Int):PcmDeckOutput,AutoCloseable{
 private val minBytes=AudioTrack.getMinBufferSize(sampleRate,AudioFormat.CHANNEL_OUT_STEREO,AudioFormat.ENCODING_PCM_FLOAT).coerceAtLeast(4096)
 private val track=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
  .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
  .setBufferSizeInBytes(minBytes*4).setTransferMode(AudioTrack.MODE_STREAM).build()
 private var sum=0.0;private var peak=0f;private var samples=0L
 init{track.play();AppLog.i("AudioTrackReference","started rate=${sampleRate}Hz PCM_FLOAT gain=1.0")}
 override fun push(deck:Int,pcm:ByteBuffer,frames:Int):Boolean{if(deck!=0||frames<=0)return true
  val view=pcm.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer();val data=FloatArray(frames*2);view.get(data)
  for(v in data){sum+=v.toDouble()*v;peak=max(peak,kotlin.math.abs(v))};samples+=data.size;var at=0
  while(at<data.size){val n=track.write(data,at,data.size-at,AudioTrack.WRITE_BLOCKING);if(n<=0)return false;at+=n};return true}
 override fun clearDeck(deck:Int){if(deck==0){track.pause();track.flush();track.play();sum=0.0;peak=0f;samples=0}}
 override fun close(){runCatching{track.pause();track.flush();track.release()};val rms=if(samples==0L)0.0 else kotlin.math.sqrt(sum/samples)
  fun db(v:Double)=if(v<=0.0)Double.NEGATIVE_INFINITY else 20.0*ln(v)/ln(10.0)
  lastMetrics=db(rms) to db(peak.toDouble());AppLog.i("AudioTrackReference","stopped samples=$samples RMS=${"%.2f".format(lastMetrics!!.first)}dBFS peak=${"%.2f".format(lastMetrics!!.second)}dBFS")}
 companion object{@Volatile var lastMetrics:Pair<Double,Double>?=null;private set}
}
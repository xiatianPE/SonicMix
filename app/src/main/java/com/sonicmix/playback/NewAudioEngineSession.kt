package com.sonicmix.playback
import android.content.Context
import android.net.Uri
import com.sonicmix.AppLog
import com.sonicmix.audio.NewAudioEngine
import kotlinx.coroutines.*
/** Debug harness for the new dual-Deck engine; legacy PlaybackController stays on old Oboe. */
class NewAudioEngineSession(context:Context):AutoCloseable{
 private val engine=NewAudioEngine();private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
 private val decks=arrayOf(
  MediaCodecDeck(context,0,pcmOutput=engine){e->if(e!=null)AppLog.w("NewAudioEngine","Deck A: $e")},
  MediaCodecDeck(context,1,pcmOutput=engine){e->if(e!=null)AppLog.w("NewAudioEngine","Deck B: $e")})
 @Volatile private var active=0
 fun start()=engine.start().also{if(it)engine.setActiveDeck(active)}
 fun play(deck:Int,uri:Uri,positionMs:Long=0){require(deck in 0..1);decks[deck].start(uri,positionMs);active=deck;engine.setActiveDeck(deck);engine.setPaused(false)}
 private suspend fun awaitDeckReady(deck:Int,minMs:Long=150,maxWaitMs:Long=3000):Boolean{
  val required=(engine.sampleRate.coerceAtLeast(1)*minMs/1000L).toInt()
  repeat((maxWaitMs/20L).toInt()){if(engine.bufferedFrames(deck)>=required)return true;delay(20)}
  return engine.bufferedFrames(deck)>=required
 }
 suspend fun playAndPrime(deck:Int,uri:Uri,positionMs:Long=0L):Boolean{
  require(deck in 0..1);decks[deck].start(uri,positionMs)
  val ready=awaitDeckReady(deck)
  if(ready){active=deck;engine.setActiveDeck(deck);engine.setPaused(false)}else decks[deck].stop()
  AppLog.i("NewAudioEngine","deck=$deck prebufferReady=$ready frames=${engine.bufferedFrames(deck)}")
  return ready
 }
 suspend fun seek(positionMs:Long,requestId:Long=System.nanoTime()):Boolean{
  val ok=decks[active].seekTo(positionMs,requestId)
  return ok && awaitDeckReady(active)
 }
 fun crossfadeTo(uri:Uri,durationMs:Long=4000){val from=active;val to=1-from;decks[to].start(uri);scope.launch{if(!awaitDeckReady(to)){AppLog.w("NewAudioEngine","incoming Deck $to did not prebuffer; crossfade cancelled");decks[to].stop();return@launch}
  val steps=(durationMs.coerceAtLeast(200)/20).toInt().coerceAtLeast(1)
  for(i in 0..steps){val t=i.toFloat()/steps;engine.setCrossfade(if(from==0)t else 1f-t,true);delay(20)}
  engine.setActiveDeck(to);engine.setCrossfade(if(to==0)0f else 1f,false);decks[from].stop();active=to
  AppLog.i("NewAudioEngine","crossfade complete source=$from target=$to durationMs=$durationMs")}}
 fun logDiagnostics()=engine.logDiagnostics()
 override fun close(){scope.cancel();decks.forEach{it.release()};engine.stop()}
}
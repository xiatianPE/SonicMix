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
  MediaCodecDeck(context,0,{e->if(e!=null)AppLog.w("NewAudioEngine","Deck A: $e")},engine),
  MediaCodecDeck(context,1,{e->if(e!=null)AppLog.w("NewAudioEngine","Deck B: $e")},engine))
 @Volatile private var active=0
 fun start()=engine.start().also{if(it)engine.setActiveDeck(active)}
 fun play(deck:Int,uri:Uri,positionMs:Long=0){require(deck in 0..1);decks[deck].start(uri,positionMs);active=deck;engine.setActiveDeck(deck)}
 suspend fun seek(positionMs:Long,requestId:Long=System.nanoTime())=decks[active].seekTo(positionMs,requestId)
 fun crossfadeTo(uri:Uri,durationMs:Long=4000){val from=active;val to=1-from;decks[to].start(uri);scope.launch{delay(250)
  val steps=(durationMs.coerceAtLeast(200)/20).toInt().coerceAtLeast(1)
  for(i in 0..steps){val t=i.toFloat()/steps;engine.setCrossfade(if(from==0)t else 1f-t,true);delay(20)}
  engine.setActiveDeck(to);engine.setCrossfade(if(to==0)0f else 1f,false);decks[from].stop();active=to
  AppLog.i("NewAudioEngine","crossfade complete source=$from target=$to durationMs=$durationMs")}}
 fun logDiagnostics()=engine.logDiagnostics()
 override fun close(){scope.cancel();decks.forEach{it.release()};engine.stop()}
}
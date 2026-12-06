package com.sonicmix.library
import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.math.min

data class ReplayGainTags(val trackGainDb:Float?=null,val albumGainDb:Float?=null,val trackPeak:Float?=null,val albumPeak:Float?=null,val soundCheckGainDb:Float?=null,val soundCheckPeak:Float?=null)

object ReplayGainReader {
    private const val MAX_BYTES=32*1024*1024
    private val keys=setOf("REPLAYGAIN_TRACK_GAIN","REPLAYGAIN_ALBUM_GAIN","REPLAYGAIN_TRACK_PEAK","REPLAYGAIN_ALBUM_PEAK","R128_TRACK_GAIN","R128_ALBUM_GAIN","ITUNNORM")
    fun read(context:Context,uri:Uri):ReplayGainTags? {
        val bytes=try { context.contentResolver.openInputStream(uri)?.use { input ->
            val out=ByteArrayOutputStream(); val buf=ByteArray(32768); var total=0
            while(total<MAX_BYTES){val n=input.read(buf,0,min(buf.size,MAX_BYTES-total));if(n<=0)break;out.write(buf,0,n);total+=n};out.toByteArray()
        }}catch(_:Throwable){null}?:return null
        val v=when { starts(bytes,"fLaC")->flac(bytes);starts(bytes,"ID3")->id3(bytes);starts(bytes,"OggS")->ogg(bytes);else->mp4(bytes) }
        val r128=v["R128_TRACK_GAIN"]?.toFloatOrNull()?.div(256f)?.plus(5f)
        val r128Album = v["R128_ALBUM_GAIN"]?.toFloatOrNull()?.div(256f)?.plus(5f)
        val soundCheck = v["ITUNNORM"]?.let(::parseSoundCheck)
        return ReplayGainTags(
            v["REPLAYGAIN_TRACK_GAIN"]?.num() ?: r128,
            v["REPLAYGAIN_ALBUM_GAIN"]?.num() ?: r128Album,
            v["REPLAYGAIN_TRACK_PEAK"]?.num(),
            v["REPLAYGAIN_ALBUM_PEAK"]?.num(),
            soundCheck?.first,
            soundCheck?.second
        )
    }
    private fun flac(d:ByteArray):Map<String,String>{val r=hashMapOf<String,String>();var p=4;while(p+4<=d.size){val h=d[p].toInt()and 255;val n=u24(d,p+1);p+=4;if(n<0||p+n>d.size)break;if(h and 127==4){comments(d,p,n,r);break};p+=n;if(h and 128!=0)break};return r}
    private fun ogg(d:ByteArray):Map<String,String>{val packet=ByteArrayOutputStream();var p=0;while(p+27<=d.size&&starts(d,p,"OggS")){val count=d[p+26].toInt()and 255;if(p+27+count>d.size)break;val lace=p+27;var body=lace+count;for(i in 0 until count){val n=d[lace+i].toInt()and 255;if(body+n>d.size)return emptyMap();packet.write(d,body,n);body+=n;if(n<255){val b=packet.toByteArray();val r=hashMapOf<String,String>();when{starts(b,"OpusTags")->comments(b,8,b.size-8,r);b.size>7&&b[0]==3.toByte()&&String(b,1,6)=="vorbis"->comments(b,7,b.size-7,r)};if(r.isNotEmpty())return r;packet.reset()}};p=body};return emptyMap()}
    private fun comments(d:ByteArray,start:Int,length:Int,out:MutableMap<String,String>){val end=min(d.size,start+length);var p=start;if(p+4>end)return;val vendor=le(d,p);p+=4;if(vendor<0||p+vendor+4>end)return;p+=vendor;val count=le(d,p);p+=4;if(count<0||count>100000)return;repeat(count){if(p+4>end)return;val n=le(d,p);p+=4;if(n<=0||p+n>end)return;val item=String(d,p,n,StandardCharsets.UTF_8);p+=n;val i=item.indexOf('=');if(i>0){val k=item.substring(0,i).uppercase();if(k in keys)out[k]=item.substring(i+1).trim()}}}
    private fun id3(d:ByteArray):Map<String,String>{val r=hashMapOf<String,String>();if(d.size<10)return r;val v=d[3].toInt()and 255;if(v !in 3..4)return r;val end=min(d.size,10+syn(d,6));var p=10;while(p+10<=end){val id=String(d,p,4);if(id.all{it=='\u0000'})break;val n=if(v==4)syn(d,p+4) else be(d,p+4);p+=10;if(n<=0||p+n>end)break;if(id=="TXXX")txxx(d,p,n,r) else if(id=="COMM")comment(d,p,n,r);p+=n};return r}
    private fun comment(d:ByteArray,p0:Int,n:Int,r:MutableMap<String,String>){if(n<5)return;val enc=d[p0].toInt()and 255;val cs:Charset=when(enc){1->Charsets.UTF_16;2->Charset.forName("UTF-16BE");3->StandardCharsets.UTF_8;else->StandardCharsets.ISO_8859_1};val w=if(enc==1||enc==2)2 else 1;var p=p0+4;val end=p0+n;val descStart=p;while(p<end){if(d[p]==0.toByte()&&(w==1||(p+1<end&&d[p+1]==0.toByte())))break;p+=w};if(p>=end)return;val desc=String(d,descStart,p-descStart,cs).trim('\u0000',' ','\uFEFF').uppercase();if(desc=="ITUNNORM"){val value=String(d,p+w,end-p-w,cs).trim('\u0000',' ','\uFEFF');r["ITUNNORM"]=value}}
    private fun txxx(d:ByteArray,p0:Int,n:Int,r:MutableMap<String,String>){if(n<3)return;val enc=d[p0].toInt()and 255;val cs:Charset=when(enc){1->Charsets.UTF_16;2->Charset.forName("UTF-16BE");3->StandardCharsets.UTF_8;else->StandardCharsets.ISO_8859_1};val w=if(enc==1||enc==2)2 else 1;var p=p0+1;val end=p0+n;while(p<end){if(d[p]==0.toByte()&&(w==1||(p+1<end&&d[p+1]==0.toByte())))break;p+=w};if(p>=end)return;val k=String(d,p0+1,p-p0-1,cs).trim('\u0000',' ','\uFEFF').uppercase();val vs=p+w;if(k in keys&&vs<end)r[k]=String(d,vs,end-vs,cs).trim('\u0000',' ','\uFEFF')}
    private fun mp4(d:ByteArray):Map<String,String>{val r=hashMapOf<String,String>();val s=String(d,StandardCharsets.ISO_8859_1).uppercase();for(k in keys.filter{it.startsWith("REPLAYGAIN_")}+"ITUNNORM"){var from=0;while(true){val i=s.indexOf(k,from);if(i<0)break;val a=s.indexOf("data",i+k.length);if(a>=4&&a-i<512&&a+16<=d.size){val size=be(d,a-4);if(size>=16&&a-4+size<=d.size){r[k]=String(d,a+12,a-4+size-(a+12),StandardCharsets.UTF_8).trim('\u0000',' ');break}};from=i+k.length}};return r}
    // iTunNORM stores ten 8-digit hex words. The maximum of the first four is
    // Apple's channel adjustment scalar; words 7/8 carry the sample peak.
    private fun parseSoundCheck(raw:String):Pair<Float,Float?>? {val v=Regex("[0-9A-Fa-f]{8}").findAll(raw).take(10).mapNotNull{it.value.toLongOrNull(16)}.toList();if(v.size<4)return null;val scalar=(0..3).maxOf{v[it]};if(scalar<=0L)return null;val gain=(10.0*kotlin.math.log10(1000.0/scalar.toDouble())).toFloat();val peak=if(v.size>=8)maxOf(v[6],v[7]).takeIf{it>0L}?.div(32768f) else null;return if(gain.isFinite()) gain to peak else null}
    private fun String.num():Float?=Regex("[-+]?\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?").find(this)?.value?.toFloatOrNull()?.takeIf{it.isFinite()}
    private fun starts(d:ByteArray,s:String)=starts(d,0,s)
    private fun starts(d:ByteArray,p:Int,s:String)=p>=0&&p+s.length<=d.size&&s.indices.all{d[p+it]==s[it].code.toByte()}
    private fun u24(d:ByteArray,p:Int)=((d[p].toInt()and 255)shl 16)or((d[p+1].toInt()and 255)shl 8)or(d[p+2].toInt()and 255)
    private fun le(d:ByteArray,p:Int)=ByteBuffer.wrap(d,p,4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun be(d:ByteArray,p:Int)=ByteBuffer.wrap(d,p,4).order(ByteOrder.BIG_ENDIAN).int
    private fun syn(d:ByteArray,p:Int)=((d[p].toInt()and 127)shl 21)or((d[p+1].toInt()and 127)shl 14)or((d[p+2].toInt()and 127)shl 7)or(d[p+3].toInt()and 127)
}
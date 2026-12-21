package me.rerere.rikkahub.agent.runtime

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.nio.ByteOrder
import java.nio.ByteBuffer

// v1070: a file signature alone is not a usable picture. Preserve compressed pixels where
// possible. Do not copy camera, location, preview, comment or trailing file data to providers.
internal data class PicturePayload(val type: String, val bytes: ByteArray, val width: Int, val height: Int)

private fun ByteArray.u(i:Int)=get(i).toInt() and 255
private fun ByteArray.be16(i:Int)=(u(i) shl 8) or u(i+1)
private fun ByteArray.le16(i:Int)=(u(i+1) shl 8) or u(i)
private fun ByteArray.int(i:Int)= (be16(i) shl 16) or be16(i+2)
private fun ByteArray.tag(i:Int,n:Int)=String(this,i,n,Charsets.US_ASCII)
private fun ByteArray.le32(i:Int)=Integer.reverseBytes(int(i))

internal fun availablePictureMemory():Long = Runtime.getRuntime().run { maxMemory()-(totalMemory()-freeMemory()) }
internal fun checkPictureSize(width:Int,height:Int,free:Long=availablePictureMemory()) {
    require(width>0 && height>0 && width.toLong()*height<=free/8) { "图片超过当前可用内存" }
}

// Parse only orientation. Other EXIF entries, thumbnails and GPS must not be forwarded.
private fun rotation(data:ByteArray,offset:Int,count:Int):Boolean {
    if (count<10) return false
    val dir=ByteBuffer.wrap(data,offset,count).slice()
    dir.order(when (data.tag(offset,2)) { "II"->ByteOrder.LITTLE_ENDIAN;"MM"->ByteOrder.BIG_ENDIAN;else->return false })
    if (dir.getShort(2).toInt()!=42) return false
    val pos=dir.getInt(4)
    if (pos !in 8..count-2) return false
    for (i in 0 until minOf(dir.getShort(pos).toInt() and 65535,(count-pos-2)/12)) {
        val start=pos+2+i*12
        if (dir.getShort(start).toInt()==0x112 && dir.getShort(start+2).toInt()==3 && dir.getInt(start+4)==1)
            return dir.getShort(start+8).toInt() in 2..8
    }
    return false
}

// null means the existing on-device decoder must convert this particular format/orientation.
internal fun picturePayload(bytes:ByteArray):PicturePayload? {
    require(bytes.size>=4)
    return when {
        bytes.be16(0)==0xffd8 -> bytes.jpeg()
        bytes.int(0)==0x89504e47.toInt() -> bytes.png()
        bytes.tag(0,3)=="GIF" -> bytes.gif()
        bytes.tag(0,4)=="RIFF" && bytes.size>=12 && bytes.tag(8,4)=="WEBP" -> bytes.webp()
        else -> null
    }
}

private fun ByteArray.jpeg():PicturePayload? {
    val out=ByteArrayOutputStream();out.write(this,0,2)
    var pos=2;var w=0;var h=0;var scan=false;var rotate=false
    val components=mutableSetOf<Int>()
    while (pos<size) {
        val begin=pos
        require(u(pos++)==255)
        while (pos<size && u(pos)==255) pos++
        val marker=u(pos++)
        if (marker==0xd9) {
            require(scan && w>0 && h>0)
            if (rotate) return null
            out.write(255);out.write(217)
            return PicturePayload("image/jpeg",out.toByteArray(),w,h)
        }
        require(marker !in listOf(0,216) && pos<=size-2)
        val n=be16(pos); require(n>=2 && n<=size-pos)
        val end=pos+n
        if (marker in 0xc0..0xcf && marker !in listOf(0xc4,0xc8,0xcc)) {
            require(n>=11 && components.isEmpty())
            val precision=u(pos+2)
            when (marker) {
                0xc0 -> require(precision==8)
                0xc3,0xc7,0xcb,0xcf -> require(precision in 2..16)
                else -> require(precision==8 || precision==12)
            }
            w=be16(pos+5);h=be16(pos+3);require(w>0 && h>0)
            val channels=u(pos+7);require(channels>0 && n==8+3*channels)
            repeat(channels) { i ->
                val c=pos+8+i*3
                require(u(c+2)<=3 && components.add(u(c)) && (u(c+1) ushr 4) in 1..4 && (u(c+1) and 15) in 1..4)
            }
        }
        if (marker==0xe1 && n>=8 && tag(pos+2,6)=="Exif\u0000\u0000") rotate=rotate || rotation(this,pos+8,n-8)
        val keep = marker !in 0xe0..0xef && marker!=0xfe ||
            (marker==0xe0 && n==16 && tag(pos+2,5)=="JFIF\u0000" && be16(end-2)==0) ||
            (marker==0xee && n==14 && tag(pos+2,5)=="Adobe")
        if (keep) out.write(this,begin,end-begin)
        if (marker==0xda) {
            require(n>=8 && w>0 && h>0)
            val channels=u(pos+2);require(channels in 1..components.size && n==6+2*channels)
            val scanIds=(0 until channels).map { u(pos+3+2*it) }
            require(scanIds.distinct().size==channels && components.containsAll(scanIds))
            repeat(channels) { i -> val tables=u(pos+4+2*i);require((tables ushr 4)<=3 && (tables and 15)<=3) }
        }
        pos=end
        if (marker==0xda) {
            while (pos+1<size) {
                if (u(pos)!=255) {pos++;continue}
                val code=u(pos+1)
                if (code==0 || code in 0xd0..0xd7) pos+=2 else break
            }
            require(pos>end);scan=true;out.write(this,end,pos-end)
        }
    }
    error("JPEG 截断")
}

private fun ByteArray.png():PicturePayload? {
    require(size>=45 && int(4)==0x0d0a1a0a)
    val out=ByteArrayOutputStream();out.write(this,0,8)
    val inflater=Inflater();val block=ByteArray(8192)
    var pos=8;var w=0;var h=0;var total=0L;var row=0L;var interlaced=false;var rotate=false
    try {
        while (pos<=size-12) {
            val count=int(pos);require(count in 0..size-pos-12)
            val type=tag(pos+4,4);val start=pos+8;val end=start+count
            require(CRC32().apply { update(this@png,pos+4,count+4) }.value.toInt()==int(end))
            if (pos==8) require(type=="IHDR")
            when (type) {
                "IHDR" -> {
                    require(pos==8 && count==13);w=int(start);h=int(start+4);require(w>0 && h>0)
                    val bits=u(start+8);require(bits in listOf(1,2,4,8,16))
                    val channels=when(u(start+9)){0,3->1;2->3;4->2;6->4;else->error("PNG 格式错误")}
                    row=(w.toLong()*channels*bits+7)/8+1;interlaced=u(start+12)==1
                }
                "IDAT" -> {
                    inflater.setInput(this,start,count)
                    while (!inflater.needsInput() && !inflater.finished()) {
                        val n=inflater.inflate(block);require(n>0 || inflater.finished() || inflater.needsInput())
                        total+=n;require(total<=h*(row+16))
                    }
                    require(inflater.remaining==0)
                }
                "eXIf" -> rotate=rotate || rotation(this,start,count)
                "IEND" -> {
                    require(count==0 && inflater.finished() && total>0 && (interlaced || total==row*h))
                    if (rotate) return null
                    out.write(this,pos,12);return PicturePayload("image/png",out.toByteArray(),w,h)
                }
            }
            if (type in setOf("IHDR","PLTE","IDAT","tRNS","sRGB","gAMA","cHRM","bKGD","acTL","fcTL","fdAT")) out.write(this,pos,count+12)
            pos=end+4
        }
    } finally {inflater.end()}
    error("PNG 截断")
}

private fun ByteArray.gif():PicturePayload {
    require(size>=14 && tag(0,6) in listOf("GIF87a","GIF89a"))
    val w=le16(6);val h=le16(8);require(w>0 && h>0)
    fun table(flags:Int)=if(flags and 128==0)0 else 6 shl (flags and 7)
    var p=13+table(u(10));val out=ByteArrayOutputStream();out.write(this,0,p);var image=false
    while(p<size) {
        val start=p;val keep=when(u(p++)) {
            0x3b->{require(image);out.write(0x3b);return PicturePayload("image/gif",out.toByteArray(),w,h)}
            0x2c->{require(le16(p+4)>0 && le16(p+6)>0);p+=9+table(u(p+8));require(u(p++) in 2..8);image=true;true}
            0x21->{val code=u(p++);code==0xf9 || (code==0xff && u(p)==11 && tag(p+1,11)=="NETSCAPE2.0")}
            else->error("GIF 格式错误")
        }
        while(true){val n=u(p++);if(n==0)break;require(n<=size-p);p+=n}
        if(keep)out.write(this,start,p-start)
    }
    error("GIF 截断")
}

private fun ByteArray.webp():PicturePayload? {
    val n=le32(4);require(n in 12..size-8)
    var p=12;var w=0;var h=0;var frame=false;var rotate=false
    val out=ByteArrayOutputStream();out.write(this,0,12)
    while(p<=n-4){
        val type=tag(p,4);val len=le32(p+4);require(len in 0..n-p)
        val start=p+8;val sizeOfChunk=8+len+(len and 1);require(sizeOfChunk<=n+8-p)
        when(type){
            "VP8X" -> {require(len==10);w=1+le16(start+4)+(u(start+6) shl 16);h=1+le16(start+7)+(u(start+9) shl 16)}
            "VP8 " -> {require(len>=10);if(w==0){w=le16(start+6) and 16383;h=le16(start+8) and 16383};frame=true}
            "VP8L" -> {require(len>=5);if(w==0){val packed=le32(start+1);w=1+(packed and 16383);h=1+((packed ushr 14) and 16383)};frame=true}
            "ANMF" -> {require(len>16);frame=true}
            "EXIF" -> { val off=if(len>=6 && tag(start,6)=="Exif\u0000\u0000")6 else 0;rotate=rotate || rotation(this,start+off,len-off) }
        }
        if(type=="VP8X") {out.write(this,p,8);out.write(u(start) and 0x12);out.write(this,start+1,len-1)}
        else if(type in listOf("VP8 ","VP8L","ALPH","ANIM","ANMF"))out.write(this,p,sizeOfChunk)
        p+=sizeOfChunk
    }
    require(p==n+8 && frame);require(w>0 && h>0);if(rotate)return null
    val clean=out.toByteArray();ByteBuffer.wrap(clean).order(ByteOrder.LITTLE_ENDIAN).putInt(4,clean.size-8)
    return PicturePayload("image/webp",clean,w,h)
}

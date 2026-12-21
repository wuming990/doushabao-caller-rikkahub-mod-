package me.rerere.rikkahub.data.codex

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class VideoDetailTest {
    private val quarter = VideoRegion(0.5, 0.0, 1.0, 0.5)
    private val memory = 256L shl 20
    private fun options(s: String, n: Int = 6) = videoView(Json.parseToJsonElement(s).jsonObject, n)
    private val auto = options("{}")
    private fun render(s: String) = VideoSlice(0, 0, listOf(12L), 0, options(s)).let { it.copy(edge = it.view.edge(6)) }
    @Test fun ordinaryCallsRetainOriginalSizeAndAllRequestedTimes() {
        assertEquals(1280,auto.edge(3)); assertEquals(768,auto.edge(4))
        assertEquals(80,auto.quality); assertNull(auto.crop); assertFalse(auto.merge)
    }
    @Test fun lowAndStandardAndHighHaveDistinctRealDimensions() {
        for ((detail,expected) in listOf("low" to (480 to 270), "standard" to (960 to 540), "high" to (1920 to 1080))) {
            val slice = render("""{"detail":"$detail"}""")
            assertEquals(expected,videoDecodeTarget(3840,2160,0,slice,memory))
        }
    }
    @Test fun highUsesMoreJpegDetailThanOverview() {
        assertTrue(options("""{"detail":"high"}""").quality > auto.quality)
        assertTrue(options("""{"detail":"low"}""").quality < auto.quality)
    }
    @Test fun cropUsesOriginalPixelsNotTheOverview() {
        val slice = render("""{"detail":"high","crop":[0.5,0,1,0.5]}""")
        assertEquals(3840 to 2160,videoDecodeTarget(3840,2160,0,slice,memory))
        assertEquals(VideoBox(1920,0,1920,1080),slice.view.crop!!.box(3840,2160))
    }
    @Test fun smallClipDoesNotInventExtraPixels() {
        val slice=render("""{"detail":"high","crop":[0.5,0,1,0.5]}""")
        assertEquals(320 to 180, videoDecodeTarget(320,180,0,slice,memory))
        assertEquals(VideoBox(160,0,160,90),quarter.box(320,180))
    }
    @Test fun portraitCropUsesDisplayedCoordinatesAndNoSecondRotation() {
        val slice=render("""{"detail":"high","crop":[0.5,0,1,0.5]}""")
        for (angle in listOf(90,270)) {
            val (w,h)=videoDecodeTarget(1920,1080,angle,slice,memory)
            assertEquals(1080 to 1920, w to h); assertEquals(VideoBox(540,0,540,960),quarter.box(w,h))
        }
        assertEquals(1920 to 1080,videoDecodeTarget(1920,1080,180,slice,memory))
    }
    @Test fun quarterFromAnActualOddSizedFrameKeepsEdgePixels() {
        assertEquals(VideoBox(50,0,51,51),quarter.box(101,101))
        assertEquals(VideoBox(0,0,1,1),quarter.box(1,1))
        assertEquals(VideoBox(999,99,1,1),VideoRegion(.99999,.99999,1.0,1.0).box(1000,100))
    }
    @Test fun boxesCoverOnlyTheirIntersectionWithThePixelGrid() {
        for (w in listOf(1,13,100,1080,4096)) for (h in listOf(1,11,320,1920)) {
            for(i in 0 until 100) {
                val b=VideoRegion(i/100.0,0.0,(i+1)/100.0,1.0).box(w,h)
                assertTrue(b.x>=0 && b.width>=1 && b.x+b.width<=w && b.height==h)
            }
        }
    }
    @Test fun tinyCropCannotForceAnUnboundedDecode() {
        val slice=render("""{"detail":"high","crop":[0.01,0.01,0.0101,0.0101]}""")
        val (w,h)=videoDecodeTarget(16000,12000,0,slice,128L shl 20)
        assertTrue(w>=1 && h>=1 && w.toLong()*h<=4194304L)
    }
    @Test fun invalidCoordinatesAreRejectedNotReplacedWithFullImage() {
        for(box in listOf("[]","null","[0,0,1]","[0,0,1,0]","[1,0,0,1]","[0,0,1,1,1]","[-0.1,0,1,1]","[0,0,1,1.01]","[0,0,1e500,1]","[0,0,\"1\",1]","{\"x\":1}")) {
            assertTrue(box,runCatching {options("{\"crop\":$box}")}.isFailure)
        }
    }
    @Test fun unknownQualityOrMergeDoesNotChangeNormalReads() {
        for(s in listOf("""{"detail":"bad"}""","""{"detail":45}""","""{"merge_similar":"oops"}""")) {
            assertTrue(runCatching { options(s) }.isFailure)
        }
    }
    @Test fun audioOnlyIgnoresDisplayOptionsAndDoesNotDecodeImages() {
        val q=options("""{"crop":[0.5,0,1,1],"detail":"high","merge_similar":true}""",0)
        assertEquals(auto,q)
    }
    private fun SimilarFrameFilter.offer(t: Long, pixels:IntArray, last:Boolean=false, w:Int=4):Long? =
        mergedWith(t,w,pixels.size/w,last) { y,h,out -> pixels.copyInto(out,0,y*w,(y+h)*w) }
    @Test fun overviewMergesOnlyNearDuplicatesKeepingEndpoints() {
        val f=SimilarFrameFilter();val pixels=IntArray(80){0xff303030.toInt()}
        assertNull(f.offer(0,pixels));assertEquals(0L,f.offer(100,pixels.copyOf()))
        assertEquals(0L,f.offer(200,IntArray(80){0xff313131.toInt()}));assertNull(f.offer(300,pixels,true))
    }
    @Test fun singlePixelAtTheCornerPreventsCoalescing() {
        val f=SimilarFrameFilter();val p=IntArray(4*65){0xff666666.toInt()};val q=p.clone();q[q.lastIndex]=0xff6666ee.toInt()
        assertNull(f.offer(0,p));assertNull(f.offer(1,q));assertNull(f.offer(2,p));assertEquals(2L,f.offer(3,p))
    }
    @Test fun colorOnlyChangeAndSlowFadesAreNotHiddenByAverages() {
        val f=SimilarFrameFilter();val p=IntArray(80){0xff383838.toInt()}
        assertNull(f.offer(0,p));assertEquals(0L,f.offer(1,IntArray(80){0xff393939.toInt()}));assertNull(f.offer(2,IntArray(80){0xff3a3a3a.toInt()}))
        val chroma = IntArray(80){0xff363c35.toInt()};assertNull(f.offer(3,chroma))
    }
    @Test fun dimensionsAndReadGapsBreakASequence() {
        val f=SimilarFrameFilter();val p=IntArray(80)
        assertNull(f.offer(0,p));assertNull(f.offer(1,p,w=5)); f.reset(); assertNull(f.offer(2,p,w=5))
    }
    @Test fun denseSamplesCanOptOutAndRepeatedSceneIsKept() {
        val f=SimilarFrameFilter();val a=IntArray(80);val b=IntArray(80){0xff00ff00.toInt()}
        assertNull(f.offer(1,a));assertEquals(1L,f.offer(2,a));assertNull(f.offer(3,b));assertNull(f.offer(4,a))
    }
    private val route=ProviderSetting.Codex()
    private val model=Model(modelId="gpt-6.3-astra",abilities=listOf(ModelAbility.TOOL))
    private val clip=UIMessage(role=MessageRole.USER,parts=tagCodexVideos(listOf(UIMessagePart.Video("file:///upload/synthetic.mp4")),model,route))
    private val jobs=mutableListOf<VideoSlice>()
    private var oversize=false
    private val reader=object:VideoReader {
        override fun describe(url:String)=VideoInfo(12237,true)
        override suspend fun read(url:String,slice:VideoSlice):List<UIMessagePart>{
            jobs+=slice
            if (oversize) throw VideoReadTooLarge()
            return buildList {
                for ((i,time) in slice.frames.withIndex()) {
                    if (slice.view.merge && i>0 && i<slice.frames.lastIndex) add(mergedVideoSample(time,slice.frames.first()))
                    else { add(UIMessagePart.Text("frame $time"));add(UIMessagePart.Image("data:image/jpeg;base64,/9j/2Q==")) }
                }
                if(slice.audioEnd>slice.start)add(videoAudio(byteArrayOf(1,2,3)))
            }
        }
    }
    private fun session(m:Model=model)=CodexVideoSession.create(m,route,listOf(clip),reader)!!
    private suspend fun call(s:CodexVideoSession,extra:String="{}",frames:Int=4):UIMessagePart.Tool {
        val request = buildJsonObject {
            put("video_id",videoId(clip,0));put("start_seconds",1);put("end_seconds",3);put("frames",frames)
            Json.parseToJsonElement(extra).jsonObject.forEach { (k,v)->put(k,v) }
        }
        return UIMessagePart.Tool("cut",s.tool.name,request.toString(),s.tool.execute(request))
    }
    @Test fun newParametersRemainOptionalAndHaveUnambiguousUnits() {
        val schema=session().tool.parameters() as InputSchema.Obj
        assertEquals(setOf("video_id","start_seconds","end_seconds"),schema.required!!.toSet())
        assertEquals(listOf("auto","low","standard","high"),schema.properties.getValue("detail").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(4,schema.properties.getValue("crop").jsonObject.getValue("minItems").jsonPrimitive.int)
        assertEquals("boolean",schema.properties.getValue("merge_similar").jsonObject.getValue("type").jsonPrimitive.content)
    }
    @Test fun previewAndReplayAreIndependentAndDoNotModifyTheSource() = runBlocking {
        val s=session();val pre=s.prepare(listOf(clip)).single(); assertEquals(2,pre.parts.count {it is UIMessagePart.Image})
        assertEquals(1,pre.parts.count {it is UIMessagePart.Audio});assertTrue(pre.toText().contains("合并"))
        assertTrue(jobs.first().view.merge);assertEquals(9,jobs.first().frames.size)
        val tool=call(s,"""{"detail":"high","crop":[0.5,0,1,0.5]}""");val job=jobs.last()
        assertEquals(quarter,job.view.crop);assertEquals(1920,job.edge);assertFalse(job.view.merge);assertEquals(3000L,job.audioEnd)
        assertTrue(tool.output.toString().contains("局部")); assertFalse(tool.output.toString().contains("base64"))
        val input=s.prepare(listOf(clip,UIMessage(role=MessageRole.ASSISTANT,parts=listOf(tool)))).last().getTools().single().output
        assertEquals(4,input.count{it is UIMessagePart.Image});assertEquals(1,input.count{it is UIMessagePart.Audio})
        assertTrue(clip.parts.single() is UIMessagePart.Video)
    }
    @Test fun noToolPreviewKeepsEverySample() = runBlocking {
        val message=session(model.copy(abilities=emptyList())).prepare(listOf(clip)).single()
        assertEquals(9,message.parts.count {it is UIMessagePart.Image});assertFalse(jobs.single().view.merge)
    }
    @Test fun mergingRequestedByTheModelKeepsTimestampsAndAudio() = runBlocking {
        val s=session();s.prepare(listOf(clip));val tool=call(s,"""{"detail":"low","merge_similar":true}""")
        assertTrue(tool.output.toString().contains("合并"));assertEquals(480,jobs.last().edge)
        val output=s.prepare(listOf(clip,UIMessage(role=MessageRole.ASSISTANT,parts=listOf(tool)))).last().getTools().single().output
        assertEquals(2,output.count{it is UIMessagePart.Image});assertEquals(1,output.count{it is UIMessagePart.Audio})
        assertTrue(output.toString().contains("1646ms")); assertTrue(output.toString().contains("2293ms"))
    }
    @Test fun wrongBoxIsNotReadOrForwarded()=runBlocking {
        val s=session();s.prepare(listOf(clip));val t=call(s,"""{"crop":[1,1,0,0]}""")
        assertEquals(1,jobs.size);assertFalse(s.awaitingDelivery());assertTrue(t.output.toString().contains("crop"))
    }
    @Test fun audioOnlyStillReturnsAnAudioSample()=runBlocking {
        val s=session();s.prepare(listOf(clip));val t=call(s,"""{"detail":"high"}""",0)
        val output=s.prepare(listOf(clip,UIMessage(role=MessageRole.ASSISTANT,parts=listOf(t)))).last().getTools().single().output
        assertEquals(1,output.count{it is UIMessagePart.Audio});assertFalse(output.any{it is UIMessagePart.Image})
    }
    @Test fun oversizedHighDetailReadDoesNotEvictAnEarlierUndeliveredCall()=runBlocking {
        val s=session();s.prepare(listOf(clip));val first=call(s);oversize=true
        val tooLarge=call(s,"""{"detail":"high"}""",12);assertTrue(tooLarge.output.toString().contains("未发送"));assertTrue(s.awaitingDelivery())
        val out=s.prepare(listOf(clip,UIMessage(role=MessageRole.ASSISTANT,parts=listOf(first)))).last().getTools().single().output
        assertEquals(4,out.count{it is UIMessagePart.Image})
    }
    @Test fun exactHundredthCoordinatesDoNotLeakAnAdjacentPixel() {
        assertEquals(VideoBox(29,29,1,1),VideoRegion(.29,.29,.30,.30).box(100,100))
        assertEquals(VideoBox(6,54,1,1),VideoRegion(.06,.54,.07,.55).box(100,100))
    }
    @Test fun wholePixelPercentageBoundariesAreExactOnAllFourSides() {
        for (dim in listOf(100,200,500,1000,2000,4000)) for (i in 0 until 100) {
            val step=dim/100
            val b = VideoRegion(i/100.0,i/100.0,(i+1)/100.0,(i+1)/100.0).box(dim,dim)
            assertEquals(VideoBox(i*step,i*step,step,step),b)
        }
    }
    @Test fun fractionalEdgesStillCoverTheIntersectingPixels() {
        assertEquals(VideoBox(28,28,3,3),VideoRegion(.2899,.2899,.3001,.3001).box(100,100))
    }
}

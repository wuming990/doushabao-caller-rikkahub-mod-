package me.rerere.rikkahub.data.ai.account

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.acp.*
import me.rerere.rikkahub.data.gemini.*

class GoogleAccountsTest {
    private val abc = GoogleRoster().add(GoogleSeat("a", "同名")).add(GoogleSeat("b", "同名")).add(GoogleSeat("c", "C"))
    @Test fun noAutomaticSwitchWithoutOptIn() {
        assertEquals("a", abc.current)
        assertEquals(abc, abc.exhausted(abc.stamp()))
        assertEquals("b", abc.select("b").current)
    }
    @Test fun sortedOrderDrivesAdvanceAndWrap() {
        val b = abc.cache(true).reorder(listOf("b","a","c"))
        assertEquals("b", b.current)
        val a=b.exhausted(b.stamp()); assertEquals("a",a.current)
        val c=a.exhausted(a.stamp()); assertEquals("c",c.current)
        assertEquals("b",c.exhausted(c.stamp()).current)
    }
    @Test fun staleFailuresCannotDisplaceManualReselection() {
        val x = abc.cache(true); val y=x.select("b").select("a")
        assertEquals(y,y.exhausted(x.stamp())); assertEquals(x,x.reorder(listOf("a","a","b")))
        val b=x.exhausted(x.stamp()); assertEquals(b,b.exhausted(x.stamp()))
    }
    @Test fun noncurrentRefreshAndRenameNeverSelectAnotherAccount() {
        val updated=abc.rename("b","新号").usage("b",GoogleUsage(400, listOf(QuotaLine("G","5 小时",0.2,999L))))
        assertEquals("a", updated.current);assertNull(updated.rows[0].usage)
        assertEquals(400L,updated.rows[1].usage!!.checkedAt)
        val back=Json.decodeFromString<GoogleRoster>(Json.encodeToString(GoogleRoster.serializer(),updated))
        assertEquals(updated,back);assertEquals("新号",back.rows[1].title)
        assertEquals(abc.remove("b"),abc.remove("b").usage("b",updated.rows[1].usage!!))
    }
    @Test fun removingSelectedKeepsOthersAndPicksFollowing() {
        val b=abc.select("b");assertEquals("c",b.remove("b").current);assertEquals("b",b.remove("a").current)
        assertNull(abc.remove("b").remove("c").remove("a").current)
    }
    @Test fun webShowsRemainingNotConsumedAndConvertsSeconds() {
        val q = parseWebQuota(listOf(row("[2,[[125,0.8,1,[[1800000000]]],[113,0.15,2],[23,null,3]]]")), 77)
        assertEquals(77L,q.checkedAt);assertEquals(0.2,q.lines.first().remaining!!,0.00001)
        assertEquals(1800000000000L,q.lines.first().resetAt); assertEquals(0.85,q.lines[1].remaining!!,0.00001)
        assertEquals("23",q.lines.last().amount);assertEquals("Pro",q.tier)
    }
    private fun row(body:String, method:String="jSf9Qc")=buildJsonArray { add("wrb.fr");add(method);add(body) }
    @Test fun webNoFabricatedLimits() {
        for (s in listOf("[]","[1,[]]","[1,[[null,null,1]]]","[1,[[null,-1,1]]]","[2,[[40,1.2,2]]]","[1,[[1,true,1]]]","[1,[[2,0,8]]]"))
            assertTrue(runCatching { parseWebQuota(listOf(row(s)), 1000) }.isFailure)
        assertTrue(runCatching {parseWebQuota(listOf(row("[2,[[30,0,1]]]","otAQ7b")),0)}.isFailure)
        val q=parseWebQuota(listOf(row("[2,[[0,1,2,[[0]]]]]")), 40)
        assertEquals(1,q.lines.size);assertEquals(0.0,q.lines.single().remaining!!,0.0);assertNull(q.lines.single().resetAt)
    }
    @Test fun acpSeparateGroupsDoNotInvertOrFillMissingWindows() {
        val q=parseAcpQuota("""{"status":"SUCCESS","command":{"name":"usage","data":{"groups":[{"name":"Gemini","buckets":[{"window":"5h","remaining_fraction":0.25,"reset_time":"2027-01-15T08:00:00Z"},{"window":"weekly","remaining_fraction":0.75}]},{"name":"Others","buckets":[{"window":"weekly","remaining_fraction":0}]},{"name":"Points","buckets":[{"remaining_amount":42}]}]}}}""",15)
        assertEquals(4,q.lines.size);assertEquals("Gemini",q.lines[0].group);assertEquals(0.25,q.lines[0].remaining!!,0.0)
        assertEquals(1800000000000L,q.lines.first().resetAt);assertEquals("Others",q.lines[2].group)
        assertEquals(0.0,q.lines[2].remaining!!,0.0);assertEquals("42",q.lines.last().amount)
    }
    @Test fun acpErrorOrTokenCountersAreNotBalance() {
        for (s in listOf("{}", "{\"usage\":{\"totalTokens\":24}}", "{\"status\":\"ERROR\"}","""{"status":"SUCCESS","command":{"name":"usage","data":{"groups":[{"name":"x","buckets":[{"window":"5h"}]}]}}}"""))
            assertTrue(runCatching{parseAcpQuota(s,2)}.isFailure)
    }
    @Test fun exactPercentAndAlmostEmptyStayDistinct() {
        val q=parseWebQuota(listOf(row("[2,[[0,0.8,1]]]")), 70)
        fun show(f:Double)=me.rerere.rikkahub.ui.pages.setting.components.googleQuotaText(QuotaLine("G","5h",f), 1)
        assertTrue(show(q.lines.single().remaining!!).contains("20%"))
        assertTrue(show(0.0001).contains("<1%"));assertTrue(show(0.0).contains(" 0%"))
    }
    @Test fun reservedAmountsWithoutWindowsAreNotLost() {
        val u=parseAcpQuota("""{"status":"SUCCESS","command":{"name":"usage","data":{"groups":[{"name":"group","buckets":[{"name":"模型可用量","remaining_fraction":0.1}]}]}}}""",5)
        assertEquals(0.1,u.lines.single().remaining!!,0.0)
    }
    @Test fun activeLoginNeverAppearsInDiagnosticText() {
        val a=GoogleSeat("a","A",cookie="example-private-value")
        assertFalse(GoogleRoster().add(a).toString().contains("example-private-value"))
    }

    @Test fun oldAccountListsStillStartEnabledAndPreserveNames() {
        val old=Json.decodeFromString<GoogleRoster>("""{"current":"a","rows":[{"id":"a","title":"私人"},{"id":"b","title":"工作"}]}""")
        assertTrue(old.rows.all { it.enabled })
        val named=old.identify("b","work+2@test.example")
        assertEquals("工作",named.rows.last().displayLabel());assertEquals("work+2@test.example",named.rows.last().email)
        assertEquals("a",named.current);assertEquals(old.stamp(),named.stamp());assertEquals(named,named.identify("b",null))
        assertNotEquals(named.rows.first().localTag(),named.rows.last().localTag())
        assertEquals(named.rows.first().localTag(),named.rename("a","新").reorder(listOf("b","a")).rows.last().localTag())
        assertFalse(named.toString().contains("work+2"))
    }
    @Test fun pauseSkipsManualPickOrderRemovalAndUsageRotation() {
        val list=abc.cache(true).setEnabled("b",false)
        assertEquals(list,list.select("b"));assertEquals("c",list.exhausted(list.stamp()).current)
        assertEquals("c",list.remove("a").current); assertEquals("c",list.reorder(listOf("b","c","a")).current)
        assertEquals("a",list.select("c").setEnabled("c",false).current)
        assertEquals("c",list.setEnabled("a",false).setEnabled("b",true).current)
        assertEquals("c",abc.setEnabled("b",false).setEnabled("a",false).current)
    }
    @Test fun allPausedPersistsAndCanResumeOne() {
        val a=abc.cache(true).setEnabled("a",false).setEnabled("c",false).setEnabled("b",false)
        val saved=Json.decodeFromString<GoogleRoster>(Json.encodeToString(GoogleRoster.serializer(),a))
        assertEquals(3,saved.rows.size);assertNull(saved.selected());assertNull(saved.current)
        assertNull(saved.remove("b").current);assertNull(saved.exhausted(saved.stamp()).current)
        assertNull(saved.reorder(listOf("c","b","a")).current);assertEquals("b",saved.setEnabled("b",true).current)
        assertEquals("d",saved.add(GoogleSeat("d","D")).current)
        val only=saved.setEnabled("a",true);assertEquals(only,only.exhausted(only.stamp()))
        assertEquals(only,only.exhausted(abc.stamp()));assertEquals(only,only.setEnabled("a",true))
    }
    @Test fun webOwnerFromBootstrapNotChatOrAnotherAccount() {
        val first="""<script nonce="123">window.WIZ_global_data = {"other":"someone@example.org","oPEP7c":"new+1\u0040test.example","SNlM0e":"abc"};</script>"""
        assertEquals("new+1@test.example",webAccountEmail(first))
        assertNull(webAccountEmail("""<div>someone@test.example</div><script>var data={"oPEP7c":"bad@test.example"}</script>"""))
        assertNull(webAccountEmail(first+first.replace("new+1","other")))
        assertNull(webAccountEmail("""<script>WIZ_global_data={"chat":{"oPEP7c":"bad@example.invalid"}}</script>"""))
        assertNull(webAccountEmail(first.replace("new+1","\\nsecret ")))
        assertNull(webAccountEmail(first.replace("new+1","foo@bar.example,")))
    }
    @Test fun acpEmailOnlyFromExplicitStatusLines() {
        assertEquals("Name+2@test.example",acpAccountEmail("Signed in as Name+2@test.example (Google OAuth).\n"))
        assertEquals("me@test.example",acpAccountEmail("Logged in as me@test.example."))
        assertNull(acpAccountEmail("Error: contact owner@test.example"))
        assertNull(acpAccountEmail("Signed in as a@test.example (Google OAuth).\nSigned in as b@test.example (Google OAuth)."))
    }
    @Test fun weeklyFirstScreenshotKeepsResetsAndPercentagesAttached() {
        val raw=parseWebQuota(listOf(row("[2,[[100,0.015,2,[[1798604940]]],[100,0,1,[[1798442940]]],[7,null,3]]]")),5)
        val saved=Json.decodeFromString<GoogleUsage>(Json.encodeToString(GoogleUsage.serializer(),raw))
        val ordered=saved.displayGroups().getValue("Gemini")
        assertEquals(listOf("5 小时","每周","AI 点数"),ordered.map{it.window})
        assertEquals(listOf(1798442940000L,1798604940000L,null),ordered.map{it.resetAt})
        assertEquals(listOf(1.0,0.985,null),ordered.map { it.remaining });assertEquals("7",ordered.last().amount)
        assertTrue(me.rerere.rikkahub.ui.pages.setting.components.googleQuotaText(ordered[1],1).contains("98.5%"))
        assertEquals(ordered,raw.copy(lines=raw.lines.reversed()).displayGroups().getValue("Gemini"))
    }
    @Test fun identicalNamesAndEmailsKeepTheirOwnLabelsAfterDrag() {
        val saved=abc.identify("a","same@test.example").identify("b","same@test.example")
        val labelA=saved.labelFor(saved.rows[0]);val labelB=saved.labelFor(saved.rows[1])
        assertNotEquals(labelA,labelB);assertEquals("C",saved.labelFor(saved.rows[2]))
        val moved=saved.reorder(listOf("b","c","a"));assertEquals(labelB,moved.labelFor(moved.rows.first()))
        assertFalse(GoogleRoster().allPaused);assertTrue(saved.remove("b").remove("c").setEnabled("a",false).allPaused)
    }
    @Test fun groupsDoNotMixOrAddMissingWindows() {
        val a=QuotaLine("First","weekly",0.3);val b=QuotaLine("Second","7d",0.09)
        val c=QuotaLine("Second","5h",0.15);val d=QuotaLine("Second","Other",0.8)
        val groups=GoogleUsage(7,listOf(a,b,d,c)).displayGroups()
        assertEquals(listOf("First","Second"),groups.keys.toList());assertEquals(listOf(a),groups["First"]);assertEquals(listOf(c,b,d),groups["Second"])
    }
}

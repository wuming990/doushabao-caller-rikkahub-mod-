package me.rerere.rikkahub.service

import kotlinx.serialization.encodeToString
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.AutoCompressModelOverride
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class AutoPlanTest {
    @Test fun upgradingAProportionMustFreezeJustOneNumber() {
        val p=migrated(false,true)
        assertEquals(p.limit(model),p.limit(model.copy(contextLength=1000000)))
        assertEquals(p.limit(model),p.copy(fork=true).limit(model.copy(contextLength=400000)))
    }
    @Test fun switchingFromInPlaceToForkNeverFallsBackToLegacyPercent() {
        val manual=migrated(false,true).copy(tokens=272000, fork=true)
        assertEquals(272000,manual.limit(model));assertEquals(272000,manual.copy(fork=false).limit(model))
    }
    private val model = Model(contextLength = 200_000)
    private val user = Assistant(autoCompressTriggerTokens = 115_200,chatModelId=model.id)
    private val fixtureProvider = me.rerere.ai.provider.ProviderSetting.OpenAI(models=listOf(model))
    private fun migrated(plus: Boolean, general: Boolean, classic: Boolean = true): AutoPlan = Settings(
        providers = listOf(fixtureProvider), assistants = listOf(user.copy(enableAutoCompress = plus)), enableAutoCompress = general,
        compressUseClassicMode = classic, autoCompressThreshold = 0.6f, compressClassicProtectUserMessages = true,
        preferLocalReplyCompression = true,
    ).adoptAutoPlans().assistants.single().autoPlan()

    @Test fun noOldSwitchIsOff() { assertFalse(migrated(false, false).enabled) }
    @Test fun onlyPlusRetainsForkAndItsSmartAlgorithm() {
        val p = migrated(true,false); assertTrue(p.forSend); assertFalse(p.inPlace); assertFalse(p.classic)
        assertEquals(115200,p.limit(model));assertTrue(p.localFirst)
    }
    @Test fun generalConvertsToFixedAndRetainsMidTurn() {
        val p = migrated(false,true);assertTrue(p.inPlace);assertTrue(p.during);assertFalse(p.forSend)
        assertTrue(p.protect);assertTrue(p.classic);assertEquals(120000,p.limit(model));assertFalse(p.bothWereOn)
    }
    @Test fun bothOldSwitchesNeverProduceTwoRoutes() {
        val p = migrated(true,true);assertTrue(p.forSend);assertFalse(p.inPlace);assertFalse(p.during);assertTrue(p.bothWereOn)
        assertEquals(115200,p.limit(model))
    }
    @Test fun storedOffCannotBeReenabledByAStaleLegacyFlag() {
        val off = AutoPlan(enabled=false, fork=false)
        val old = Settings(enableAutoCompress=true, assistants=listOf(user.copy(enableAutoCompress=true,compression=off)))
        assertEquals(off, old.adoptAutoPlans().adoptAutoPlans().assistants.single().autoPlan())
        assertFalse(old.adoptAutoPlans().enableAutoCompress)
    }
    @Test fun turnOffWithoutLosingCurrentChoice() {
        val p = migrated(false,true).copy(enabled=false);assertFalse(p.inPlace);assertFalse(p.forSend);assertFalse(p.during)
        assertTrue(p.copy(enabled=true).during)
    }
    @Test fun settingsAreSpecificToTheAssistantAndDoNotSwitchWhenUsingManual() {
        val other = Assistant()
        val initial = Settings(assistants=listOf(user,other),enableAutoCompress=true).adoptAutoPlans()
        val changed=initial.editAutoPlan(user.id){it.copy(enabled=false,classic=true,localFirst=true)}.copy(compressUseClassicMode=false)
        val one=changed.assistants.first().autoPlan();val two=changed.assistants.last().autoPlan()
        assertTrue(one.classic && one.localFirst && !one.enabled);assertTrue(two.enabled && !two.classic && !two.localFirst)
        assertEquals(initial.assistants.last(),changed.assistants.last())
    }
    @Test fun noLossOverAssistantBackupRoundTrip() {
        val p=migrated(true,true).copy(classic=true,afterReplyOnly=true,tokens=370000)
        assertEquals(p,JsonInstant.decodeFromString<Assistant>(JsonInstant.encodeToString(user.copy(compression=p))).autoPlan())
    }
    @Test fun userChosenModelWinsWithoutChangingAnotherAssistant() {
        val p=migrated(false,true).copy(overrides=listOf(AutoCompressModelOverride(model.id,420_000)))
        assertEquals(420000,p.limit(model));assertEquals(120000,p.limit(model.copy(id=Uuid.random())))
        assertEquals(420000,p.copy(fork=true).limit(model))
    }
    @Test fun replyOnlyNeverRunsBetweenTools() {
        val p=migrated(false,true).copy(afterReplyOnly=true);assertTrue(p.inPlace);assertFalse(p.during);assertFalse(p.forSend)
    }
    @Test fun everySwitchCombinationHasOneOrNoRoute() {
        for(fork in listOf(true,false))for(enabled in listOf(true,false))for(classic in listOf(true,false))for(end in listOf(true,false)) {
            val p=AutoPlan(enabled=enabled,fork=fork,classic=classic,afterReplyOnly=end)
            assertEquals(if(enabled)1 else 0,listOf(p.forSend,p.inPlace).count{it});assertEquals(enabled&&!fork&&!end,p.during)
        }
    }
    @Test fun exact60PercentNotOneLate() {
        val p=migrated(false,true);assertFalse(p.reached(119999,model));assertTrue(p.reached(120000,model));assertTrue(p.reached(120001,model))
    }
    @Test fun customCountIsIndependentOfWindowSize() {
        val p=AutoPlan(enabled=true,tokens=123456);assertEquals(123456,p.limit(model.copy(contextLength=100001)))
        assertEquals(123456,p.limit(model.copy(contextLength=Int.MAX_VALUE)))
    }
    @Test fun unknownCapacityIsNotAZeroThreshold() {
        val p=migrated(false,true);assertTrue(p.reached(120000,model.copy(contextLength=0)));assertFalse(p.reached(null,model))
        assertFalse(p.reached(100000,null));assertFalse(p.copy(enabled=false).reached(200000,model))
    }
    @Test fun percentageDoesNotRoundUpToTheMark() {
        assertEquals("79.99",precisePercent(799999,1000000));assertEquals("80.00",precisePercent(800000,1000000));assertEquals("99.99",precisePercent(199999,200000));assertEquals("100.00",precisePercent(200000,200000))
    }
    @Test fun accurateInputIncludingOldDefaultAndLargeValues() {
        assertEquals("115.2",thresholdK(115200));assertEquals("1500",thresholdK(1500000));assertEquals(115200,parseThresholdK("115.2"))
        assertNull(parseThresholdK(""));assertNull(parseThresholdK("0"));assertNull(parseThresholdK("0.0009"));assertNull(parseThresholdK("999999999999"));assertEquals(Int.MAX_VALUE,parseThresholdK(thresholdK(Int.MAX_VALUE)))
    }
    @Test fun oldModelOverridesAreStillSharedAndUseSameNumberForBothRoutes() {
        val rule=AutoCompressModelOverride(model.id,236001);val s=Settings(assistants=listOf(user.copy(enableAutoCompress=true),Assistant()),autoCompressModelOverrides=listOf(rule)).adoptAutoPlans()
        val next=s.editAutoPlan(user.id){it.copy(fork=false,tokens=400000)}
        for(a in next.assistants)assertEquals(236001,next.autoPlanFor(a).limit(model))
        assertEquals(400000,next.autoPlanFor(next.assistants.first()).limit(model.copy(id=Uuid.random())))
    }
    @Test fun noCapacityOnUpgradeKeepsPreviousManualNumber() {
        val s=Settings(assistants=listOf(user),providers=emptyList(),enableAutoCompress=true).adoptAutoPlans()
        assertEquals(115200,s.autoPlanFor(s.assistants.single()).limit(model))
    }
    @Test fun disabledStaysOffAndManualModeDoesNotLeakAfterRestore() {
        val s=Settings(assistants=listOf(user),enableAutoCompress=true).adoptAutoPlans().editAutoPlan(user.id){it.copy(enabled=false,classic=false)}
        val restored=JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(s.copy(compressUseClassicMode=true))).adoptAutoPlans()
        assertFalse(restored.autoPlanFor(restored.assistants.single()).enabled);assertFalse(restored.autoPlanFor(restored.assistants.single()).classic)
    }
    @Test fun olderAssistantPageCannotReenableOrResetCompression() {
        val stale=user.copy(enableAutoCompress=true,compression=AutoPlan(enabled=true))
        val actual=user.copy(compression=AutoPlan(enabled=false,tokens=390456,classic=true,localFirst=true))
        val merged=stale.copy(name="other option").keepingCompressionFrom(actual)
        assertEquals("other option",merged.name);assertEquals(actual.compression,merged.compression);assertFalse(merged.enableAutoCompress)
    }
    @Test fun countsOnBothSidesOfAllPresetLimits() {
        for (size in listOf(128000,200000,1000000)) for(p in 50..95 step 5){
            val cutoff=size/100*p;val m=model.copy(contextLength=size)
            val cfg=Settings(assistants=listOf(user),providers=listOf(fixtureProvider.copy(models=listOf(m))),enableAutoCompress=true,autoCompressThreshold=p/100f).adoptAutoPlans().assistants.single().autoPlan()
            assertEquals(cutoff,cfg.tokens)
            assertFalse(cfg.reached(cutoff-1,m));assertTrue(cfg.reached(cutoff,m));assertTrue(cfg.reached(cutoff+1,m))
        }
    }
}

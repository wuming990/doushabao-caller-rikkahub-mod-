package me.rerere.rikkahub.ui.pages.setting.components

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderSetting.GeminiWeb
import me.rerere.rikkahub.data.ai.account.GoogleRoster
import me.rerere.rikkahub.data.gemini.*
import me.rerere.rikkahub.ui.activity.GeminiWebLoginActivity

// v1090: top-level provider only. A model override remains its own single login draft.
@Composable
internal fun WebAccountPanel(provider: GeminiWeb, accounts:WebAccounts, service:GeminiWebProvider, verifying:Boolean): Boolean {
    val scope = rememberCoroutineScope()
    val context=LocalContext.current
    val latest by rememberUpdatedState(provider)
    var roster by remember(provider.id) { mutableStateOf<GoogleRoster?>(null) }
    var unreadable by remember(provider.id) { mutableStateOf(false) }
    var confirmReset by remember(provider.id) { mutableStateOf(false) }
    var loading by remember(provider.id) { mutableStateOf(true) }
    var busy by remember(provider.id) { mutableStateOf(false) }
    var failed by remember(provider.id) { mutableStateOf<String?>(null) }
    var checking by remember(provider.id) { mutableStateOf<String?>(null) }
    var identifying by remember(provider.id) { mutableStateOf<String?>(null) }
    var status by remember(provider.id) { mutableStateOf("") }
    var pending by rememberSaveable(provider.id.toString()) { mutableStateOf<String?>(null) }
    LaunchedEffect(provider.id,provider.cookie,provider.userAgent,provider.localLogins) {
        loading=true
        try { roster=accounts.read(provider);unreadable=false }
        catch (cancel:CancellationException) { throw cancel }
        catch (_:Exception) { roster=null;unreadable=true;status="无法读取本机账号列表，原登录未修改" }
        finally { loading=false }
    }
    fun change(block:(GoogleRoster)->GoogleRoster) {
        if (busy || checking!=null || identifying!=null || loading || verifying) return
        busy=true;status=""
        scope.launch {
            try { accounts.edit(provider,block) }
            catch (cancel:CancellationException) { throw cancel }
            catch (_:Exception) { status="账号未更新，请检查是否有未保存的登录修改" }
            finally { busy=false }
        }
    }
    // Only keep a non-secret fingerprint across activity recreation.
    fun mark(p:GeminiWeb)=webLoginSnapshot(p)
    val add=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val expected=pending;pending=null
        val cookie=result.data?.getStringExtra(GeminiWebLogin.EXTRA_COOKIE)
        val ua=result.data?.getStringExtra(GeminiWebLogin.EXTRA_USER_AGENT)
        val original=latest
        if (result.resultCode!=Activity.RESULT_OK || cookie.isNullOrBlank()) {
            status=if(result.data?.hasExtra(GeminiWebLogin.EXTRA_ERROR)==true) "未能完成登录，原账号未改变" else ""
        } else if(expected!=mark(original) || ua.isNullOrBlank()) {
            status="登录过程中配置已变化，请重新添加"
        } else {
            busy=true;status="正在验证新账号…"
            scope.launch {
                try {
                    val login=original.copy(cookie=cookie,userAgent=ua,localLogins="")
                    val email = service.verifyLoginHome(login)
                    check(latest.sameBook(original))
                    val after=accounts.edit(original) { rosterBefore ->
                        val row = login.webSeat(rosterBefore.title())
                        rosterBefore.add(row).identify(row.id,email)
                    }
                    status="已添加 ${accounts.read(after).rows.last().title}"
                } catch (cancel:CancellationException) { throw cancel }
                catch (_:Exception) { status="添加失败，请检查登录是否有效或账号是否重复" }
                finally { busy=false }
            }
        }
    }
    if(unreadable && !loading) {
        OutlinedButton(onClick={confirmReset=true},enabled=!busy) { Text("重新建立本机列表") }
        if(confirmReset) AlertDialog(onDismissRequest={confirmReset=false},
            title={Text("仅保留当前登录？")},
            text={Text("本机无法读取旧列表。重建后其他账号需要重新添加。")},
            confirmButton={TextButton(onClick={
                confirmReset=false;busy=true
                scope.launch {
                    try {accounts.restartLocalList(provider);status="已重建"}
                    catch(c:CancellationException){throw c}
                    catch(_:Exception){status="未重建账号列表"}
                    finally {busy=false}
                }
            }){Text("确认重建")}},dismissButton={TextButton(onClick={confirmReset=false}){Text("取消")}})
    }
    val list=roster
    if(list!=null && list.rows.isNotEmpty()) GoogleAccountCards(
        roster=list,busy=verifying || busy || loading || pending!=null,refreshing=checking,errorId=failed,
        onAdd={
            pending=mark(provider); status=""
            try { add.launch(GeminiWebLoginActivity.createIntent(context,requireFreshLogin=true)) }
            catch (_:Exception) { pending=null;status="无法打开登录页" }
        },
        identifying=identifying,
        onEnabledChange={id,on -> change { it.setEnabled(id,on) }},
        onIdentify={ id ->
            if (identifying == null && checking == null && !busy && !loading && !verifying) {
                identifying=id; status=""; failed=null
                scope.launch {
                    try {
                        if (!accounts.identify(provider,id,service)) status="未获取到邮箱，可使用改名添加备注"
                    } catch (cancel:CancellationException) { throw cancel }
                    catch (_:Exception) { status="未能识别邮箱，请检查该账号登录" }
                    finally { identifying=null }
                }
            }
        },
        onSelect={id->change{it.select(id)}},onOrder={ids->change{it.reorder(ids)}},
        onRename={id,name->change{it.rename(id,name)}},onRemove={id->change{it.remove(id)}},
        onKeep={keep->change{it.cache(keep)}},
        onRefresh={ id->
            if (checking==null && identifying==null && !busy && !loading && !verifying) {
                checking=id;failed=null;status=""
                scope.launch {
                    try { accounts.refresh(provider,id,service) }
                    catch(cancel:CancellationException) {throw cancel}
                    catch(_:Exception) {failed=id}
                    finally {checking=null}
                }
            }
        },removeText="移除",
    )
    if(status.isNotEmpty()) Text(status,style=MaterialTheme.typography.bodySmall)
    return !loading && !unreadable && list?.allPaused == true
}

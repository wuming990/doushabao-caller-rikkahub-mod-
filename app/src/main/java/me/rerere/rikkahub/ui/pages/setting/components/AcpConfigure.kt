package me.rerere.rikkahub.ui.pages.setting.components

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.acp.*
import org.koin.compose.koinInject

@Composable
internal fun AcpConfigure(provider: ProviderSetting.AntigravityAcp, onEdit: (ProviderSetting) -> Unit) {
    val runtime=koinInject<AcpRuntime>()
    val state by runtime.state.collectAsState()
    val context=LocalContext.current
    var confirm by remember { mutableStateOf("") }
    var openError by remember { mutableStateOf(false) }
    var code by remember(state.loginLink) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=14.dp), verticalArrangement=Arrangement.spacedBy(10.dp)) {
        val status = state.status.ifBlank { if (state.installed) "组件已安装" else "" }
        if (status.isNotEmpty()) Text(status, color = MaterialTheme.colorScheme.primary)
        if (state.busy && state.loginLink==null) LinearProgressIndicator(Modifier.fillMaxWidth())
        when {
            state.loginLink!=null -> {
                Button(onClick={
                    val url=state.loginLink?.let(::acpLoginLink) ?: return@Button
                    openError=runCatching {context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))}.isFailure
                }) { Text("在浏览器登录 Google") }
                if(openError) Text("无法打开浏览器，请确认手机已安装浏览器",color=MaterialTheme.colorScheme.error)
                OutlinedTextField(value=code,onValueChange={code=it.trim()},modifier=Modifier.fillMaxWidth(),singleLine=true,
                    label={Text("浏览器返回的一次性授权码")},visualTransformation=PasswordVisualTransformation())
                Text("不要填写密码或分享授权码。",style=MaterialTheme.typography.bodySmall)
                Button(enabled=code.isNotBlank(),onClick={runtime.submit(code);code=""}) {Text("完成登录")}
            }
            !state.installed && !state.busy -> Button(onClick={confirm="install"}) {Text("安装官方组件")}
            state.installed && !state.busy -> {
                if (state.loggedIn!=true) Button(onClick={runtime.signIn()}) {Text("使用 Google 登录")}
                if (state.loggedIn==true && !provider.enabled) Button(onClick={onEdit(provider.copy(enabled=true))}) {Text("启用反重力 ACP")}
                Row {TextButton(onClick={runtime.refresh()}) {Text("检查登录状态")}
                    if (state.loggedIn!=false) TextButton(onClick={confirm="logout"}) {Text("退出此账号")}}
            }
        }
        if (state.busy) TextButton(onClick={runtime.cancel();code=""}) {Text("取消本次操作")}
    }
    if(confirm.isNotEmpty()) {
        val installing=confirm=="install"
        AlertDialog(onDismissRequest={confirm=""},title={Text(if(installing)"安装反重力运行组件？" else "退出反重力 ACP？")},
            text={Text(if(installing)"从 Google 和 Ubuntu 下载约 149 MB，需留出 850 MB。此入口单独登录，对话和附件由 Google 处理，使用账号额度。" else "仅退出新通道，不影响旧反重力账号和手机上的对话。")},
            confirmButton={TextButton(onClick={ confirm="";if(installing)runtime.install() else runtime.signOut() }) {Text(if(installing)"确认下载" else "确认退出")}},
            dismissButton={TextButton(onClick={confirm=""}) {Text("取消")}})
    }
}

internal fun acpAnswer(fields:List<AcpField>,texts:Map<String,String>,checked:Map<String,Set<String>>):JsonObject? {
    val result=linkedMapOf<String,JsonElement>()
    for (f in fields) {
        val text=texts[f.id].orEmpty().trim()
        val chosen=checked[f.id].orEmpty()+listOf(text).filter(String::isNotBlank)
        if (text.isEmpty() && (!f.multi || chosen.isEmpty())) { if (f.required) return null else continue }
        result[f.id]=when (f.type) {
            "integer" -> JsonPrimitive(text.toLongOrNull() ?: return null)
            "number" -> JsonPrimitive(text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null)
            "boolean" -> JsonPrimitive(text.toBooleanStrictOrNull() ?: return null)
            else -> if(f.multi) JsonArray(chosen.map { JsonPrimitive(it) }) else JsonPrimitive(text)
        }
    }
    return JsonObject(result)
}

@Composable
internal fun AcpConversationPrompt(chat:String) {
    val owner=androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(chat,owner) {
        val observer=androidx.lifecycle.LifecycleEventObserver { _,event ->
            when(event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> AcpSessions.attach(chat)
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE, androidx.lifecycle.Lifecycle.Event.ON_STOP -> AcpSessions.detach(chat)
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); AcpSessions.detach(chat) }
    }
    val items by AcpQuestions.items.collectAsState()
    val q=items.firstOrNull {it.chat==chat} ?: return
    key(q) {
        val text=remember {mutableStateMapOf<String,String>()}
        val checked=remember {mutableStateMapOf<String,Set<String>>()}
        val response=acpAnswer(q.fields,text,checked)
        fun decline() {q.answer.complete(null)}
        AlertDialog(onDismissRequest={decline()}, title={Text(q.title)}, text={
            Column(Modifier.fillMaxWidth().heightIn(max=420.dp).verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(8.dp)) {
                if(q.details.isNotBlank()) Text(q.details)
                q.fields.forEach { f ->
                    Text(f.title,style=MaterialTheme.typography.titleSmall)
                    f.options.forEach { option ->
                        val active=if(f.multi)option in checked[f.id].orEmpty() else text[f.id]==option
                        OutlinedButton(onClick={
                            if(f.multi) {val before=checked[f.id].orEmpty();checked[f.id]=if(active) before-option else before+option}
                            else text[f.id]=option
                        },modifier=Modifier.fillMaxWidth()) {Text((if(active)"✓ " else "")+option)}
                    }
                    OutlinedTextField(value=text[f.id].orEmpty(),onValueChange={text[f.id]=it},
                        label={Text(if(f.multi)"其他补充（可选）" else "你的回答")},modifier=Modifier.fillMaxWidth())
                }
            }
        }, confirmButton={TextButton(enabled=response!=null,onClick={q.answer.complete(response)}) {Text(if(q.fields.isEmpty())"仅允许这一次" else "提交回答")}},
            dismissButton={TextButton(onClick={decline()}) {Text(if(q.fields.isEmpty())"拒绝" else "不回答")}})
    }
}

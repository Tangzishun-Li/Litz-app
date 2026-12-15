package site.litzs.pulse.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.theme.WenKai

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import org.json.JSONObject

import java.time.format.DateTimeFormatter

@Composable
internal fun BookProgressDesk(v:Volume,onPulled:((ReadingLocation)->Unit)?=null,close:()->Unit) {
    val c=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var label by remember {mutableStateOf("")}
    var error by remember {mutableStateOf(false)}
    var stage by remember {mutableStateOf("")}
    var task by remember {mutableStateOf<Job?>(null)}
    var busy by remember {mutableStateOf(false)}
    var committing by remember {mutableStateOf(false)}
    val sync=remember {LibrarySync(c,LibraryNet(notice={stage=it})){stage=it}}
    var data by remember {mutableStateOf<LibraryState?>(null)}
    var preview by remember {mutableStateOf<ProgressReview?>(null)}
    var choice by remember {mutableStateOf<Boolean?>(null)}
    var password by remember {mutableStateOf("")}
    var twice by remember {mutableStateOf("")}
    val saved=sync.automatic && password.isEmpty()
    val first=data?.head?.isEmpty()==true
    val ready=(!first && saved) || (password.length in 10..256 && (!first || twice==password))
    val stamp=remember {DateTimeFormatter.ofPattern("yyyy-MM-dd  HH:mm").withZone(ZoneId.systemDefault())}
    fun perform(action:suspend ()->Unit){
        if(busy)return
        label=""
        error=false
        stage="正在核对云端目录"
        busy=true
        task=scope.launch {
            try {action()}
            catch(e:CancellationException){label="已停止，请重新核对进度";throw e}
            catch(e:Exception){error=true;label=libraryError(e);preview=null}
            finally {busy=false;committing=false;stage=""}
        }
    }
    fun checkServer()=perform {
        preview=null
        if(!SettingsRepository(c).current().servicesReady)throw LibraryIssue("请先在连接设置中绑定手机和服务器")
        data=sync.poll()
    }
    LaunchedEffect(v.id) {checkServer()}
    @Composable fun row(name:String,p:ReadingLocation) {
        Column(Modifier.fillMaxWidth().padding(vertical=5.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Strong(name,16,Tide,modifier=Modifier.weight(1f))
                Small(stamp.format(Instant.ofEpochSecond(p.at)))
            }
            Strong(p.caption(),20)
            val chapter=v.pages.getOrNull(p.page)
            if(chapter!=null && p.section==SectionKey.stable(v,p.page))Small(chapter.title,lines=2)
        }
    }
    LibrarySheet("本书进度",{if(!committing)close()},v.title) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            val diff=preview
            row("手机",diff?.local?:ReadingLocation.of(v))
            HorizontalDivider(color=Line)
            val other=diff?.remote
            if(other!=null)row("服务器",other)
            if(data!=null) {
                if(saved && !first)Small("使用手机已保存的书库口令",Tide)
                else {
                    PasswordField(password,if(first)"新建书库口令 · 至少 10 个字符" else "书库口令",!busy){
                        password=it.take(256);preview=null
                    }
                    if(first)PasswordField(twice,"再次输入书库口令",!busy){twice=it.take(256);preview=null}
                }
            }
            if(!busy && diff!=null) {
                when {
                    !diff.compatible->Notice("两边的版本或分章不同，不能直接复制页码。请先核对来源和目录。",true)
                    other==null->{
                        Notice(if(v.online)"服务器没有这本书。可以单独上传连载目录、进度和笔记，不含缓存正文或站点登录信息。"
                            else "服务器没有这本书。可以单独上传加密后的原件、进度和笔记。")
                        Button({choice=true},Modifier.fillMaxWidth()){Text("上传这本书")}
                    }
                    diff.same->Notice("两边进度一致，无需覆盖。")
                    else->{
                        Notice("选择要保留的位置。只修改这本书的进度和读完标记，其他书、笔记和歌单不变。")
                        Button({choice=false},Modifier.fillMaxWidth()){Text("使用服务器进度")}
                        OutlinedButton({choice=true},Modifier.fillMaxWidth()){Text("用手机进度更新服务器")}
                    }
                }
            }
            if(busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Small(stage,modifier=Modifier.weight(1f))
                    if(!committing)TextButton({task?.cancel()}){Text("停止")}
                }
            }
            if(label.isNotBlank())Notice(label,error)
        }
        if(!busy)Row(verticalAlignment=Alignment.CenterVertically) {
            TextButton(::checkServer){Text("刷新")}
            if(data!=null)Button({perform {
                val history=sync.poll()
                data=history
                val pass=if(saved && history.head.isNotBlank())sync.savedPassword() else password
                preview=sync.compareBook(pass,v.id,history.head)
            }},Modifier.weight(1f),enabled=ready){Text(if(first)"检查上传内容" else "比较两边进度")}
        }
    }
    val diff=preview
    val phone=choice
    if(phone!=null && diff!=null) {
        val adding=diff.remote==null
        AlertDialog(onDismissRequest={choice=null},title={Text(when {
            adding->"上传这本书？"
            phone->"更新服务器进度？"
            else->"更新手机进度？"
        })},text={Text(when {
            adding->"只添加这一本，保留云端其他资料。后续整库同步按你设置的同步范围进行。"
            phone->"若服务器已发生变化，将停止操作。保留手机的 "+diff.local.caption()
            else->"本机当前的 "+diff.local.caption()+" 将改为 "+diff.remote?.caption()
        })},dismissButton={TextButton({choice=null}){Text("取消")}},confirmButton={
            Button({
                choice=null
                perform {
                    val pass=if(saved && diff.head.isNotBlank())sync.savedPassword() else password
                    committing=true
                    val result=sync.choosePosition(pass,diff,phone)
                    if(!phone)diff.remote?.let {onPulled?.invoke(it)}
                    data=result.state
                    label=result.message
                    preview=null
                    password=""
                    twice=""
                }
            }){Text("确认")}
        })
    }
}

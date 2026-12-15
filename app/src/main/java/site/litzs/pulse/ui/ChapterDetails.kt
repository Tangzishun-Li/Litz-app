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


@Composable
internal fun ChapterDetails(r:ReadingSession,item:Chapter,flag:ChapterFlag?,close:()->Unit){
    val v=r.book
    val c=r.context
    val scope=rememberCoroutineScope()
    val mark=r.notes.firstOrNull {it.bookmark && it.point.section==item.index &&
        (v.kind!="EPUB" || it.point.title.isBlank() || it.point.title==item.title)}
    var words by remember(item) {mutableStateOf("")}
    var mode by remember(item) {mutableIntStateOf(0)}
    var plan by remember(item) {mutableStateOf<CacheRange?>(null)}
    var notice by remember(item) {mutableStateOf("")}
    var wifi by remember {mutableStateOf(true)}
    var busy by remember {mutableStateOf(false)}
    var manage by remember {mutableStateOf(false)}
    val rev by ChapterCache.revision.collectAsState()
    val task by produceState<CacheEntry?>(null,rev,v.id) {
        value=withContext(Dispatchers.IO){ChapterCache.list(c).firstOrNull {it.id==v.id}}
    }
    val allowed=flag!=null && v.online && !v.secret && !v.archived
    LaunchedEffect(mode,wifi,item) {
        plan=null;notice=""
        val index=flag?.number?:return@LaunchedEffect
        if(!allowed)return@LaunchedEffect
        try {
            plan=ChapterCache.range(c,v,if(mode>=2)0 else index,if(mode==0)index+1 else null,wifi)
        }catch(e:CancellationException){throw e}
        catch(_:Exception){notice="目录已变化，请关闭后重新打开"}
    }
    LibrarySheet("章节操作",close,item.title){
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom=28.dp),
            verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Strong(item.title,20,lines=4)
            if(flag!=null)Small("第 "+(flag.number+1)+" 章   ·   "+flag.caption(),Tide,lines=3)
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                Button({close();r.jump(Pointer(item.index),item.href)}) {Text(if(flag?.cached==false)"打开并读取" else "打开")}
                if(v.online)TextButton({close();r.swap(item.index)}) {Text("本章换源")}
                if(v.kind!="EPUB" || item.href.isBlank() || r.position.title==item.title || mark!=null)
                    TextButton({
                        val where=if(r.position.section==item.index)r.position else Pointer(item.index,title=item.title)
                        r.save(if(mark!=null)r.notes-mark else r.notes+Jot(where,bookmark=true))
                    }) {Text(if(mark==null)"添加书签" else "移除首个书签")}
                if(!v.comic && flag?.cached!=false && (v.kind!="PDF" || android.os.Build.VERSION.SDK_INT>=35))
                    TextButton({scope.launch {
                        words="正在统计…"
                        words=try {ChapterProjection.characters(c,v,item.index).toString()+" 字（不含空白）"}
                            catch(e:CancellationException){throw e}
                            catch(_:Exception){"本页暂无可统计文字"}
                    }}){Text(if(v.kind=="EPUB")"统计所在文档字数" else "统计字数")}
            }
            if(words.isNotBlank())Small(words)
            if(allowed){
                HorizontalDivider(color=Line)
                Section("重新取回内容","缓存队列"){manage=true}
                task?.let {Small(it.state.label+" · "+it.finished+" / "+it.count+"   "+it.notice,lines=3)}
                ChoiceRow(listOf("仅本章","从此往后","刷新全书","仅已缓存"),mode){mode=it}
                BookSwitch("仅 Wi-Fi 或有线网络",wifi){wifi=it}
                val range=plan
                if(range!=null){
                    val size=range.request.count
                    Small(if(mode==3)"重新下载已缓存的 "+range.cached+" 章"
                        else "第 "+(range.request.start+1)+" 至 "+range.request.end+" 章，共 "+size+" 章，已缓存 "+range.cached+" 章",Tide,lines=2)
                    Small("每章取回成功才替换旧内容，书签和笔记保留。完成后重新打开本书查看。",lines=4)
                    if(task?.pending==true)Small("已有任务正在执行。需要更换范围时，先到队列暂停。",Copper,lines=3)
                    Button({
                        busy=true
                        scope.launch {
                            try {
                                val option=if(mode==3)CacheMode.EXISTING else CacheMode.REFRESH
                                ChapterCache.enqueue(c,listOf(range.request.copy(mode=option)))
                                notice="已加入缓存队列"
                            }catch(e:CancellationException){throw e}
                            catch(_:Exception){notice="未能添加任务，请检查本书状态"}
                            finally {busy=false}
                        }
                    },enabled=!busy && task?.pending!=true && (mode!=3 || range.cached>0)) {
                        Text(if(task?.state in listOf(CacheState.PAUSED,CacheState.FAILED))"替换旧任务并刷新" else "加入刷新队列")
                    }
                }
                if(notice.isNotBlank())Small(notice,Tide,lines=3)
            }
        }
    }
    if(manage)CacheCenter(listOf(v),listOf(v),{manage=false})
}

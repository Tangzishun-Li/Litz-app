package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.data.Volume

/** All switches are explicit. Opening the menu reads the saved directory only. */
@Composable
internal fun SerialSourceDesk(v:Volume,section:Int?,close:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var command by remember {mutableStateOf("")}
    var busy by remember {mutableStateOf(false)}
    var ready by remember {mutableStateOf(false)}
    var info by remember {mutableStateOf("")}
    var error by remember {mutableStateOf(false)}
    var target by remember {mutableStateOf<Serials.Origin?>(null)}
    val revision by Sources.revision.collectAsState()
    LaunchedEffect(revision,v.id,section) {
        ready=false
        try {
            target=withContext(Dispatchers.IO){
                Serials.origin(Serials.exportIndex(c,v),v,section,Sources.list(c))
            }
        } catch(e:CancellationException){throw e}
        catch(_:Exception){target=null}
        ready=true
    }
    val item=target
    val site=item?.site
    fun up(){if(!busy){if(command.isNotEmpty())command="" else close()}}
    fun save(original:ReadingSource,next:ReadingSource) {
        if(busy)return
        busy=true;info="";error=false
        scope.launch {
            try {
                withContext(Dispatchers.IO){ Sources.replace(c,original,next) }
                info=when {
                    !next.enabled->"已停用。缓存仍能阅读，之后可在这里重新启用。"
                    !original.enabled->"已启用，返回后可重试原来的章节。"
                    next.ruleVersion!=original.ruleVersion->"已保存新规则。再次使用时需重新确认网站和脚本权限。"
                    else->"书源已更新"
                }
                command=""
            } catch(e:CancellationException){throw e}
            catch(e:Exception){error=true;info=sourceError(e)}
            finally {busy=false}
        }
    }
    LibrarySheet(if(command=="edit")"编辑当前书源" else "当前书源",::up,
        if(item?.single==true)"本章使用替代来源" else v.title) {
        if(!ready || busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(info.isNotBlank())Notice(info,error)
        if(ready && (item==null || site==null)) {
            Notice("这本书的原始书源已移除或目录已变更。可以从书源管理重新导入，或回到阅读页换源。")
        } else if(site!=null && item!=null) {
            if(command=="edit")SourceEditor(site,save={save(site,it)},parse={})
            else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom=22.dp),
                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Strong(site.name,21)
                Small(site.host+"  ·  "+if(site.enabled)"已启用" else "已停用",Tide)
                if(site.enabled) {
                    Shortcut(Mark.EYE,"站点登录","登录或核对本站会话，完成后返回当前页"){command="login"}
                    if(item.page!=null)Shortcut(Mark.READ,"原站阅读与购买","前往本站页面，费用和操作由你在站内确认",Plum,SoftPlum){command="visit"}
                    else Small("此页没有可在本站安全打开的 HTTPS 地址。不会向其他站点传递登录信息。",lines=3)
                    Shortcut(Mark.SETTINGS,"书源访问权限","核对脚本、访问地址和当前规则版本"){command="access"}
                }
                Shortcut(Mark.EDIT,"编辑当前书源","修改保存后会影响使用该书源的其他图书"){command="edit"}
                Shortcut(Mark.NOTE,"本书日志","查看检索、目录和正文步骤的耗时与错误类型"){command="journal"}
                TextButton({command="toggle"},enabled=!busy){
                    Text(if(site.enabled)"停用此书源" else "启用此书源",color=if(site.enabled)Copper else Tide)
                }
            }
        }
    }
    if(site!=null)when(command){
        "login"->SourceLogin(site){command=""}
        "visit"->item?.page?.let {page->SourceWebsite(site,page){command=""}}
        "access"->RulePermissionDialog(site,"",{command=""}) {command="";info="已保存权限";error=false}
        "journal"->ReadingJournalDesk({command=""},book=v.id)
        "toggle"->AlertDialog(onDismissRequest=::up,title={Text(if(site.enabled)"停用此书源？" else "启用此书源？")},
            text={Text("此项对使用本书源的所有图书生效。已缓存章节、书签和进度都会保留。")},
            confirmButton={TextButton({save(site,site.modified {put("enabled",!site.enabled)})},enabled=!busy){Text("确认")}},
            dismissButton={TextButton(::up,enabled=!busy){Text("取消")}})
        else->Unit
    }
}

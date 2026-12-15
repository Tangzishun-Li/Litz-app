package site.litzs.pulse.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import java.io.File
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun ArchiveEntry(){
    var open by remember {mutableStateOf(false)}
    Shortcut(Mark.CLOUD,"本机资料与备份","加密 ZIP、服务器备份与设置恢复点",Iris,SoftSea){open=true}
    if(open)ArchiveDesk{open=false}
}

@Composable
private fun ArchiveDesk(close:()->Unit){
    val c=LocalContext.current.applicationContext
    val ctx=c.contentResolver
    val scope=rememberCoroutineScope()
    var tab by remember{mutableIntStateOf(0)}
    var music by remember {mutableStateOf(false)}
    if(music)MusicBackup {music=false}
    var password by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var credential by remember { mutableStateOf("") }
    var books by remember { mutableStateOf(true) }
    var links by remember { mutableStateOf(false) }
    var totals by remember { mutableStateOf(false) }
    var hours by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var danger by remember { mutableStateOf(false) }
    var archive by remember { mutableStateOf<OpenArchive?>(null) }
    var point by remember {mutableStateOf<File?>(null)}
    var points by remember{mutableStateOf(UpdatePoints.available(c))}
    var replace by remember{mutableStateOf(false)}
    val opt=ArchiveOptions(books,links,totals,totals && hours)
    val ready=password.length in 10..256 && !busy && (tab==0 || url.isNotBlank()&&credential.isNotBlank())
    val save=ready && password==second
    fun execute(action:suspend (CharArray)->String){
        if(busy)return
        busy=true
        danger=false
        notice=""
        val secret=password.toCharArray()
        scope.launch {
            try{
                notice=action(secret)
                password=""
                second=""
                credential=""
            }catch(e:CancellationException){throw e}
            catch(e:BackupHttp){
                danger=true
                notice=when(e.status){
                    401,403->"服务器拒绝操作，请检查登录信息及文件权限"
                    404->"未找到备份，请确认文件路径"
                    412->"该路径已经有文件，可换一个文件名或选择替换。"
                    else->"服务器返回 "+e.status+"，请检查 WebDAV 文件地址"
                }
                if(e.status==412)replace=true
            }catch(_:Exception){
                danger=true
                notice="操作未完成，请检查备份密码、ZIP 文件、服务器地址及可用空间"
            }finally{
                secret.fill('\u0000')
                points=UpdatePoints.available(c)
                busy=false
            }
        }
    }
    fun upload(allowReplace:Boolean)=execute{p-> ArchiveServer(url,user,credential).upload(c,p,opt,allowReplace) }
    val create=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")){uri:Uri?->
        if(uri!=null && save)execute{p->withContext(Dispatchers.IO){
            checkNotNull(ctx.openOutputStream(uri,"wt")).use{LocalArchive.write(c,it,p,opt)}
        }}
    }
    val choose=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri:Uri?->
        if(uri!=null && ready)execute{p->
            archive=withContext(Dispatchers.IO){checkNotNull(ctx.openInputStream(uri)).use{LocalArchive.inspect(c,it,p)}}
            "已校验备份"
        }
    }
    DisposableEffect(Unit){onDispose{archive?.close()}}
    val date=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
    if(!music)Dialog(onDismissRequest={if(!busy)close()},properties=DialogProperties(usePlatformDefaultWidth=false,
        dismissOnClickOutside=false,securePolicy=SecureFlagPolicy.SecureOn)){
        Column(Modifier.systemBarsPadding().imePadding().padding(13.dp).fillMaxWidth().clip(Corners)
            .background(Panel).padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
            Row(verticalAlignment=Alignment.CenterVertically){
                Strong("本机资料与备份",22,modifier=Modifier.weight(1f))
                if(!busy)Tool(Mark.CLOSE,"关闭备份"){close()}
            }
            if(!busy)Options(listOf("本地 ZIP","服务器","恢复点"),tab){tab=it;notice="";replace=false}
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(notice.isNotBlank())Notice(notice,danger)
            Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
                if(tab==0 && Part.MUSIC.enabled(c))Shortcut(Mark.MUSIC,"音乐备份","单独导出或合并歌单、收藏、修订与歌词",Tide,SoftSea){if(!busy)music=true}
                if(tab==2){
                    PanelBox(color=SoftSea,pad=14){
                        Strong("只在这台手机上",17,Iris)
                        Small("保留最近 4 个设置恢复点，可恢复模块、底栏、阅读偏好、设备显示选项与订阅记录。书籍、节点链接、已绑定的手机和服务器地址不会被恢复点替换。",lines=7)
                    }
                    FilledTonalButton({execute{ UpdatePoints.save(c);"已保存设置恢复点"}},enabled=!busy){Text("创建恢复点")}
                    for(item in points)Shortcut(Mark.CLOCK,date.format(Instant.ofEpochMilli(item.lastModified())),
                        "版本代码 "+item.name.substringAfter("v").substringBefore("-"),Plum,SoftPlum,"恢复"){if(!busy)point=item}
                    Small("恢复点使用当前安装的设备密钥。卸载后会失效，换机前请另存加密 ZIP。",lines=4)
                }else{
                    Small("备份包含模块、底栏、阅读偏好、显示选项、AI 记录、提醒及博客草稿。只在本机使用的配对密钥、登录会话、AI 密钥、服务器连接和系统桌面位置不导出。",lines=7)
                    if(tab==1){
                        Strong("WebDAV 或 Litz 备份服务",16)
                        OutlinedTextField(url,{url=it.trim()},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=!busy,
                            label={Text("HTTPS 文件或文件夹地址")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri))
                        Small("文件夹地址会补上 Litz-backup.zip。填用户名和密码，或只填访问令牌。登录资料用完不保存。",lines=4)
                        OutlinedTextField(user,{user=it},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=!busy,label={Text("用户名（选填）")})
                        PasswordField(credential,"服务器密码或令牌",!busy){credential=it}
                    }
                    Strong("备份密码",16)
                    PasswordField(password,"至少 10 位，丢失后无法找回",!busy){password=it.take(256)}
                    PasswordField(second,"创建备份时再次输入，恢复时留空",!busy){second=it.take(256)}
                    if(second.isNotEmpty()&&password!=second)Small("两次输入的备份密码不一致",Copper)
                    BookSwitch("本地书籍、批注和自选字体",books,"包括本地原件与阅读进度。在线连载缓存和服务器音乐库保留在原处。"){if(!busy)books=it}
                    BookSwitch("时光卡片的每日统计",totals,"单独保存阅读与听歌的每日时长，不附加书名和歌名。"){if(!busy)totals=it}
            if (totals) BookSwitch("包含小时分布",hours,"会保存每天各时段的阅读与听歌时长。默认只备份日总量。"){if(!busy)hours=it}
                    BookSwitch("包含节点、书源和规则订阅",links,"这些地址可能带有私人令牌，请仅在信任的设备上恢复。"){if(!busy)links=it}
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        Button({if(tab==0)create.launch("Litz-"+LocalDate.now()+".zip") else upload(false)},
                            Modifier.weight(1f),enabled=save){Text(if(tab==0)"导出 ZIP" else "加密上传")}
                        FilledTonalButton({if(tab==0)choose.launch(arrayOf("application/zip","application/octet-stream","application/x-zip-compressed"))
                            else execute{p->archive=ArchiveServer(url,user,credential).download(c,p);"已校验备份"}},
                            Modifier.weight(1f),enabled=ready){Text(if(tab==0)"选择备份" else "下载恢复")}
                    }
                    Small("请只恢复你自己创建的文件。应用先校验完整性，确认后合并，保留已有书籍与设备绑定。换机需要重新配对。",lines=6)
                }
            }
        }
    }
    fun dismiss(){archive?.close();archive=null}
    archive?.let{a->
        AlertDialog(onDismissRequest={if(!busy)dismiss()},title={Text("确认合并备份")},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
                Strong("Litz "+a.index.getString("release")+" · "+date.format(Instant.ofEpochMilli(a.index.getLong("at"))),15)
                Small("已校验 "+a.books+" 本书、"+a.drafts+" 份草稿、"+a.accounts+" 项节点订阅和 "+a.sources+" 个书源、"+a.rules+" 条阅读规则及订阅。模块和阅读偏好将以备份为准。",lines=6)
                if(a.books>0)BookSwitch("合并本地书库",books,"跳过本机已有书籍"){books=it}
                if ((a.index.optJSONObject("timeTotals")?.length() ?: 0) > 0) {
                    BookSwitch("合并每日时长",totals,"同一天取较大值，重复恢复不会累加。"){totals=it}
                    if (totals && a.index.has("timeHours")) {
                        BookSwitch("恢复小时分布",hours,"每一天保留统计更完整的那份小时分布。"){hours=it}
                    }
                }
                if(a.accounts+a.sources+a.rules>0)BookSwitch("恢复订阅链接和书源",links,"新增书源订阅默认手动更新，已有订阅不会被覆盖。"){links=it}
                if(busy)LinearProgressIndicator()
            }
        },dismissButton={TextButton({dismiss()},enabled=!busy){Text("取消")}},
            confirmButton={Button({execute{try{LocalArchive.apply(c,a,opt)}finally{dismiss()}}},enabled=!busy){Text("合并")}})
    }
    point?.let{p->
        AlertDialog(onDismissRequest={point=null},title={Text("恢复这份设置？")},text={Text("当前设置会先存为新恢复点。已有订阅记录和本机书籍将保留。")},
            dismissButton={TextButton({point=null}){Text("取消")}},
            confirmButton={Button({point=null;execute{UpdatePoints.recover(c,p);"已恢复设置"}}){Text("确认恢复")}})
    }
    if(replace)AlertDialog(onDismissRequest={replace=false},title={Text("替换服务器上的旧备份？")},
        text={Text("替换会覆盖这个地址上的现有文件。若想保留旧备份，请取消并换一个文件名。")},
        dismissButton={TextButton({replace=false}){Text("取消")}},
        confirmButton={Button({replace=false;upload(true)}){Text("替换")}})
}

@Composable
internal fun PasswordField(value:String,label:String,enabled:Boolean,update:(String)->Unit){
    OutlinedTextField(value,update,singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=enabled,
        label={Text(label)},shape=RoundedCornerShape(14.dp),visualTransformation=PasswordVisualTransformation(),
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false))
}

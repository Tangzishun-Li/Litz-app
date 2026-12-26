package site.litzs.pulse.ui

import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

private val draftScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

@Composable
internal fun BlogDesk(active:Boolean, settings:SettingsState=SettingsState()) {
    val ctx=LocalContext.current.applicationContext
    val preferences=remember { ctx.getSharedPreferences("studio",0) }
    val scope=rememberCoroutineScope()
    var endpoint by remember { mutableStateOf(preferences.getString("site",null) ?: ServiceProfile.previous("blog")) }
    val phoneSite=if(settings.servicesReady && settings.pairing?.url==PhoneIdentity.HUB) BlogStudio.phoneSite() else null
    LaunchedEffect(phoneSite){ if(endpoint.isBlank() && phoneSite!=null) endpoint=phoneSite }
    val session by BlogStudio.session.collectAsStateWithLifecycle()
    var documents by remember { mutableStateOf<Pair<BlogStudio, List<Article>>?>(null) }
    val articles = documents?.takeIf { it.first === session }?.second.orEmpty()
    var topics by remember { mutableStateOf(false) }
    var local by remember { mutableStateOf(emptyList<Article>()) }
    var editing by remember { mutableStateOf<Article?>(null) }
    var busy by remember { mutableStateOf(false) }
    var login by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var renew by remember { mutableIntStateOf(0) }
    fun attempt(block:suspend ()->Unit){
        if(busy)return
        busy=true
        error=""
        scope.launch {
            try {block()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){
                error=(e as? StudioError)?.message ?: "无法连接工作室，请检查 HTTPS 域名和网络"
            } finally {
                if(BlogStudio.active==null)documents=null
                busy=false
            }
        }
    }
    fun reload()=attempt{session?.let { documents = it to it.articles() }}
    LaunchedEffect(active,renew) {if(active)local=Drafts.list(ctx)}
    LaunchedEffect(active) {if(active && session!=null) reload()}
    LazyColumn(Modifier.fillMaxSize(),contentPadding=screenPadding,verticalArrangement=Arrangement.spacedBy(12.dp)){
        item { Heading("博客工作室","Markdown  ·  文章与知识库") {
            Tool(Mark.ADD,"新建草稿",Ink,Navy){editing=Article(site=session?.site.orEmpty())}
        }}
        item {PanelBox(color=Navy){
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
                Badge(Mark.NOTE,Navy,Foam)
                Column(Modifier.weight(1f)){
                    Strong(session?.site?.removePrefix("https://") ?: "本机写作",18,Ink)
                    Small(if(session==null)"离线编辑，登录后可同步到站点" else (if(session?.usingPhone==true)"手机签名" else "工作室已连接")+"  ·  ${articles.size} 篇",Cloud)
                }
                if(session!=null) Tool(Mark.REFRESH,"刷新文章",Foam,Print){reload()}
            }
            Spacer(Modifier.height(16.dp))
            if (session==null && phoneSite!=null) {
                Button(onClick={ attempt {
                    val rows = BlogStudio.connectPhone(ctx)
                    BlogStudio.active?.let { documents = it to rows }
                } },enabled=!busy,modifier=Modifier.fillMaxWidth(),colors=ButtonDefaults.buttonColors(Foam,Navy)) {
                    Text("用已绑定手机连接博客")
                }
                Small(phoneSite.removePrefix("https://")+"  ·  每次操作独立签名，发布前需确认", Cloud,lines=3)
            }
            Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){
                Button({editing=Article(site=session?.site.orEmpty())},colors=ButtonDefaults.buttonColors(Foam,Navy)){Text("写新文章")}
                TextButton({if(session==null){error="";login=true}else attempt {session?.logout()}},enabled=!busy){
                    Text(if(session==null)"登录站点" else "退出登录",color=Ink)
                }
            }
        }}
        if(busy)item {LinearProgressIndicator(Modifier.fillMaxWidth())}
        if(error.isNotEmpty()&&!login)item {Notice(error,true)}
        item {
            Shortcut(Mark.GRID, "选题工作台", "GitHub Repo Insight  ·  收藏、试用和下期名单", Tide, SoftSea) {
                if (!busy) topics = true
            }
        }
        if(local.isNotEmpty()||articles.isNotEmpty())item{
            OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),singleLine=true,shape=RoundedCornerShape(18.dp),
                leadingIcon={Glyph(Mark.SEARCH)},placeholder={Text("搜索标题、链接名或目录")})
        }
        fun matches(it:Article)=listOf(it.title,it.folder,it.slug).any{s->s.contains(query.trim(),true)}
        val drafts=local.filter(::matches)
        if(drafts.isNotEmpty()){
            item{Section("本机副本  ·  ${drafts.size}")}
            items(drafts,key={it.local}){d->
                Shortcut(Mark.EDIT,d.title.ifBlank{"未命名草稿"},d.label+"  ·  "+d.stamp.take(10)+"  ·  ${d.text.length} 字",Copper,SoftOrange){editing=d}
            }
        }
        val docs=articles.filter(::matches)
        if(session!=null) {
            item{Section("站点文档  ·  ${docs.size}")}
            items(docs,key={"remote-"+it.id}){d->
                Shortcut(if(d.kind=="wiki")Mark.LIBRARY else Mark.NOTE,d.title,
                    "${d.label}  ·  ${if(d.published)"已发布" else "草稿"}  ·  第 ${d.version} 版",Iris,SoftSea){
                    attempt {
                        val remote=checkNotNull(session).read(d)
                        editing=local.firstOrNull{it.id==d.id&&it.site==d.site&&it.toDocument().toString()==remote.toDocument().toString()}?:remote
                    }
                }
            }
        } else item { Small("可连接支持 Studio 接口的站点。文章直接发送给你登录的站点。关闭模块后退出会话，本机副本仍会保留。",lines=4) }
    }
    if (active && topics) TopicDesk { topics = false }
    if(login){
        var pwd by remember { mutableStateOf("") }
        var code by remember { mutableStateOf("") }
        LibrarySheet("登录博客",{if(!busy)login=false},"密码与动态码仅用于本次登录"){
            Column(Modifier.verticalScroll(rememberScrollState()).imePadding(),verticalArrangement=Arrangement.spacedBy(12.dp)){
                OutlinedTextField(endpoint,{endpoint=it},Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,label={Text("站点首页 · https://")})
                OutlinedTextField(pwd,{pwd=it},Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,label={Text("工作室密码")},
                    visualTransformation=PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password))
                OutlinedTextField(code,{code=it},Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,label={Text("动态码（若启用）")},
                    visualTransformation=PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword))
                if(error.isNotBlank())Notice(error,true)
                Button({attempt {
                    val studio=BlogStudio.create(endpoint)
                    try{studio.login(pwd,code)}finally{pwd="";code=""}
                    endpoint=studio.site
                    preferences.edit().putString("site",studio.site).apply()
                    login=false
                    documents = studio to studio.articles()
                }},enabled=!busy&&endpoint.isNotBlank()&&pwd.isNotEmpty()){Text(if(busy)"正在连接" else "登录")}
            }
        }
    }
    editing?.let { d-> key(d.local){
        ArticleEditor(d,session,{editing=null;renew++},{reload()})
    }}
}

@Composable
private fun ArticleEditor(initial:Article,studio:BlogStudio?,close:()->Unit,refresh:()->Unit){
    val ctx=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var d by remember{mutableStateOf(initial)}
    var saved by remember{mutableStateOf(initial)}
    var busy by remember{mutableStateOf(false)}
    var notice by remember{mutableStateOf("")}
    var warning by remember{mutableStateOf("")}
    var confirm by remember{mutableStateOf("")}
    var detail by remember{mutableStateOf(false)}
    var history by remember{mutableStateOf<List<Pair<Long,Int>>?>(null)}
    var discarded by remember { mutableStateOf(false) }
    val canSend=studio!=null && (d.site.isBlank()||studio.site==d.site)
    suspend fun store(value:Article){
        Drafts.save(ctx,value)
        saved=value
    }
    fun work(action:suspend ()->Unit){
        if(busy)return
        warning=""
        notice=""
        busy=true
        scope.launch {
            try{action()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){warning=(e as? StudioError)?.message ?: "操作未完成，请检查网络、剩余空间和登录状态"}
            finally {busy=false}
        }
    }
    fun finish(){
        if(!busy)work { if(saved!=d)store(d);close() }
    }
    fun flush(){
        val latest=d
        if(!discarded && latest!=saved)draftScope.launch{runCatching{store(latest)}}
    }
    DisposableEffect(Unit){onDispose{flush()}}
    LifecycleEventEffect(Lifecycle.Event.ON_STOP){flush()}
    LaunchedEffect(d,busy){
        if(!busy && saved!=d){
            delay(680)
            try{store(d)}catch(e:CancellationException){throw e}catch(_:Exception){warning="自动保存失败，请检查手机剩余空间"}
        }
    }
    LibrarySheet(d.title.ifBlank{"新草稿"},::finish,
        "${d.label}  ·  ${d.text.length} 字  ·  "+if(busy)"处理中" else if(saved!=d)"正在保存" else if(d.id.isNotBlank())"站点第 ${d.version} 版" else "本机写作"){
        Column(Modifier.imePadding().fillMaxSize(),verticalArrangement=Arrangement.spacedBy(9.dp)){
            Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically){
                TextButton({detail=!detail}){Text(if(detail)"返回正文" else "文档设置")}
                TextButton({work{store(d);notice="本机副本已保存"}},enabled=!busy){Text("存本机")}
                if(canSend){
                    TextButton({confirm="save"},enabled=!busy && d.title.isNotBlank()){Text("存到站点")}
                    Button({confirm="publish"},enabled=!busy && d.title.isNotBlank()){Text("发布")}
                    if(d.id.isNotEmpty())TextButton({work {history=studio!!.versions(d)}},enabled=!busy){Text("历史版本")}
                }
                TextButton({confirm="drop"},enabled=!busy){Text("移除副本",color=Copper)}
            }
            if(warning.isNotBlank())Notice(warning,true)
            if(notice.isNotBlank())Small(notice,Iris)
            if(!canSend && d.site.isNotBlank())Small("登录原站点 ${d.site} 后可同步")
            if(detail)Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
                if(d.id.isBlank())Options(listOf("文章","知识库"),if(d.kind=="post")0 else 1){i->d=d.copy(kind=if(i==0)"post" else "wiki")}
                OutlinedTextField(d.slug,{d=d.copy(slug=it.trim())},Modifier.fillMaxWidth(),singleLine=true,enabled=!busy&&!d.published,label={Text("链接名")})
                OutlinedTextField(d.folder,{d=d.copy(folder=it)},Modifier.fillMaxWidth(),singleLine=true,enabled=!busy&&!d.published,label={Text("目录")})
                Small(if(d.published)"为保留已有链接，发布后固定目录与链接名。" else "已有标签和其他元数据会随文章保留。")
                if(d.meta!="{}")SelectionContainerCompat(d.meta)
            } else {
                OutlinedTextField(d.title,{d=d.copy(title=it)},Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,label={Text("标题")})
                OutlinedTextField(d.text,{d=d.copy(text=it)},Modifier.fillMaxWidth().weight(1f),enabled=!busy,label={Text("正文 · Markdown")})
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    history?.let{ versions->
        AlertDialog(onDismissRequest={history=null},title={Text("读取为新副本")},text={
            LazyColumn(Modifier.heightIn(max=360.dp)){
                if(versions.isEmpty())item {Small("没有更早的版本")}
                items(versions){v->TextButton({history=null;work{
                    store(d)
                    val old=studio!!.revision(d,v.first).copy(local=java.util.UUID.randomUUID().toString())
                    Drafts.save(ctx,old)
                    Toast.makeText(ctx,"已存为独立副本，站点内容未更改",Toast.LENGTH_LONG).show()
                    close()
                }},Modifier.fillMaxWidth()){Text("第 ${v.second} 版")}}
            }
        },confirmButton={TextButton({history=null}){Text("返回")}})
    }
    if(confirm.isNotBlank()){
        val remove=confirm=="drop"
        val publish=confirm=="publish"
        val label=if(remove)"移除本机副本" else if(publish)"发布到网站" else "存为站点草稿"
        AlertDialog(onDismissRequest={confirm=""},title={Text(label)},text={
            Text(if(remove)"只移除此副本，站点上的文档会保留。" else "《${d.title}》\n${studio?.site}\n"+if(publish)"确认后将公开此版本。" else "站点草稿将更新，访客仍看到上次发布的版本。")
        },dismissButton={ TextButton({confirm=""}){Text("取消")} },confirmButton={
            Button({confirm="";work{
                if(remove){
                    Drafts.discard(ctx,d);discarded=true;close()
                }else{
                    store(d)
                    d=studio!!.submit(d,publish)
                    store(d)
                    notice=if(publish)"已发布第 ${d.version} 版" else "站点草稿已更新"
                    refresh()
                }
            }}){Text(label)}
        })
    }
}

@Composable
private fun SelectionContainerCompat(text:String){
    androidx.compose.foundation.text.selection.SelectionContainer { Small(text,lines=60) }
}

@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package site.litzs.pulse.reader

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.readium.r2.shared.util.Try
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.http.*
import org.readium.r2.shared.util.mediatype.MediaType
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.epub.EpubParser
import site.litzs.pulse.data.*

/**
 * Readium owns EPUB 2/3 package interpretation. The in-process document host receives a
 * data-only, local navigation map. It needs the OPF spine IDs to resolve older CFI ranges.
 * Neither importing a book nor turning a page may cause network requests.
 */
internal object EpubLibrary {
    private const val MAX_INDEX = 8 * 1024 * 1024
    private object Offline : HttpClient {
        override suspend fun stream(request: HttpRequest): HttpTry<HttpStreamResponse> =
            Try.failure(HttpError.MalformedResponse(null))
    }

    private fun cached(c: Context, id: String): AtomicFile {
        require(id.matches(Regex("[0-9a-f]{32}")))
        return AtomicFile(File(c.cacheDir, "epub-map-330-v2-$id.json"))
    }

    /** Must run before either parser. Restrict the XML and HTML inputs and aggregate expansion. */
    private fun inspect(zip: ZipFile) {
        require(zip.size() in 1..59999) { "EPUB 文件数量超出限制" }
        var expanded=0L
        val names=HashSet<String>()
        for(e in zip.entries()){
            if(e.isDirectory)continue
            require(e.name.length<=3000 && names.add(e.name)) { "EPUB 条目重复或过长" }
            require(e.size in 0..(640L shl 20)) { "书内文件过大" }
            expanded+=e.size
            require(expanded <= (3L shl 30)) { "EPUB 解压体积超出限制" }
            if(e.name.substringAfterLast('.').lowercase() in setOf("xml","ncx","opf","xhtml","html","htm","svg")){
                require(e.size <= (8L shl 20)) { "单章内容过大" }
            }
        }
    }

    private fun localHref(raw:String):String {
        val uri=Uri.parse(raw)
        if(!uri.isRelative || uri.authority!=null || uri.query!=null) return ""
        val path=uri.path.orEmpty().removePrefix("/")
        if(path.isEmpty() || '\\' in path || path.split('/').any {it==".."} ) return ""
        return path + (uri.fragment?.let { "#$it" } ?: "")
    }

    private fun links(input:JSONArray?,depth:Int=0):JSONArray {
        val out=JSONArray()
        if(input==null || depth>=24)return out
        for (i in 0 until input.length()) {
            val j=input.optJSONObject(i) ?: continue
            val href=localHref(j.optString("href"))
            val children=links(j.optJSONArray("children"),depth+1)
            if(href.isEmpty() && children.length()==0)continue
            out.put(JSONObject().put("href",href).put("label",j.optString("title").trim().take(260))
                .put("subitems",children).put("type",j.optString("type")))
        }
        return out
    }

    private suspend fun parse(c:Context,file:File):JSONObject? {
        val asset=AssetRetriever(c.contentResolver,Offline).retrieve(file, MediaType.EPUB).getOrNull() ?: return null
        val pub=try {
            PublicationOpener(EpubParser(Offline)).open(asset,allowUserInteraction=false).getOrNull()
        } catch(e:Throwable) { asset.close(); throw e }
        if(pub==null){ asset.close(); return null }
        try {
            val m=pub.manifest.toJSON()
            val reading=links(m.optJSONArray("readingOrder"))
            if(reading.length()==0 || reading.length()!=pub.readingOrder.size)return null
            val poster=pub.resources.firstOrNull { "cover" in it.rels }?.href?.toString().orEmpty()
            return JSONObject().put("source","Readium 3.3.0")
                .put("title",pub.metadata.title?.trim().orEmpty().take(160))
                .put("author",pub.metadata.authors.joinToString("、"){it.name}.take(120))
                .put("readingOrder",reading).put("cover",localHref(poster))
                .put("toc",links(m.optJSONArray("toc")))
                .put("pageList",links(m.optJSONArray("pageList")))
                .put("landmarks",links(m.optJSONArray("landmarks")))
                .put("progression",m.optJSONObject("metadata")?.optString("readingProgression").orEmpty())
                .put("layout",m.optJSONObject("metadata")?.optJSONObject("presentation")?.optString("layout").orEmpty())
        } finally { pub.close() }
    }

    private suspend fun build(c:Context,file:File,id:String):JSONObject? {
        ReaderStore.archive(file).use(::inspect)
        val result=try { parse(c,file) } catch(e:CancellationException){ throw e }
            catch(_:Exception){ null } ?: return null
        try { EpubOutline.supplement(file,result) }
        catch (e:CancellationException) { throw e }
        catch (_: Exception) { /* A supplemental outline is optional. Keep the original navigation. */ }
        val bytes=result.toString().toByteArray()
        if(bytes.size>MAX_INDEX)return null
        runCatching{
            val af=cached(c,id)
            val out=af.startWrite()
            try {out.write(bytes); af.finishWrite(out)}
            catch(e:Exception){af.failWrite(out);throw e}
        }
        return result
    }

    /** Called only on WebView's background interception thread. 4.0 books need no reimport. */
    fun navigation(c: Context,v:Volume): JSONObject? {
        val saved=runCatching {
            val af=cached(c,v.id)
            require(af.baseFile.length() in 1..MAX_INDEX.toLong())
            JSONObject(af.readFully().decodeToString())
        }.getOrNull()
        return saved ?: runBlocking(Dispatchers.IO) { build(c, ReaderStore.file(c,v.id),v.id) }
    }

    suspend fun catalog(c:Context,file:File,id:String,label:String,time:Long):Volume?=withContext(Dispatchers.IO) {
        val nav=build(c,file,id) ?: return@withContext null
        val titles=mutableMapOf<String,String>()
        fun record(a:JSONArray){
            for(i in 0 until a.length()){
                val o=a.getJSONObject(i)
                val href=o.getString("href").substringBefore('#')
                val text=o.getString("label")
                if(text.isNotBlank())titles.putIfAbsent(href,text)
                record(o.getJSONArray("subitems"))
            }
        }
        record(nav.getJSONArray("toc"))
        val order=nav.getJSONArray("readingOrder")
        require(order.length() in 1..7000) { "本书章节超过限制" }
        ReaderStore.archive(file).use { zip->
            val list=ArrayList<Leaf>(order.length())
            for(i in 0 until order.length()){
                val item=order.getJSONObject(i)
                val ref=item.getString("href").substringBefore('#')
                if(zip.getEntry(ref)==null)return@withContext null
                val title=titles[ref] ?: item.getString("label").ifBlank { "第 ${i+1} 节" }
                list.add(Leaf(title.take(100),ref,ReaderStore.picture(ref)))
            }
            val cover=nav.getString("cover").takeIf { ReaderStore.picture(it)&&zip.getEntry(it)!=null }.orEmpty()
            Volume(id,nav.getString("title").ifBlank{label},nav.getString("author"),"EPUB",time,list,cover)
        }
    }
}

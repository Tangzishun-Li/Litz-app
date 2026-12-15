package site.litzs.pulse.reader

import android.content.Context
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.data.Volume

/** Suggestions are local. Matching by work can offer a comparison, never authorize a replacement. */
internal class ShelfWorkIndex(c:Context,books:List<Volume>) {
    val visible=books.filterNot {it.archived || it.secret || it.quiet}
    private val works=mutableMapOf<Pair<String,String>,MutableList<Volume>>()
    private val editions=visible.filter {it.online}.associateBy {it.id}

    init {
        val prefs=ReaderStore.prefs(c)
        for(book in visible) {
            fun index(title:String,author:String) {
                val key=title.searchText() to author.searchAuthor()
                if(key.first.isBlank() || key.second.isBlank())return
                val candidates=works.getOrPut(key){mutableListOf()}
                if(candidates.lastOrNull()?.id!=book.id)candidates.add(book)
            }
            index(book.title,book.author)
            if(book.online) {
                val title=prefs.getString(book.id+"searchName",null).orEmpty().ifBlank {book.title}
                val author=prefs.getString(book.id+"searchAuthor",null).orEmpty().ifBlank {book.author}
                if(title!=book.title || author!=book.author)index(title,author)
            }
        }
    }

    fun sameWork(edition:SearchEdition):List<Volume> =
        if(edition.hit.sub || edition.author.isBlank())emptyList()
        else works[edition.name to edition.author].orEmpty()

    fun original(edition:SearchEdition):Volume? =
        if(edition.hit.file.isNotEmpty() || edition.hit.sub || edition.site.mode!="legado")null
        else editions[Serials.id(edition.site,edition.hit)]

    fun alternatives(edition:SearchEdition):List<Volume> =
        if(edition.hit.file.isNotEmpty() || edition.site.mode!="legado")emptyList()
        else sameWork(edition).filter {it.online && it.comic==edition.site.comic}
}

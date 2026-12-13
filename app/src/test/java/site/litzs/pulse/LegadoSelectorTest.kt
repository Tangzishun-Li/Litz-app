package site.litzs.pulse

import io.legado.app.model.analyzeRule.AnalyzeByJSoup
import io.legado.app.model.analyzeRule.RuleAnalyzer
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.reader.WebRules

class LegadoSelectorTest {
    private val section = Jsoup.parse("<ul>"+(0..5).joinToString("") {
        "<li class='post' data-ref='a@b'>$it</li>"
    }+"</ul>").selectFirst("ul")!!

    private fun apply(rule:String) = AnalyzeByJSoup.ElementsSingle()
        .getElementsSingle(section,rule).map { it.text().toInt() }

    @Test fun signedAndInclusiveSlices() {
        assertEquals(listOf(5,3,1),apply("tag.li[-1:1:2]"))
        assertEquals(listOf(0,1,4,5),apply("class.post[!2:3]"))
        assertEquals(listOf(5,0,3),apply("tag.li.-1:0:3"))
        assertEquals(listOf(1,2,3,4),apply("children!0:-1"))
        assertEquals(listOf(2,0,5),apply("[2,0,-1]"))
        assertEquals(listOf(1,2,3,4,5),apply("li[1:]"))
        assertEquals(listOf(0,1,2,3,4,5),apply("li[data-ref=a@b]"))
        assertTrue(apply("tag.p[0:2]").isEmpty())
    }

    @Test fun respectsInnerSelectorsAndStaticPageTokens() {
        assertEquals(listOf("li[data-ref='a@b']","text"),RuleAnalyzer("li[data-ref='a@b']@text").splitRule("@"))
        assertEquals(listOf("a:contains(a||b)","p"),RuleAnalyzer("a:contains(a||b)||p").splitRule("||"))
        fun url(p:Int)=WebRules.expand("{{baseUrl}}/find?key={{key}}<,&page={{page}}>","x+y",p,"utf-8","https://example.org/")
        assertEquals("https://example.org/find?key=x%2By",url(1))
        assertEquals("https://example.org/find?key=x%2By&page=17",url(17))
    }
}

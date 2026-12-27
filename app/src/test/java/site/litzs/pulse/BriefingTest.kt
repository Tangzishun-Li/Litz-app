package site.litzs.pulse

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.interests.*
import site.litzs.pulse.rss.readerContent

/** Synthetic briefs only. No network or real email content is used by these tests. */
class BriefingTest {
    private val day = LocalDate.of(2026, 12, 19)
    private val html = """
        <html><head><title>合成 GitHub 日报</title></head><body>
        <h2>🔥 最近在升温</h2>
        <p><strong>01　<a href="https://github.com/example/widgets">example/widgets</a> · 让自托管面板更清爽</strong><br>
        <img src="https://images.example.invalid/widgets.png?w=640&utm_source=synthetic"><em>合成面板截图</em><br>
        可复用的图表与布局说明，涉及 Android 与 Kotlin 的合成文字。</p>
        <p><strong>02 <a>example/reader</a> - 轻量本地阅读器</strong><br><em>阅读器图注</em><br>不依赖账号的本地阅读摘要。</p>
        <h2>🔭 值得早发现</h2>
        <p><strong>03. example/music</strong><br><img src="https://images.example.invalid/music.png"><em>播放器插图</em><br>离线音乐库与歌词的合成说明。</p>
        <p><strong>04　一篇普通文章 · 没有仓库链接的合成说明</strong><br><img src="https://images.example.invalid/note.png"><em>普通文章图注</em><br>这里只有文章段落与插图，不提供仓库。</p>
        <h2>🇨🇳 中国大陆实用项目</h2>
        <p><strong>05–acme-labs/photo-kit</strong> · 合成摄影工具<br>用 Kotlin 写的摄影工作台说明。</p>
        </body></html>
    """.trimIndent()

    private fun repoItem(
        repo: String,
        kind: BriefSectionKind,
        order: Int,
        day: LocalDate? = LocalDate.of(2026, 12, 19),
        summary: String = "",
        tagline: String = "",
    ): BriefItem {
        val section = when (kind) {
            BriefSectionKind.RISING -> "最近在升温"
            BriefSectionKind.EARLY -> "值得早发现"
            BriefSectionKind.CHINA -> "中国大陆实用项目"
            BriefSectionKind.OTHER -> "简报"
        }
        return BriefItem(
            key = repoBriefKey(repo), kind = BriefItemKind.REPOSITORY,
            section = section, sectionKind = kind, order = order,
            serial = order, title = repo, repo = repo, tagline = tagline, summary = summary,
            url = "https://github.com/$repo", day = day, issueKey = "day:$day",
        )
    }

    @Test fun parsesLegacyHtmlSectionsRowsImagesCaptionsAndGatewayStrippedLinks() {
        assertTrue(runCatching { BriefParser.parse("   ") }.isFailure)
        val digest = BriefParser.parse(html, day)
        assertEquals("合成 GitHub 日报", digest.title)
        assertEquals("day:2026-12-19", digest.issueKey)
        assertEquals(day, digest.day)
        assertEquals(listOf("🔥 最近在升温", "🔭 值得早发现", "🇨🇳 中国大陆实用项目"),
            digest.sections.map { it.title })
        assertEquals(listOf(BriefSectionKind.RISING, BriefSectionKind.EARLY, BriefSectionKind.CHINA),
            digest.sections.map { it.kind })
        assertEquals(5, digest.items.size)
        val widgets = digest.items[0]
        assertEquals("g:example/widgets", widgets.key)
        assertEquals(BriefItemKind.REPOSITORY, widgets.kind)
        assertEquals(1, widgets.serial)
        assertEquals("example/widgets", widgets.repo)
        assertEquals("https://github.com/example/widgets", widgets.url)
        assertEquals("让自托管面板更清爽", widgets.tagline)
        assertTrue(widgets.summary.contains("Android 与 Kotlin"))
        assertEquals("https://images.example.invalid/widgets.png?w=640", widgets.image)
        assertEquals("合成面板截图", widgets.caption)
        assertEquals(day, widgets.day)
        assertEquals("day:2026-12-19", widgets.issueKey)
        val reader = digest.items[1]
        assertEquals("g:example/reader", reader.key)
        assertEquals(2, reader.serial)
        assertEquals("轻量本地阅读器", reader.tagline)
        assertEquals("阅读器图注", reader.caption)
        val music = digest.items[2]
        assertEquals("g:example/music", music.key)
        assertEquals(BriefSectionKind.EARLY, music.sectionKind)
        assertEquals("播放器插图", music.caption)
        val article = digest.items[3]
        assertEquals(BriefItemKind.ARTICLE, article.kind)
        assertEquals("一篇普通文章", article.title)
        assertEquals("没有仓库链接的合成说明", article.tagline)
        assertEquals("", article.repo)
        assertEquals("", article.url)
        assertEquals("https://images.example.invalid/note.png", article.image)
        assertEquals("普通文章图注", article.caption)
        assertEquals(4, article.serial)
        val photo = digest.items[4]
        assertEquals("g:acme-labs/photo-kit", photo.key)
        assertEquals("acme-labs/photo-kit", photo.repo)
        assertEquals("合成摄影工具", photo.tagline)
        assertEquals(5, photo.serial)
        assertEquals(BriefSectionKind.CHINA, photo.sectionKind)
    }

    @Test fun fullRadarSurvivesFreshRssAndGatewayFiguresWithoutReorderingOrFlattening() {
        val groups = listOf("🔥 最近在升温" to 5, "🔭 值得早发现" to 8, "中国大陆实用项目" to 2, "往年精选" to 2)
        fun image(n: Int) = "https://images.example.invalid/project-$n.png"
        fun gatewayRef(n: Int) = "litz-rss:" + n.toString(16).padStart(64, '0')
        for (gateway in listOf(false, true)) {
            val missing = if (gateway) setOf(3, 13) else emptySet()
            val source = buildString {
                var n = 0
                for ((heading, count) in groups) {
                    append("<h2>$heading</h2>")
                    repeat(count) {
                        n++
                        val repo = "example/demo-$n"
                        val name = if (gateway) repo else """<a href="https://github.com/$repo">$repo</a>"""
                        append("<p><strong>$name · 标题 $n</strong><br>简介 $n：甲 &amp; 乙。<br>")
                        if (n !in missing) {
                            if (gateway) append("""<figure data-media="image" data-url="${gatewayRef(n)}" data-label="备选 $n"></figure>""")
                            else append("""<img src="${image(n)}" alt="备选 $n">""")
                            append("<br><em>图注：$n</em><br>")
                        }
                        append("场景 $n<br>说明 <strong>$n</strong>，含<em>强调</em>。<br>结尾 $n</p>")
                    }
                }
            }
            val cached = if (gateway) source else readerContent(source, "https://news.invalid/issue").html
            val digest = BriefParser.parse(cached, day, "rss:4:issue")
            assertEquals(groups, digest.sections.map { it.title to it.items.size })
            assertEquals(17, digest.items.size)
            digest.items.forEachIndexed { index, item ->
                val n = index + 1
                assertEquals(n, item.order)
                assertNull(item.serial)
                assertEquals("example/demo-$n", item.repo)
                assertEquals("https://github.com/example/demo-$n", item.url)
                assertEquals("标题 $n", item.tagline)
                assertEquals("简介 $n：甲 & 乙。\n场景 $n\n说明 $n，含强调。\n结尾 $n", item.summary)
                assertEquals(if (n in missing) "" else "图注：$n", item.caption)
                assertEquals(if (n in missing) "" else if (gateway) gatewayRef(n) else image(n), item.image)
            }
        }
    }

    @Test fun paragraphAndPlainTextContinuationsKeepEmphasisAndLongEndings() {
        val last = "合成文字".repeat(530) + "。"
        val row = BriefParser.parse("""
            <h2>最近在升温</h2>
            <p><strong>example/one · 合成文章</strong></p>
            <p>独立段落，含<b>重点</b>。</p><p>前半句<em>斜体</em>后半句。</p><p>$last</p>
            <p><strong>example/two</strong><br>下一项。</p>
        """.trimIndent()).items
        assertEquals(2, row.size)
        assertEquals("独立段落，含重点。\n前半句斜体后半句。\n$last", row.first().summary)
        assertEquals("", row.first().caption)
        assertEquals("下一项。", row.last().summary)
        val plain = BriefParser.parse("01. example/one\n第一行。\r\n第二行。\n$last")
        assertEquals("第一行。\n第二行。\n$last", plain.items.single().summary)
    }

    @Test fun directReaderRetainsAtMostThirtyTwoValidatedReferencesPerFeedArticle() {
        val source = buildString {
            append("""<img src="https://images.invalid/pixel.gif" width="1">""")
            for (n in 1..34) {
                if (n == 17) append("""<video src="https://images.invalid/extra.mp4"></video>""")
                append("""<img src="https://images.invalid/$n.jpg">""")
            }
            append("<p>最后一段。</p>")
        }
        val article = readerContent(source, "https://example.invalid/issue")
        assertEquals((1..32).map { "https://images.invalid/$it.jpg" }, article.images)
        assertEquals(32, Regex("<figure ").findAll(article.html).count())
        assertTrue("最后一段。" in article.html)
        assertEquals(16, readerContent(source, "https://example.invalid/issue", fullPage = true).images.size)
    }

    @Test fun additionalInlineReferencesCannotDisplaceTheEndOfACachedIssue() {
        val path = "p".repeat(1560)
        val source = buildString {
            for (n in 1..32) append("""<img src="https://images.invalid/$n/$path.jpg">""")
            append("<p>最后一段。</p>")
        }
        val article = readerContent(source, "https://example.invalid/issue")
        assertFalse(article.truncated)
        assertTrue(article.images.size in 17..31)
        assertEquals(article.images.size, Regex("<figure ").findAll(article.html).count())
        assertTrue(article.html.endsWith("<p>最后一段。</p>"))
        assertTrue(article.html.length <= 48_000)
    }

    @Test fun serialVariantsHreflessAnchorsAndUnknownCategoryNamesStaySupported() {
        val input = """
            <h2>📈 近期升温</h2>
            <p><strong>０６　<a>example/tools</a> · 全角序号</strong><br>合成说明一。</p>
            <p><strong>07 - plain-org/my.repo</strong><br>合成说明二。</p>
            <p><strong>08、https://github.com/example/url-repo</strong> · 纯文本仓库地址<br>合成说明三。</p>
            <h2>✨ 早发现精选</h2>
            <p><strong>⑨ example/circled</strong><br>合成说明四。</p>
            <h2>新分类名称</h2>
            <p><strong>10 <a href="https://github.com/example/plain-article">example/plain-article</a> 无分隔说明</strong></p>
        """.trimIndent()
        val digest = BriefParser.parse(input)
        val items = digest.items
        assertEquals(5, items.size)
        assertEquals(listOf("g:example/tools", "g:plain-org/my.repo", "g:example/url-repo",
            "g:example/circled", "g:example/plain-article"), items.map { it.key })
        assertEquals(listOf(6, 7, 8, 9, 10), items.map { it.serial })
        assertEquals(BriefSectionKind.RISING, items[0].sectionKind)
        assertEquals(BriefSectionKind.EARLY, items[3].sectionKind)
        assertEquals(BriefSectionKind.OTHER, items[4].sectionKind)
        assertEquals("全角序号", items[0].tagline)
        assertEquals("example/tools", items[0].repo)
    }

    @Test fun parsesEmpiricalOldDailyHtmlWithUnquotedHrefAndGatewayStrippedRepoText() {
        val input = """
            <html><head><title>合成旧版 GitHub 日报</title></head><body>
            <h2>🔥 最近在升温</h2>
            <p><strong>01　<a href=https://github.com/example/widgets>example/widgets</a> · 这是一句推荐语</strong><br>
            <img src="https://images.example.invalid/widget.png?w=640&utm_source=synthetic"><em>图注一</em><br>详细描述之一。</p>
            <p><strong>02　<a>example/reader</a> - 网关去掉 href 的阅读器</strong><br>
            <em>图注二</em><br>网关只留下 strong 内明文 owner/repo。</p>
            <p><strong>03. acme-labs/photo-kit · 点号与连字符</strong><br>详细描述三。</p>
            <h2>🔭 值得早发现</h2>
            <p><strong>０４、plain-org/my.repo</strong><br>全角序号、点号与带点仓库名。</p>
            <p><strong>05－example/dash-repo</strong><br>序号与仓库之间使用全角连字符。</p>
            <p><strong>06. <a href="https://evil.invalid/post">一篇普通文章</a> · 普通文章回退</strong><br>
            <em>普通图注</em><br>普通文章段落保留回退。</p>
            <h2>🇨🇳 中国大陆实用项目</h2>
            <p><strong>07  example/china-tools · 合成中文工具</strong><br>国内项目说明。</p>
            </body></html>
        """.trimIndent()
        val digest = BriefParser.parse(input, day)
        assertEquals(listOf("🔥 最近在升温", "🔭 值得早发现", "🇨🇳 中国大陆实用项目"),
            digest.sections.map { it.title })
        assertEquals(listOf(BriefSectionKind.RISING, BriefSectionKind.EARLY, BriefSectionKind.CHINA),
            digest.sections.map { it.kind })
        val items = digest.items
        assertEquals(7, items.size)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7), items.map { it.serial })
        val widgets = items[0]
        assertEquals(BriefItemKind.REPOSITORY, widgets.kind)
        assertEquals("g:example/widgets", widgets.key)
        assertEquals("example/widgets", widgets.repo)
        assertEquals("https://github.com/example/widgets", widgets.url)
        assertEquals("这是一句推荐语", widgets.tagline)
        assertEquals("https://images.example.invalid/widget.png?w=640", widgets.image)
        assertEquals("图注一", widgets.caption)
        assertTrue(widgets.summary.contains("详细描述之一"))
        val stripped = items[1]
        assertEquals(BriefItemKind.REPOSITORY, stripped.kind)
        assertEquals("example/reader", stripped.repo)
        assertEquals("https://github.com/example/reader", stripped.url)
        assertEquals("网关去掉 href 的阅读器", stripped.tagline)
        assertTrue(stripped.summary.contains("网关只留下 strong 内明文 owner/repo"))
        assertEquals("图注二", stripped.caption)
        val dotted = items[2]
        assertEquals("acme-labs/photo-kit", dotted.repo)
        assertEquals("https://github.com/acme-labs/photo-kit", dotted.url)
        assertEquals("点号与连字符", dotted.tagline)
        val fullwidth = items[3]
        assertEquals(4, fullwidth.serial)
        assertEquals("plain-org/my.repo", fullwidth.repo)
        assertEquals("https://github.com/plain-org/my.repo", fullwidth.url)
        val dash = items[4]
        assertEquals(5, dash.serial)
        assertEquals("example/dash-repo", dash.repo)
        assertEquals("https://github.com/example/dash-repo", dash.url)
        val article = items[5]
        assertEquals(BriefItemKind.ARTICLE, article.kind)
        assertEquals("一篇普通文章", article.title)
        assertEquals("普通文章回退", article.tagline)
        assertEquals("", article.url)
        assertEquals("", article.repo)
        assertEquals("普通图注", article.caption)
        assertTrue(article.summary.contains("普通文章段落保留回退"))
        val china = items[6]
        assertEquals(BriefItemKind.REPOSITORY, china.kind)
        assertEquals("example/china-tools", china.repo)
        assertEquals("https://github.com/example/china-tools", china.url)
        assertEquals("合成中文工具", china.tagline)
        assertEquals(BriefSectionKind.CHINA, china.sectionKind)
    }

    @Test fun changedCategoryNamesRemainClassifiableWithoutFixedWording() {
        val input = """
            <h2>📈 本周热点</h2>
            <p><strong>01 example/hot-tool</strong><br>合成说明一。</p>
            <h2>💡 独立开发精选</h2>
            <p><strong>02 example/early-tool</strong><br>合成说明二。</p>
            <h2>🇨🇳 中文开源项目</h2>
            <p><strong>03 example/china-tool</strong><br>合成说明三。</p>
            <h2>🗂 新分类名称</h2>
            <p><strong>04 example/other-tool</strong><br>合成说明四。</p>
            <h2>Worth Discovering</h2>
            <p><strong>05 example/worth-tool</strong><br>合成说明五。</p>
            <h2>Trending Now</h2>
            <p><strong>06 example/trending-tool</strong><br>合成说明六。</p>
            <h2>Made in China</h2>
            <p><strong>07 example/made-tool</strong><br>合成说明七。</p>
        """.trimIndent()
        val digest = BriefParser.parse(input)
        assertEquals(listOf(
            BriefSectionKind.RISING, BriefSectionKind.EARLY, BriefSectionKind.CHINA,
            BriefSectionKind.OTHER, BriefSectionKind.EARLY, BriefSectionKind.RISING,
            BriefSectionKind.CHINA,
        ), digest.items.map { it.sectionKind })
        assertEquals(listOf("g:example/hot-tool", "g:example/early-tool", "g:example/china-tool",
            "g:example/other-tool", "g:example/worth-tool", "g:example/trending-tool",
            "g:example/made-tool"), digest.items.map { it.key })
    }

    @Test fun gatewayFiguresAndImageQueriesUseReaderCanonicalCacheTargets() {
        val ref = "litz-rss:" + "ab".repeat(32)
        val input = """
            <h2>值得早发现</h2>
            <p><strong>01 example/query · 查询参数</strong><br><img src="https://images.example.invalid/photo.png?w=640&utm_source=fixture"><em>查询图注</em><br>合成说明一。</p>
            <p><strong>02 example/gateway · 网关图片</strong><br><figure data-media="image" data-url="./$ref" data-label="网关图注"></figure><br>合成说明二。</p>
            <p><strong>03 example/token · 令牌图片</strong><br><img src="https://images.example.invalid/secret.png?token=synthetic"><em>令牌图注</em><br>合成说明三。</p>
            <p><strong>04 example/forged · 伪造标识</strong><br><img src="litz-rss:not-valid"><em>伪造图注</em><br>合成说明四。</p>
        """.trimIndent()
        val items = BriefParser.parse(input).items
        assertEquals("https://images.example.invalid/photo.png?w=640", items[0].image)
        assertEquals("查询图注", items[0].caption)
        assertEquals(ref, items[1].image)
        assertEquals("网关图注", items[1].caption)
        assertTrue(items[1].summary.contains("合成说明二"))
        assertEquals("", items[2].image)
        assertEquals("令牌图注", items[2].caption)
        assertEquals("", items[3].image)
    }

    @Test fun readerContentFiguresKeepCanonicalQueriesAndLabels() {
        val article = readerContent(
            """<article><p>合成正文段落。</p><img src="https://images.invalid/photo.png?w=640&utm_source=fixture" alt="合成图注"></article>""",
            "https://news.invalid/post",
        )
        val input = """
            <html><body>
            <h2>值得早发现</h2>
            <p><strong>01 example/reader · 合成图文</strong><br>${article.html}</p>
            </body></html>
        """.trimIndent()
        val item = BriefParser.parse(input).items.single()
        assertEquals("example/reader", item.repo)
        assertEquals("https://images.invalid/photo.png?w=640", item.image)
        assertEquals("合成图注", item.caption)
    }

    @Test fun onlyCanonicalValidatedGithubProjectPathsBecomeOriginalEntries() {
        val input = """
            <h2>值得早发现</h2>
            <p><strong>01 <a href="https://www.github.com/demo/one.git">one</a> · 规范路径</strong></p>
            <p><strong>02 <a href="https://github.com/demo/two/">two</a> · 尾斜杠</strong></p>
            <p><strong>03 <a href="https://github.com//demo/three">three</a> · 双斜杠</strong></p>
            <p><strong>04 <a href="https://github.com/demo//four">four</a> · 中间双斜杠</strong></p>
            <p><strong>05 <a href="https://github.com/demo/five#frag">five</a> · 片段</strong></p>
            <p><strong>06 <a href="https://github.com/demo/six?x=1">six</a> · 查询</strong></p>
            <p><strong>07 <a href="https://github.com:443/demo/seven">seven</a> · 端口</strong></p>
            <p><strong>08 <a href="https://user@github.com/demo/eight">eight</a> · 凭据</strong></p>
            <p><strong>09 <a href="https://github.com.evil.invalid/demo/nine">nine</a> · 假域名</strong></p>
            <p><strong>10 <a href="https://evil.invalid/demo/ten">ten</a> · 外部链接</strong></p>
            <p><strong>11 <a href="https://github.com/demo/eleven/extra">eleven</a> · 额外路径</strong></p>
            <p><strong>12 <a href="https://github.com/demo/twelve">twelve</a> · 有效仓库</strong></p>
        """.trimIndent()
        val items = BriefParser.parse(input).items
        assertEquals(12, items.size)
        assertEquals("https://github.com/demo/one", items[0].url)
        assertEquals("https://github.com/demo/two", items[1].url)
        assertEquals("https://github.com/demo/twelve", items[11].url)
        assertEquals(listOf(BriefItemKind.REPOSITORY, BriefItemKind.REPOSITORY,
            BriefItemKind.REPOSITORY), listOf(items[0].kind, items[1].kind, items[11].kind))
        for (index in 2..10) {
            assertEquals("item $index must stay an article", BriefItemKind.ARTICLE, items[index].kind)
            assertEquals("", items[index].url)
            assertEquals("", items[index].repo)
        }
    }

    @Test fun untrustedHostsCredentialsPortsAndQueriesNeverBecomeRepositoryLinks() {
        val input = """
            <h2>值得早发现</h2>
            <p><strong>01 <a href="https://github.com.evil.invalid/demo/repo">示例</a> · 假的托管域名</strong><br>合成段落</p>
            <p><strong>02 https://evil.invalid/demo/repo</strong><br>合成段落</p>
            <p><strong>03 <a href="https://user@github.com/demo/repo">示例三</a> · 带凭据</strong><br>
            <img src="http://images.example.invalid/tracker.png"></p>
            <p><strong>04 <a href="https://github.com/demo/repo?token=synthetic">示例四</a> · 带查询参数</strong><br>
            <img src="https://user@images.example.invalid/pixel.png"></p>
            <p><strong>05 <a href="https://github.com/demo/repo/extra/path">示例五</a> · 非项目路径</strong></p>
        """.trimIndent()
        val digest = BriefParser.parse(input)
        assertEquals(5, digest.items.size)
        assertTrue(digest.items.all { it.kind == BriefItemKind.ARTICLE && it.url.isEmpty() })
        assertTrue(digest.items.all { it.repo.isEmpty() })
        assertTrue(digest.items.all { it.image.isEmpty() })
    }

    @Test fun malformedRawUrlsNeverFallBackToEmbeddedOwnerRepoPairs() {
        val input = """
            <h2>值得早发现</h2>
            <p><strong>01 https://github.com/example/bad-query?token=synthetic</strong><br>非法查询参数</p>
            <p><strong>02 https://github.com/example/bad-fragment#readme</strong><br>非法片段</p>
            <p><strong>03 https://github.com/example/extra/segments</strong><br>多余路径</p>
            <p><strong>04 https://evil.invalid/github.com/example/nested</strong><br>外部地址夹带路径</p>
            <p><strong>05 对比 https://github.com/example/bad?x=1 与 example/good</strong><br>仅后一个裸仓库有效</p>
            <p><strong>06 https://github.com/example/valid.git</strong><br>规范仓库</p>
            <p><strong>07 user@github.com/example/credential</strong><br>凭据式引用</p>
            <p><strong>08 github.com/example/query?token=synthetic</strong><br>裸地址查询参数</p>
            <p><strong>09 github.com/example/extra/path</strong><br>裸地址额外路径</p>
            <p><strong>10 evil.invalid/github.com/example/nested</strong><br>裸地址外部前缀</p>
            <p><strong>11 example/repo?token=synthetic</strong><br>裸仓库查询参数</p>
            <p><strong>12 github.com/example/plain</strong><br>规范裸地址</p>
        """.trimIndent()
        val items = BriefParser.parse(input).items
        assertEquals(12, items.size)
        for (index in listOf(0, 1, 2, 3, 6, 7, 8, 9, 10)) {
            assertEquals("item $index must stay an article", BriefItemKind.ARTICLE, items[index].kind)
            assertEquals("", items[index].repo)
            assertEquals("", items[index].url)
        }
        assertEquals("g:example/good", items[4].key)
        assertEquals("example/good", items[4].repo)
        assertEquals("https://github.com/example/good", items[4].url)
        assertEquals("g:example/valid", items[5].key)
        assertEquals("https://github.com/example/valid", items[5].url)
        assertEquals("g:example/plain", items[11].key)
        assertEquals("https://github.com/example/plain", items[11].url)
    }

    @Test fun plainTextHistoryAndOrdinaryArticleFallbackAreRecognizedWithoutFetching() {
        val plain = """
            🔥 最近在升温
            01  example/alpha · 合成推荐语一
            详细描述提到 Kotlin。
            ![合成插图](https://images.example.invalid/alpha.png?w=640&utm_source=synthetic)

            02、example/beta - 合成推荐语二
            第二段说明。

            🔭 值得早发现
            03. 一篇普通文章 - 没有仓库链接
            普通文章正文。
        """.trimIndent()
        val parsed = BriefParser.parse(plain, day)
        assertEquals(2, parsed.sections.size)
        assertEquals(3, parsed.items.size)
        assertEquals(listOf(1, 2, 3), parsed.items.map { it.serial })
        assertEquals(listOf("g:example/alpha", "g:example/beta"), parsed.items.take(2).map { it.key })
        assertEquals("合成推荐语一", parsed.items[0].tagline)
        assertEquals("https://images.example.invalid/alpha.png?w=640", parsed.items[0].image)
        assertEquals("合成插图", parsed.items[0].caption)
        assertTrue(parsed.items[0].summary.contains("Kotlin"))
        assertEquals("合成推荐语二", parsed.items[1].tagline)
        assertEquals(BriefItemKind.ARTICLE, parsed.items[2].kind)
        assertEquals("一篇普通文章", parsed.items[2].title)
        assertEquals("", parsed.items[2].url)
        assertTrue(parsed.items.all { it.day == day && it.issueKey == "day:2026-12-19" })

        val article = BriefParser.parse(
            "2026 年普通观察\n没有编号也没有分类的正文，含一段不可信地址 https://example.invalid/topic 与 https://evil.invalid/demo/repo。",
        )
        assertEquals(1, article.sections.size)
        assertEquals(BriefSectionKind.OTHER, article.sections.single().kind)
        val only = article.items.single()
        assertEquals(BriefItemKind.ARTICLE, only.kind)
        assertEquals("2026 年普通观察", only.title)
        assertTrue(only.summary.contains("正文"))
        assertTrue(only.url.isEmpty() && only.repo.isEmpty())
    }

    @Test fun quotasDefaultToThreeFourThreeAndAdjustWithBoundedFeedback() {
        assertEquals(BriefQuotas(3, 4, 3), briefQuotas(emptyList()))
        val fresh = repoItem("example/fresh-one", BriefSectionKind.EARLY, 1)
        val hot = repoItem("example/hot-one", BriefSectionKind.RISING, 2)
        val savedFresh = BriefState().save(fresh, BriefBucket.FRESH, 10)
        assertEquals(BriefQuotas(4, 3, 3), briefQuotas(savedFresh.feedback))
        val ignoredFresh = BriefState().ignore(fresh, BriefBucket.FRESH, 10)
        assertEquals(BriefQuotas(2, 5, 3), briefQuotas(ignoredFresh.feedback))
        assertEquals(BriefQuotas(3, 4, 3), briefQuotas(ignoredFresh.undoLast().feedback))
        val ignoredHot = BriefState().ignore(hot, BriefBucket.HOT, 10)
        assertEquals(BriefQuotas(3, 5, 2), briefQuotas(ignoredHot.feedback))
        var many = BriefState()
        repeat(8) { index ->
            val item = repoItem("example/fresh-$index", BriefSectionKind.EARLY, index + 1)
            many = many.ignore(item, BriefBucket.FRESH, index.toLong())
        }
        val deep = briefQuotas(many.feedback)
        assertEquals(10, deep.total)
        assertTrue("cold start still keeps exploration seats", deep.fresh >= 2)
    }

    @Test fun coldStartPlanKeepsTenUniquePicksWithExplorationAndTransparentFill() {
        val items = (1..4).map { repoItem("example/hot-$it", BriefSectionKind.RISING, it, summary="Garden guide $it") } +
            (1..4).map { repoItem("example/early-$it", BriefSectionKind.EARLY, 10 + it, summary="Garden guide $it") } +
            (1..3).map { repoItem("example/china-$it", BriefSectionKind.CHINA, 20 + it, summary="Garden guide $it") }
        val plan = planBrief(items)
        assertEquals(BriefQuotas(3, 4, 3), plan.quotas)
        assertEquals(10, plan.picks.size)
        assertEquals(10, plan.picks.map { it.item.key }.toSet().size)
        assertEquals(3, plan.count(BriefBucket.HOT))
        assertEquals(4, plan.count(BriefBucket.PREFERENCE))
        assertEquals(3, plan.count(BriefBucket.FRESH))
        assertEquals(11, plan.candidateCount)
        assertTrue(plan.coldStart)
        assertTrue(plan.picks.all { it.reason.isNotBlank() })
        assertTrue(plan.picks.filter { it.bucket == BriefBucket.HOT }.all { !it.fill && "升温" in it.reason })
        assertTrue(plan.picks.filter { it.bucket == BriefBucket.FRESH }.all { !it.fill && "本期新内容" in it.reason })
        assertTrue(plan.picks.filter { it.bucket == BriefBucket.PREFERENCE }
            .all { it.fill && "暂无足够的收藏偏好" in it.reason })
    }

    @Test fun longTermPreferenceAndExplicitFeedbackExplainAndShapeRecommendations() {
        val existing = listOf(
            Keepsake(
                "g:existing/kotlin-reader", Origin.GITHUB, "existing/kotlin-reader",
                "https://github.com/existing/kotlin-reader", 1,
                language = "Kotlin", caption = "Android reader widgets",
                topics = setOf("android"), note = "private-note-term", localTitle = "私密标题词",
            ),
        )
        val matched = repoItem("example/kit-reader", BriefSectionKind.EARLY, 1, summary = "Android Kotlin reader widgets")
        val unmatched = repoItem("example/garden-photo", BriefSectionKind.EARLY, 2, summary = "Photography field guide")
        val hot = repoItem("example/hot-tool", BriefSectionKind.RISING, 3, summary = "Kotlin trending tool")
        val plan = planBrief(listOf(matched, unmatched, hot), existing = existing)
        assertFalse(plan.coldStart)
        val chosen = plan.picks.single { it.item.key == matched.key }
        assertEquals(BriefBucket.PREFERENCE, chosen.bucket)
        assertFalse(chosen.fill)
        assertTrue(chosen.reason.startsWith("和你收藏的主题相近："))
        assertTrue(chosen.matched.isNotEmpty())
        assertTrue(chosen.reason.contains("kotlin") || chosen.reason.contains("android") ||
            chosen.reason.contains("reader") || chosen.reason.contains("widgets"))
        assertTrue(plan.picks.none { it.reason.contains("private-note-term") || it.reason.contains("私密标题词") })

        val seed = repoItem("example/seed", BriefSectionKind.EARLY, 1, summary = "Rust synthesizer audio engine")
        val state = BriefState().save(seed, BriefBucket.FRESH, 10)
        val similar = repoItem("example/new-synth", BriefSectionKind.EARLY, 2, summary = "Audio synthesizer engine in Rust")
        val distracted = repoItem("example/field-guide", BriefSectionKind.CHINA, 3, summary = "Photography field guide")
        val learned = planBrief(listOf(seed, similar, distracted), state = state)
        assertFalse(learned.coldStart)
        assertTrue(learned.picks.none { it.item.key == seed.key })
        val learnedPick = learned.picks.single { it.item.key == similar.key }
        assertEquals(BriefBucket.PREFERENCE, learnedPick.bucket)
        assertFalse(learnedPick.fill)
        assertTrue(learnedPick.matched.any { it in setOf("rust", "synthesizer", "audio", "engine") })
    }

    @Test fun dedupSavedIgnoredAndAlreadyCollectedRepositoriesStayExcludedUntilUndo() {
        val older = repoItem("example/widgets", BriefSectionKind.EARLY, 1, day.minusDays(1), "Older version")
        val newer = repoItem("example/widgets", BriefSectionKind.RISING, 2, day, "Newer detailed widgets")
        val duplicate = repoItem("example/widgets", BriefSectionKind.EARLY, 3, day, "")
        val saved = repoItem("example/saved-item", BriefSectionKind.RISING, 4)
        val ignored = repoItem("example/ignored-item", BriefSectionKind.RISING, 5)
        val collected = repoItem("example/collected", BriefSectionKind.EARLY, 6)
        val existing = listOf(
            Keepsake("g:example/collected", Origin.GITHUB, "example/collected",
                "https://github.com/example/collected", 1),
        )
        val state = BriefState().save(saved, BriefBucket.HOT, 1).ignore(ignored, BriefBucket.HOT, 2)
        val all = listOf(older, newer, duplicate, saved, ignored, collected)
        val plan = planBrief(all, existing = existing, state = state)
        assertEquals(1, plan.candidateCount)
        val pick = plan.picks.single()
        assertEquals("g:example/widgets", pick.item.key)
        assertEquals("Newer detailed widgets", pick.item.summary)
        assertEquals(day, pick.item.day)
        val undone = state.undoLast()
        val afterUndo = planBrief(all, existing = existing, state = undone)
        assertEquals(2, afterUndo.candidateCount)
        assertTrue(afterUndo.picks.any { it.item.key == ignored.key })
        assertTrue(afterUndo.picks.none { it.item.key == saved.key })
        val shortage = planBrief((1..12).map { repoItem("example/early-$it", BriefSectionKind.EARLY, it) })
        assertEquals(10, shortage.picks.size)
        assertEquals(3, shortage.count(BriefBucket.FRESH))
        assertEquals(4, shortage.count(BriefBucket.PREFERENCE))
        assertEquals(3, shortage.count(BriefBucket.HOT))
        assertTrue(shortage.picks.filter { it.bucket == BriefBucket.HOT }.all { it.fill && "发布时间" in it.reason })
    }

    @Test fun saveIgnoreUndoTransitionsRestorePriorDispositionAndFeedback() {
        val item = repoItem("example/state-item", BriefSectionKind.RISING, 1)
        val key = item.key
        val empty = BriefState()
        val saved = empty.save(item, BriefBucket.HOT, 100)
        assertEquals(BriefDisposition.SAVED, saved.disposition(key))
        assertEquals(listOf(1), saved.feedback.map { it.delta })
        assertEquals(saved, saved.save(item, BriefBucket.HOT, 101))
        val ignored = saved.ignore(item, BriefBucket.HOT, 200)
        assertEquals(BriefDisposition.IGNORED, ignored.disposition(key))
        assertEquals(-1, ignored.feedback.single().delta)
        assertEquals(2L, ignored.seq)
        val backToSaved = ignored.undoLast()
        assertEquals(BriefDisposition.SAVED, backToSaved.disposition(key))
        assertEquals(saved.feedback, backToSaved.feedback)
        assertEquals(saved.history, backToSaved.history)
        val backToEmpty = backToSaved.undoLast()
        assertEquals(BriefDisposition.NONE, backToEmpty.disposition(key))
        assertTrue(backToEmpty.saved.isEmpty() && backToEmpty.ignored.isEmpty())
        assertTrue(backToEmpty.history.isEmpty())
        assertTrue(backToEmpty.feedback.isEmpty())
        assertEquals(empty.save(item, BriefBucket.HOT, 100).saved, saved.saved)
    }
}

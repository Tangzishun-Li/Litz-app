package site.litzs.pulse.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import java.io.File
import site.litzs.pulse.reader.ReadingSession
import site.litzs.pulse.reader.ReadingStyle
import site.litzs.pulse.ui.theme.WenKai

@Composable
internal fun ReadingTabs(labels:List<String>,index:Int,select:(Int)->Unit) {
    val scroll=rememberLazyListState()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical=5.dp)
        .clip(RoundedCornerShape(15.dp)).background(Paper)) {
        val width=maxOf(maxWidth/labels.size,with(LocalDensity.current){30.sp.toDp()+14.dp})
        LaunchedEffect(index,width) {
            val layout=scroll.layoutInfo
            val item=layout.visibleItemsInfo.firstOrNull {it.index==index}
            if(item==null || item.offset<0 || item.offset+item.size>layout.viewportEndOffset)
                scroll.scrollToItem(index)
        }
        LazyRow(state=scroll) {
            itemsIndexed(labels,key={_,label->label}) {i,label->
                Box(Modifier.width(width).heightIn(min=46.dp).padding(3.dp)
                    .clip(RoundedCornerShape(12.dp)).background(if(index==i)Navy else Paper)
                    .semantics {selected=i==index}.clickable(role=Role.Tab){select(i)},
                    contentAlignment=Alignment.Center) {
                    Strong(label,15,if(i==index)Panel else Quiet)
                }
            }
        }
    }
}

/** A short specimen. The whole-page preview uses the active book and its real renderer. */
@Composable
internal fun PageSample(s:ReadingStyle,tab:String,c:Context,fontChange:String) {
    val paper=s.stock
    val family=when(s.family) {
        0,1->WenKai
        3->FontFamily.Serif
        5->remember(c,fontChange) {
            runCatching {FontFamily(android.graphics.Typeface.createFromFile(File(c.filesDir,"reader-font")))}
                .getOrDefault(FontFamily.Default)
        }
        else->FontFamily.SansSerif
    }
    val page=tab=="页面"
    val spaces=tab=="间距"
    val radius=RoundedCornerShape(18.dp)
    Column(Modifier.fillMaxWidth().clip(radius).background(paper.background).border(1.dp,Line,radius)) {
        if(page && s.heading!=0)PageFolio(s,false,paper.foreground,
            s.headingText("江行记","第二章　夜渡"),"",0,"")
        Column(Modifier.absolutePadding(left=s.side.dp,right=s.rightInset.dp,
            top=if(page)s.margin.dp else 12.dp,bottom=if(page)s.bottomInset.dp else 12.dp)) {
            if(spaces) {
                Text("夜渡",color=paper.foreground,fontFamily=family,fontWeight=FontWeight.Bold,
                    fontSize=(s.size*s.titleScale/100f).sp,maxLines=1)
                Spacer(Modifier.height((s.size*s.titleGap/100f).dp))
            }
            val type=TextStyle(fontFamily=family,fontSize=s.size.sp,color=paper.foreground,
                fontWeight=if(s.bold)FontWeight.Bold else if(s.family==1)FontWeight.Medium else FontWeight.Normal,
                lineHeight=(s.size*s.line/100f).sp,letterSpacing=(s.spacing/25f).em,
                textIndent=TextIndent(firstLine=s.indent.em))
            Text("清风徐来，水波不兴。",style=type,maxLines=if(page)2 else 1,overflow=TextOverflow.Ellipsis)
            if(!page) {
                Spacer(Modifier.height((s.size*s.gap/100f).dp))
                Text("白露横江，水光接天。",style=type,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
        }
        if(page && s.showFooter)PageFolio(s,true,paper.foreground,"","本节  3 / 8",42,"20:36")
    }
}

@Composable
internal fun PageInsets(r:ReadingSession) {
    val s=r.style
    val fixed=r.book.fixed
    Section(if(fixed)"页脚设置" else "正文边距","试调默认页面") {r.preview(s.resetPage())}
    if(!fixed) {
        val linked=s.right<0 && s.bottom<0
        BookSwitch("对称边距",linked,if(linked)"关闭后可分别调整四边" else "开启后右边跟随左边，下边跟随上边") {
            r.set(s.copy(right=if(it)-1 else s.rightInset,bottom=if(it)-1 else s.bottomInset))
        }
        StepSetting(if(linked)"左右" else "左边距",s.side,4..60," dp"){r.set(s.copy(side=it))}
        if(!linked)StepSetting("右边距",s.rightInset,4..60," dp"){r.set(s.copy(right=it))}
        StepSetting(if(linked)"上下" else "上边距",s.margin,0..48," dp"){r.set(s.copy(margin=it))}
        if(!linked)StepSetting("下边距",s.bottomInset,0..48," dp"){r.set(s.copy(bottom=it))}
        Section("页眉")
        ChoiceRow(listOf("隐藏","章节","书名","书名与章节"),s.heading){r.set(s.copy(heading=it))}
        if(s.heading==0 && r.pace.comments)
            Small("隐藏页眉时可以在阅读工具里查看段评。",lines=2)
    }
    BookSwitch("显示页脚",s.footer) {r.set(s.copy(footer=it))}
    if(s.footer) {
        val flags=listOf(s.showTime,s.showPage,s.showProgress)
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(7.dp)) {
            listOf("时间","页码","进度").forEachIndexed {i,label->
                FilterChip(selected=flags[i],enabled=!flags[i] || flags.count {it}>1,onClick={
                    r.set(when(i) {
                        0->s.copy(showTime=!s.showTime)
                        1->s.copy(showPage=!s.showPage)
                        else->s.copy(showProgress=!s.showProgress)
                    })
                },label={Text(label)})
            }
        }
    }
    if(s.showFooter || (!fixed && s.heading!=0)) {
        StepSetting(if(fixed)"页脚字号" else "眉脚字号",s.folioSize,10..16," sp"){r.set(s.copy(folioSize=it))}
        BookSwitch("细分隔线",s.rules){r.set(s.copy(rules=it))}
    }
}

package site.litzs.pulse.widget

import androidx.compose.ui.graphics.Color
import kotlin.math.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

/** High-contrast flat data bars stay aligned at small launcher cell sizes. */
private fun Board.groupTraffic(g:Glimpse){
    val bg=Color(0xff102f32)
    val dark=Color(0xff244347)
    val sand=Color(0xfff6eddc)
    val light=Color(0xffbad0ca)
    val mint=Color(0xff8ed9b5)
    val now=System.currentTimeMillis()/1000
    base(bg)
    val count=g.traffic.size
    val header=if(h<95)19f else 29f
    val maxRows=WidgetCards.trafficGroupMaxRows(h,header,textScale)
    val cols=WidgetCards.trafficGroupColumns(w,count,maxRows,h,textScale)
    val shown=minOf(count,maxRows*cols,if(textScale>1.25f)4 else 6)
    val title=if(w<170)"套餐" else "套餐余量"
    val reserve=if(notice?.visible==true)74f else 48f
    val editShift=if(editVisible)32f else 0f
    if(editVisible)label("编辑",pad,header*.59f,9.5f,light,30f,true)
    label(title+if(count>shown)"  +"+(count-shown) else "   "+count,pad+editShift,header*.59f,if(h<95)11f else 13f,sand,max(20f,room-editShift-reserve),true)
    time(header*.59f,g.at,light)
    if(shown==0){
        center("添加节点订阅",w*.5f,h*.60f,16f,mint,room,true)
        return
    }
    val rows=(shown+cols-1)/cols
    val pitch=(h-header-minOf(10f,h*.06f))/rows
    val lane=(room+10f)/cols
    g.traffic.take(shown).forEachIndexed{i,v->
        val span = cols==2 && i==shown-1 && shown%2!=0
        val cell = if(span)room else lane-10f
        val x=pad+(i%cols)*lane
        val y=header+pitch*(i/cols)
        val due=v.expires?.let{it>0 && it-now<=259200}==true
        val tint=if(v.failed||due||(v.fraction?:1f)<.15f)Apricot else mint
        val date=expiryLabel(v.expires,now)
        val old=v.failed && v.at>0L
        val full=if(v.expires!=null && v.expires>0 && cell>202) date+"  ·  "+expiryDate(v.expires).substring(5,10) else date
        if(pitch>=39f){
            val x2=x+cell
            val mid=y+pitch*.27f
            label(v.label,x,mid,min(13f,pitch*.28f),sand,cell*.57f,true)
            right(if(old)"上次记录" else full,x2,mid,min(11f,pitch*.245f),if(due||v.failed)Apricot else light,cell*.42f)
            val big=pitch>=68f
            label(v.left,x,y+pitch*(if(big).575f else .62f),min(23f,pitch*.33f),tint,cell*(if(old).58f else .68f),true)
            if(old)right(date,x2,y+pitch*.62f,10.5f,light,cell*.42f)
            else v.fraction?.let{right((it*100).roundToInt().toString()+"%",x2,y+pitch*.62f,12f,sand,cell*.30f,true)}
        } else {
            label(v.label,x,y+pitch*.41f,11f,sand,cell*.45f,true)
            right(v.left,x+cell,y+pitch*.41f,12f,tint,cell*.54f,true)
        }
        val thickness=if(pitch>=58f)5f else 3f
        val rowY=y+pitch*.89f-thickness*.5f
        box(x,rowY,cell,thickness,dark,thickness)
        v.fraction?.takeIf{it>0f}?.let{box(x,rowY,(it*cell).coerceAtLeast(1f),thickness,tint,thickness)}
    }
}

internal fun Board.traffic(g: Glimpse) {
    if(g.d==1)return groupTraffic(g)
    val bg = Color(0xfff8efd8)
    val ink = Color(0xff343426)
    val sub = Color(0xff766a54)
    val rail = Color(0xffe2d9c1)
    val green = Color(0xff186857)
    val now = System.currentTimeMillis() / 1000
    val first = g.traffic.firstOrNull()
    val top = min(21f, h * .18f)
    val narrow = w < 203f
    val compact = narrow || textScale > 1.25f
    base(bg)
    val name = first?.label ?: "节点流量"
    val editShift=if(editVisible)32f else 0f
    if(editVisible)label("编辑",pad,top,9.5f,ink,30f,true)
    val reserve=if(notice?.visible==true)74f else if(compact)23f else 77f
    label(name, pad+editShift, top, min(14f, h * .145f), ink, max(20f, room - editShift - reserve), true)
    time(top, first?.at, if (first?.failed == true) Copper else sub)
    fun gauge(x: Float, y: Float, r: Float, amount: Float?) {
        val tint = if (amount != null && amount < .15) Copper else green
        val step = if (r < 30) 20 else 32
        for (i in 0 until step) {
            val a = (133f + 274f * i / (step - 1)) * PI / 180
            val v = i.toFloat() / step
            val inner = if (i % 4 == 0) .68f else .76f
            val dx = cos(a).toFloat() * r
            val dy = sin(a).toFloat() * r
            val color = if (amount == null || v >= amount) rail else tint
            line(
                x + dx,
                y + dy,
                x + dx * inner,
                y + dy * inner,
                color,
                (r * .069f).coerceIn(1.7f, 4f),
            )
        }
        center(
            amount?.let { (it * 100).roundToInt().toString() + "%" } ?: "—",
            x,
            y,
            min(r * .40f, 26f),
            ink,
            r * 1.15f,
            true,
        )
        if (r > 26) center("剩余", x, y + r * .485f, min(12f, r * .263f), sub, r * 1.24f)
    }
    if (first == null) {
        if (!compact) gauge(w - pad - room * .19f, h * .56f, min(h * .31f, room * .18f), null)
        label("添加订阅", pad, h * .54f, min(21f, h * .22f), ink, room * .61f, true)
        label("流量与到期提醒", pad, h * .81f, min(12f, h * .125f), sub, room * .8f)
        return
    }
    val others = g.traffic.drop(1).take(WidgetCards.trafficOthers(w, h, textScale))
    val more = if (others.isEmpty()) 0f else (h * .43f).coerceAtMost(others.size * 43f + 7f)
    val area = h - more
    val limit = if (compact) room else room * .59f
    val due = first.expires?.let { it > 0 && it - now <= 3 * 86400 } == true
    if (!compact)
        gauge(w - pad - room * .196f, area * .579f, min(area * .339f, room * .185f), first.fraction)
    if (area >= 119)
        label(
            if (first.failed) "上次记录"
            else if (first.quota.isEmpty()) "剩余流量" else "套餐流量  " + first.quota,
            pad,
            top + (area - top) * .23f,
            11f,
            if (first.failed) Copper else sub,
            limit,
        )
    label(first.left, pad, top + (area - top) * .478f, min(31f, area * .197f), ink, limit, true)
    val dueText = expiryLabel(first.expires, now)
    val stamp =
        if (!compact && first.expires != null && first.expires > 0 && w >= 258)
            "  ·  " + expiryDate(first.expires).substring(5, 10)
        else ""
    label(
        dueText + stamp,
        pad,
        top + (area - top) * .779f,
        min(13f, area * .136f),
        if (due) Copper else green,
        limit,
        true,
    )
    if (others.isNotEmpty()) {
        val inc = (more - 6) / others.size
        line(pad, area, w - pad, area, rail, .9f)
        others.forEachIndexed { i, t ->
            val y = area + inc * (i + .5f)
            label(t.label, pad, y, 12f, ink, room * .32f, true)
            val urgent = t.expires?.let { it > 0 && it - now <= 259200L } == true
            right(
                t.left,
                pad + room * .67f,
                y,
                12.5f,
                if (t.failed) Copper else green,
                room * .34f,
                true,
            )
            right(
                expiryLabel(t.expires, now),
                w - pad,
                y,
                11.5f,
                if (urgent) Copper else sub,
                room * .30f,
            )
        }
    }
}

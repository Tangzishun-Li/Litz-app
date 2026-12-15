package site.litzs.pulse.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke

private val sleevePalettes=listOf(
    listOf(0xff192f43,0xff739bcd,0xffeaa369,0xfffbebce),
    listOf(0xff1f4150,0xff499f9c,0xfff5bf70,0xfffaedc7),
    listOf(0xff4c3556,0xff9e7396,0xffdf835d,0xfffaeada),
    listOf(0xff3b4346,0xffb7624e,0xffebb069,0xffffe1b8),
    listOf(0xff294445,0xff518774,0xffca9f65,0xfff1dfb8),
    listOf(0xff363455,0xff827cb4,0xffef9c89,0xffffddb4),
).map {palette->palette.map { Color(it) }}

/** A small screen-printed sleeve, stable for the album across queue, home and turntable. */
@Composable
internal fun AlbumPrint(seed:Int,modifier:Modifier) {
    Spacer(modifier.drawWithCache {
        val d=size.minDimension
        val (ink,blue,gold,paper)=sleevePalettes[seed.floorDiv(6).mod(6)]
        val type=seed.mod(6)
        val grooves=Stroke(d*.015f)
        val line=Stroke(d*.042f)
        val wave=Path().apply {
            moveTo(-d*.2f,d*.66f)
            cubicTo(d*.34f,d*.19f,d*.54f,d*1.06f,d*1.2f,d*.46f)
            lineTo(d*1.2f,d); lineTo(-d*.2f,d)
            close()
        }
        val swells=if(type!=3)emptyList() else List(4){i->
            val y=d*(.60f+.06f*i)
            Path().apply {
                moveTo(-d*.2f,y)
                cubicTo(d*.37f,y-d*.42f,d*.56f,y+d*.37f,d*1.15f,y-d*.15f)
            }
        }
        val texture=Path().apply {
            val bits=kotlin.random.Random(seed)
            repeat(180) {
                val p=Offset(bits.nextFloat()*d,bits.nextFloat()*d)
                moveTo(p.x,p.y); lineTo(p.x+d*.007f,p.y)
            }
        }
        val textureLine=Stroke(d*.004f)
        onDrawBehind {
            drawRect(ink)
            when(type){
                0->{
                    drawRect(paper)
                    repeat(9){i->
                        val x=(i%3)*d/3
                        val y=(i/3)*d/3
                        drawArc(when(i%3){0->gold;1->ink;else->blue},90f*(i%4),180f,true,
                            Offset(x,y),Size(d/3,d/3))
                        drawCircle(ink,.021f*d,Offset(x+d/6,y+d/6))
                    }
                }
                1->{
                    drawRect(blue)
                    repeat(9){i->drawCircle(ink,d*(.13f+i*.071f),Offset(d*.18f,d),style=line)}
                    drawCircle(paper,d*.183f,Offset(d*.69f,d*.26f))
                    drawCircle(gold,d*.106f,Offset(d*.69f,d*.26f))
                }
                2->{
                    drawRect(paper)
                    drawCircle(gold,d*.27f,Offset(d*.36f,d*.37f))
                    repeat(8){i->
                        val y=d*(.35f+i*.069f)
                        drawLine(if(i<4) ink else blue, Offset(d*.01f,y+d*.19f),Offset(d,y-d*.19f),d*.037f)
                    }
                    drawCircle(ink,d*.097f,Offset(d*.81f,d*.16f))
                }
                3->{
                    drawCircle(gold,d*.254f,Offset(d*.637f,d*.383f))
                    drawPath(wave,blue)
                    swells.forEachIndexed {i,arc->
                        drawPath(arc,if(i%2==0)paper else ink,style=grooves)
                    }
                    drawCircle(paper,d*.051f,Offset(d*.2f,d*.21f))
                }
                4->{
                    drawRect(paper)
                    drawRect(blue,Offset(d*.5f,0f),Size(d*.5f,d))
                    repeat(3){i->
                        drawCircle(listOf(ink,gold,paper)[i],d*(.44f-i*.124f),Offset(d*.5f,d*.5f))
                    }
                    repeat(7){i->drawLine(ink,Offset(d*.5f,d*(.16f+.1f*i)),Offset(d,d*(.16f+.1f*i)),d*.037f)}
                }
                else->{
                    drawCircle(gold,.172f*d,Offset(d*.32f,d*.28f))
                    drawCircle(blue,.28f*d,Offset(.85f*d,.88f*d))
                    repeat(7){i->
                        val x=(i*.093f-.32f)*d
                        drawArc(if(i%3==2)gold else paper,180f,180f,false,Offset(x,d*.48f),Size(d*.5f,d*.5f),style=grooves)
                        drawLine(if(i%3==2)gold else paper,Offset(x+d*.5f,d*.73f),Offset(x+d*.5f,d),d*.015f)
                    }
                    repeat(3){i->drawCircle(blue,d*.018f,Offset(d*(.70f+i*.067f),d*.19f))}
                }
            }
            drawPath(texture,paper.copy(.28f),style=textureLine)
        }
    })
}

internal fun sleeveTone(seed: Int): Color = sleevePalettes[seed.floorDiv(6).mod(6)][1]

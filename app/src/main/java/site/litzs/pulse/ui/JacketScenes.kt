package site.litzs.pulse.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** Five bookplate compositions share one fixed, pre-rendered 25-tile pool.
 * Keep the top third quiet for real title/author text, including large type. */
internal fun jacketScene(seed:Int,w:Float,h:Float,ink:List<Color>):DrawScope.()->Unit {
    val kind=seed.floorDiv(5).mod(5)
    val r=Random(seed)
    val night=ink[0]
    val middle=ink[1]
    val haze=ink[2]
    val light=ink[3]
    val silhouette=ink[4]
    val sky=Brush.verticalGradient(0f to night, .48f to middle, .86f to haze,1f to silhouette)
    val u=min(w,h)
    val grain=Path()
    repeat(155) {
        val x=r.nextFloat()*w
        val y=r.nextFloat()*h
        grain.moveTo(x,y)
        grain.lineTo(x+w*(.003f+r.nextFloat()*.017f),y)
    }
    val pattern=Stroke(u*.003f)
    fun shape(vararg values:Float)=Path().apply {
        moveTo(values[0]*w,values[1]*h)
        for(i in 2 until values.size step 2)lineTo(values[i]*w,values[i+1]*h)
        close()
    }
    val scene:DrawScope.()->Unit=when(kind){
        1 -> {
            // A late crossing. A broken column of light on the water behind a sail.
            val horizon=.684f*h
            val sea=Brush.verticalGradient(listOf(middle,silhouette),startY=horizon,endY=h)
            val glints=Path()
            val ripples=Path()
            repeat(45){i->
                val y=horizon+h*(.006f+i*.0068f)
                val x=w*(.73f+(r.nextFloat()-.5f)*.19f)
                val width=w*(.04f+r.nextFloat()*.11f)
                glints.moveTo(x-width*.5f,y);glints.lineTo(x+width*.5f,y)
                val xx=r.nextFloat()*w
                ripples.moveTo(xx,y);ripples.lineTo(xx+width,y)
            }
            val coast=shape(0f,.595f,.14f,.633f,.21f,.637f,.44f,.684f,0f,.69f)
            val hull=shape(.145f,.795f,.54f,.78f,.46f,.821f,.21f,.821f)
            val canvas=shape(.346f,.555f,.346f,.767f,.158f,.773f)
            val jib=shape(.366f,.612f,.49f,.751f,.366f,.761f)
            val mast=Offset(.354f*w,.54f*h)
            val draw:DrawScope.()->Unit={
                drawCircle(light,u*.117f,Offset(w*.732f,h*.581f))
                drawPath(coast,silhouette)
                drawRect(sea,Offset(0f,horizon),Size(w,h-horizon))
                drawPath(glints,light.copy(.71f),style=Stroke(.005f*u))
                drawPath(ripples,haze.copy(.57f),style=Stroke(.003f*u))
                drawLine(silhouette,mast,Offset(mast.x,.8f*h),.009f*u)
                drawPath(hull,silhouette)
                drawPath(canvas,Color(0xfffff1d4))
                drawPath(jib,light)
                drawLine(light.copy(.51f),Offset(.19f*w,.844f*h),Offset(.44f*w,.844f*h),.005f*u)
            }
            draw
        }
        2 -> {
            // Night mail over a viaduct. The second row of the skyline has lit windows.
            val skyline=Path()
            val lights=Path()
            repeat(15){i->
                val x=i*w/15f
                val y=h*(.59f+r.nextFloat()*.21f)
                skyline.moveTo(x,h);skyline.lineTo(x,y)
                skyline.lineTo(x+w*.069f,y);skyline.lineTo(x+w*.069f,h);skyline.close()
                repeat(6){j->
                    if(r.nextBoolean()){
                        lights.moveTo(x+w*.016f,y+h*(.021f+.02f*j))
                        lights.lineTo(x+w*.04f,y+h*(.021f+.02f*j))
                    }
                }
            }
            val train=shape(.14f,.794f,.14f,.725f,.75f,.725f,.845f,.774f,.835f,.794f)
            val wire=Path().apply {
                moveTo(0f,h*.596f)
                quadraticTo(.5f*w,h*.686f,w,h*.564f)
            }
            val draw:DrawScope.()->Unit={
                drawCircle(light,.151f*u,Offset(w*.31f,h*.547f))
                drawPath(skyline,night.copy(.72f))
                drawPath(lights,light.copy(.65f),style=Stroke(u*.009f))
                drawPath(wire,silhouette,style=Stroke(u*.004f))
                drawLine(silhouette,Offset(w*.857f,.51f*h),Offset(w*.857f,.8f*h),u*.013f)
                drawRect(silhouette,Offset(0f,.795f*h),Size(w,h*.036f))
                repeat(4){drawRect(silhouette,Offset(w*(.071f+it*.27f),.821f*h),Size(.068f*w,.18f*h))}
                drawPath(train,light)
                repeat(7){drawRect(night,Offset(w*(.181f+it*.08f),.742f*h),Size(.055f*w,.022f*h))}
                drawRect(night,Offset(.44f*w,.725f*h),Size(.007f*w,.071f*h))
            }
            draw
        }
        3 -> {
            // Long, curving dunes. A ridge winds towards a small sun.
            val dunes=List(4){i->
                Path().apply{
                    val y=.61f+i*.098f
                    val dy=if(i%2==0).23f else -.24f
                    moveTo(0f,h)
                    lineTo(0f,(y-.025f)*h)
                    cubicTo(w*.33f,h*(y+dy),w*.72f,h*(y-dy),w,h*(y+.017f))
                    lineTo(w,h)
                    close()
                }
            }
            val strata=listOf(haze,middle,night,silhouette)
            val duneLight=Path().apply{
                moveTo(w*.74f,h*.58f)
                cubicTo(w*.44f,h*.646f,w*.688f,h*.705f,w*.44f,h*.759f)
                cubicTo(w*.11f,h*.822f,w*.648f,h*.867f,w*.14f,h)
                lineTo(w*.326f,h)
                cubicTo(w*.72f,h*.846f,w*.23f,h*.836f,w*.49f,h*.763f)
                cubicTo(w*.72f,h*.701f,w*.47f,h*.659f,w*.74f,h*.58f)
            }
            val draw:DrawScope.()->Unit={
                drawCircle(light,u*.112f,Offset(w*.707f,h*.51f))
                repeat(3) {i->
                    val y=(.49f-.019f*i)*h
                    drawLine(haze.copy(.68f),Offset(w*(.25f+i*.085f),y),Offset(w*(.56f+i*.058f),y),u*.006f)
                }
                dunes.forEachIndexed { i,dune->drawPath(dune,strata[i]) }
                drawPath(duneLight,light.copy(.88f))
            }
            draw
        }
        else -> {
            // A stand of trees against a crescent, with a second misty tree line.
            val forest=List(2){row->
                Path().apply {
                    repeat(18){i->
                        val x=(i*.062f+r.nextFloat()*.035f)*w
                        val y=(.72f+row*.18f+.051f*sin(i*.41f)+r.nextFloat()*.077f)*h
                        val length=h*(.073f+r.nextFloat()*.17f)
                        moveTo(x,y-length)
                        lineTo(x-length*.244f,y)
                        lineTo(x+length*.244f,y)
                        close()
                        moveTo(x-w*.043f,h);lineTo(x-w*.031f,y-.008f*h)
                        lineTo(x+w*.043f,y-.012f*h);lineTo(x+w*.045f,h);close()
                    }
                }
            }
            val stars=List(21) {Offset(w*r.nextFloat(),h*(.32f+.29f*r.nextFloat()))}
            val moon=Offset(w*.39f,h*.47f)
            val draw:DrawScope.()->Unit={
                stars.forEachIndexed {i,p->drawCircle(Color.White.copy(.78f),u*(.002f+.001f*(i%3)),p)}
                drawCircle(light,u*.092f,moon)
                drawCircle(sky,u*.085f,moon+Offset(.035f*u,-.019f*u))
                drawPath(forest[0],night.copy(.69f))
                drawPath(forest[1],silhouette)
            }
            draw
        }
    }
    return {
        drawRect(sky)
        scene()
        drawPath(grain,Color.White.copy(.12f),style=pattern)
    }
}

package site.litzs.pulse

import android.os.*
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*

internal fun observe(label:String,window:android.view.Window,draws:MutableList<Long>?=null,work:(MutableList<Long>)->Unit) {
    val driver=InstrumentationRegistry.getInstrumentation()
    val thread=HandlerThread("fixture-frames").apply{start()}
    val handler=Handler(thread.looper)
    val frames=java.util.concurrent.ConcurrentLinkedQueue<Long>()
    val samples=mutableListOf<Long>()
    val lost=java.util.concurrent.atomic.AtomicInteger()
    val listener=android.view.Window.OnFrameMetricsAvailableListener { _,frame,drops->
        val ns=frame.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
        if(ns>0)frames.add(ns/1000000)
        lost.addAndGet(drops)
    }
    val runtime=Runtime.getRuntime()
    fun heapMiB()=(runtime.totalMemory()-runtime.freeMemory())/1048576L
    val first=heapMiB()
    val start=Debug.getPss()
    val high=java.util.concurrent.atomic.AtomicLong(start)
    val monitor=object:Runnable {
        override fun run(){
            high.set(maxOf(high.get(),Debug.getPss()))
            handler.postDelayed(this,200L)
        }
    }
    handler.post(monitor)
    driver.runOnMainSync {window.addOnFrameMetricsAvailableListener(listener,handler)}
    try {
        work(samples)
        driver.waitForIdleSync()
    }finally {
        driver.runOnMainSync {window.removeOnFrameMetricsAvailableListener(listener)}
        handler.removeCallbacks(monitor)
        thread.quitSafely()
        thread.join(3000)
    }
    val end=Debug.getPss()
    fun p95(series:Collection<Long>)=if(series.isEmpty())-1L else series.sorted()[(series.size*19-1)/20]
    val stats=Bundle()
    val p50=samples.sorted()[(samples.size-1)/2]
    val paint=if(draws==null)"" else {
        assertEquals("Every requested page must be drawn",samples.size,draws.size)
        " paintEvents="+draws.size+" paintMedianMs="+draws.sorted()[(draws.size-1)/2]+" paintP95Ms="+p95(draws)
    }
    stats.putString("stream","reader52="+label+" events="+samples.size+
        " interactionP95Ms="+p95(samples)+" frameP95Ms="+p95(frames)+
        " frames="+frames.size+" droppedReports="+lost.get()+" heapMiB="+first+"->"+heapMiB()+
        " pssMiB="+(start/1024)+"->"+(end/1024)+" peakMiB="+(maxOf(end,high.get())/1024)+" interactionMedianMs="+p50+paint)
    InstrumentationRegistry.getInstrumentation().sendStatus(2,stats)
    assertTrue(samples.size>=8)
}

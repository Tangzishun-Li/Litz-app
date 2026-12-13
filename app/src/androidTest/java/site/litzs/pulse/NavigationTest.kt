package site.litzs.pulse

import android.os.Build
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

class NavigationTest {
    @get:Rule val ui=createAndroidComposeRule<MainActivity>()
    private fun present(label:String) = ui.onAllNodesWithText(label,substring=true).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(label:String) = ui.waitUntil(14000){present(label)}
    private fun gate(){
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        check(PhoneIdentity.HUB=="https://test.invalid/pulse")
    }
    private fun move(left:Boolean,small:Boolean=false){
        ui.onRoot().performTouchInput {
            val a=Offset(width*(if(left).82f else .17f),height*.57f)
            swipe(a,Offset(a.x+width*(if(small).08f else .63f)*(if(left)-1 else 1),a.y+height*.017f),360)
        }
        ui.waitForIdle()
    }
    @Test fun swipeAndRestore(){
        gate()
        waitFor("添加设备",true)
        move(true,true)
        ui.onNodeWithContentDescription("添加设备").assertExists()
        move(true)
        waitFor("设备总览")
        move(true)
        waitFor("个人内容与常用服务")
        move(false)
        waitFor("设备总览")
        ui.runOnUiThread{ui.activity.onBackPressedDispatcher.onBackPressed()}
        waitFor("添加设备",true)
    }
    private fun waitFor(label:String,desc:Boolean){
        if(!desc) waitFor(label) else ui.waitUntil(14000){
            ui.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
        }
    }
}

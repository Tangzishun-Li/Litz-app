package site.litzs.pulse.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.ReadingSession

private data class ReadingTrack(val id:Long,val title:String,val playing:Boolean,val hasNext:Boolean)

@Composable
private fun readingTrack(r:ReadingSession):ReadingTrack? {
    val revision by Part.revision.collectAsStateWithLifecycle()
    val enabled=remember(r.context,revision){Part.MUSIC.enabled(r.context) && Part.READER.enabled(r.context)}
    if(!enabled || Part.MUSIC !in LocalParts.current || Part.READER !in LocalParts.current)return null
    // Do not recompose the page for each playback timestamp or load queue artwork.
    val tracks=remember {
        LitzPlayer.state.map {deck->
            deck.currentId?.let {id->ReadingTrack(id,deck.track?.name.orEmpty(),deck.playing,deck.songs.size>1)}
        }.distinctUntilChanged()
    }
    val track by tracks.collectAsStateWithLifecycle(null)
    return track
}

@Composable
private fun MusicKey(icon:Mark,label:String,color:Color,click:()->Unit) {
    Box(Modifier.size(44.dp,38.dp).clip(CircleShape).clickable(role=Role.Button,onClick=click),
        contentAlignment=Alignment.Center) {
        Glyph(icon,color,18.dp,label)
    }
}

/** In the page footer, opening and closing the transport keeps exactly the same text viewport. */
@Composable
internal fun ReadingMusic(r:ReadingSession,inControls:Boolean=false) {
    val track=readingTrack(r)
    if(track==null) {
        if(!inControls)RunningHead(r,true)
        return
    }
    var expanded by rememberSaveable(r.book.id){mutableStateOf(false)}
    val ink=r.foreground
    val musicWindow = LocalMusicWindow.current
    if(!inControls && (!expanded || r.visible || r.inspecting)) {
        RunningHead(r,true) {
            if(r.visible || r.inspecting)Spacer(Modifier.height(38.dp))
            else MusicKey(Mark.MUSIC,"展开阅读音乐",ink.copy(alpha=.62f)){expanded=true}
        }
        return
    }
    fun current()=Part.MUSIC.enabled(r.context) && Part.READER.enabled(r.context) &&
        LitzPlayer.state.value.currentId==track.id
    val padding=if(inControls)Modifier else Modifier
        .absolutePadding(left=r.style.side.coerceAtLeast(16).dp,right=r.style.rightInset.coerceAtLeast(16).dp)
    Column(Modifier.fillMaxWidth().then(padding)) {
        if(!inControls && r.style.rules)androidx.compose.material3.HorizontalDivider(color=ink.copy(alpha=.18f))
        Row(Modifier.fillMaxWidth().heightIn(min=38.dp),verticalAlignment=Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min=38.dp).clip(CircleShape)
                .clickable(enabled = musicWindow != null, role = Role.Button, onClickLabel = "打开播放器") {
                    musicWindow?.expand()
                }.padding(horizontal = 4.dp).testTag("reading-open-player"),
                verticalAlignment = Alignment.CenterVertically) {
                Glyph(Mark.MUSIC,ink.copy(alpha=.58f),15.dp)
                Text(track.title,Modifier.weight(1f).padding(horizontal=8.dp),color=ink.copy(alpha=.75f),
                    fontSize=13.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
            MusicKey(if(track.playing)Mark.PAUSE else Mark.PLAY,
                if(track.playing)"暂停音乐" else "继续播放音乐",ink) {
                if(current())LitzPlayer.toggle(r.context)
            }
            if(track.hasNext)MusicKey(Mark.NEXT,"播放下一首",ink) {if(current())LitzPlayer.next(r.context,1)}
            if(!inControls)MusicKey(Mark.DOWN,"收起阅读音乐",ink.copy(alpha=.62f)){expanded=false}
        }
    }
}

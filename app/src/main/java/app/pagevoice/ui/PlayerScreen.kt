package app.pagevoice.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pagevoice.player.ReaderController
import app.pagevoice.tts.Voices
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(c: ReaderController, onBack: () -> Unit) {
    val st by c.state.collectAsState()
    var showChapters by remember { mutableStateOf(false) }
    var showVoices by remember { mutableStateOf(false) }
    var sliderValue by remember(st.speed) { mutableFloatStateOf(st.speed) }
    val snack = remember { SnackbarHostState() }

    LaunchedEffect(st.message) {
        st.message?.let { snack.showSnackbar(it); c.clearMessage() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(st.bookTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
                actions = {
                    IconButton(onClick = { showChapters = true }) { Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Chapters") }
                    IconButton(onClick = { showVoices = true }) { Icon(Icons.Filled.RecordVoiceOver, contentDescription = "Voices") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(
                st.chapterTitles.getOrElse(st.chapter) { "" },
                style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            val frac = if (st.sentenceCount > 0) (st.sentence + 1f) / st.sentenceCount else 0f
            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
            Text(
                "Chapter ${st.chapter + 1} of ${st.chapterTitles.size}  ·  ${st.sentence + 1}/${st.sentenceCount}",
                style = MaterialTheme.typography.bodySmall,
            )

            // The text being read. Previous and next sentences are shown faded for context.
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp)) {
                if (st.prev.isNotEmpty()) Text(st.prev, Modifier.alpha(0.5f), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(12.dp))
                Text(st.current, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(12.dp))
                if (st.next.isNotEmpty()) Text(st.next, Modifier.alpha(0.5f), style = MaterialTheme.typography.bodyLarge)
            }

            Text("Speed  ${"%.1f".format(sliderValue)}×", style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("0.5×", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = sliderValue,
                    onValueChange = { sliderValue = it },
                    onValueChangeFinished = { c.setSpeed((sliderValue * 10).roundToInt() / 10f) },
                    valueRange = 0.5f..2.0f,
                    steps = 14,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
                Text("2.0×", style = MaterialTheme.typography.bodySmall)
            }

            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { c.prevChapter() }) { Icon(Icons.Filled.SkipPrevious, contentDescription = "Previous chapter") }
                IconButton(onClick = { c.prevSentence() }) { Icon(Icons.Filled.KeyboardArrowLeft, contentDescription = "Previous sentence") }
                FilledIconButton(onClick = { c.toggle() }, modifier = Modifier.size(64.dp)) {
                    if (st.buffering && st.playing) {
                        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                    } else {
                        Icon(
                            if (st.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (st.playing) "Pause" else "Play",
                            modifier = Modifier.size(36.dp),
                        )
                    }
                }
                IconButton(onClick = { c.nextSentence() }) { Icon(Icons.Filled.KeyboardArrowRight, contentDescription = "Next sentence") }
                IconButton(onClick = { c.nextChapter() }) { Icon(Icons.Filled.SkipNext, contentDescription = "Next chapter") }
            }
        }
    }

    if (showChapters) {
        val listState = rememberLazyListState(initialFirstVisibleItemIndex = st.chapter)
        AlertDialog(
            onDismissRequest = { showChapters = false },
            title = { Text("Chapters") },
            text = {
                LazyColumn(state = listState) {
                    items(st.chapterTitles.size) { i ->
                        Text(
                            st.chapterTitles[i],
                            Modifier.fillMaxWidth().clickable { c.gotoChapter(i); showChapters = false }.padding(vertical = 12.dp),
                            fontWeight = if (i == st.chapter) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showChapters = false }) { Text("Close") } },
        )
    }

    if (showVoices) {
        AlertDialog(
            onDismissRequest = { showVoices = false },
            title = { Text("Voices") },
            text = {
                Column {
                    Voices.all.forEach { v ->
                        val installed = v.id in st.installed
                        val progress = st.downloads[v.id]
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = v.id == st.voiceId, onClick = { c.setVoice(v.id) }, enabled = installed)
                            Column(Modifier.weight(1f)) {
                                Text(v.name, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${v.gender} · ${v.accent}" + if (v.bundled) "" else " · ~${v.approxMb} MB",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            when {
                                progress != null -> CircularProgressIndicator(progress = { progress }, modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
                                !installed -> IconButton(onClick = { c.downloadVoice(v.id) }) { Icon(Icons.Filled.Download, contentDescription = "Download ${v.name}") }
                                !v.bundled && v.id != st.voiceId -> IconButton(onClick = { c.deleteVoice(v.id) }) { Icon(Icons.Filled.Delete, contentDescription = "Delete ${v.name}") }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showVoices = false }) { Text("Close") } },
        )
    }
}

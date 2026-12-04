package app.pagevoice.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pagevoice.epub.BookEntry
import app.pagevoice.player.ReaderController

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(c: ReaderController, onOpen: (String) -> Unit) {
    val books by c.library.books.collectAsState()
    val st by c.state.collectAsState()
    val snack = remember { SnackbarHostState() }
    var toDelete by remember { mutableStateOf<BookEntry?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        c.importBooks(uris)
    }

    LaunchedEffect(st.message) {
        st.message?.let { snack.showSnackbar(it); c.clearMessage() }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("PageVoice") }) },
        snackbarHost = { SnackbarHost(snack) },
        floatingActionButton = {
            FloatingActionButton(onClick = { picker.launch(arrayOf("*/*")) }) {
                Icon(Icons.Filled.Add, contentDescription = "Add book or document")
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            st.importing?.let { name ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Importing $name  ${(st.importProgress * 100).toInt()}%",
                                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            st.importNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                        }
                        TextButton(onClick = { c.cancelImport() }) { Text("Cancel") }
                    }
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(progress = { st.importProgress }, modifier = Modifier.fillMaxWidth())
                }
            }
            if (books.isEmpty()) {
                Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("No books yet", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Tap + to add books or documents: EPUB, PDF, Word (.docx, .doc), ODT, RTF, TXT, " +
                            "Markdown, HTML, FB2, scanned PDFs and photos of pages (pick several photos to make one book). " +
                            "You can also share or \"Open with\" PageVoice from other apps. " +
                            "Everything is read offline."
                    )
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(books, key = { it.id }) { b ->
                        val (ch, _) = c.library.position(b.id)
                        Row(
                            Modifier.fillMaxWidth().clickable { onOpen(b.id) }.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(b.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (b.author.isNotBlank()) Text(b.author, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "${b.format}  ·  ${ch + 1} of ${b.chapters.size}" + if (st.bookId == b.id && st.playing) "  ·  playing" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            IconButton(onClick = { toDelete = b }) { Icon(Icons.Filled.Delete, contentDescription = "Remove") }
                        }
                    }
                }
            }
        }
    }

    toDelete?.let { b ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Remove book?") },
            text = { Text("\"${b.title}\" will be removed from this app. Your original file is not touched.") },
            confirmButton = { TextButton(onClick = { c.deleteBook(b.id); toDelete = null }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
}

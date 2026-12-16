package app.ceres.reader.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.ceres.reader.AppGraph
import app.ceres.reader.data.model.Book
import app.ceres.reader.library.Op
import app.ceres.reader.library.Ops
import app.ceres.reader.library.explain
import kotlinx.coroutines.launch

@Composable
fun DeskScreen(
    openReader: (Book) -> Unit,
    openShelves: (putBookId: String?) -> Unit,
    openSearch: () -> Unit,
    openExplore: () -> Unit,
    openSources: () -> Unit,
    openSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val desk by remember { AppGraph.db.bookDao().desk() }.collectAsState(initial = null)
    val shelves by remember { AppGraph.db.shelfDao().observe() }.collectAsState(initial = emptyList())
    val focusId by AppGraph.library.focusIdFlow.collectAsState()
    val conflict by AppGraph.library.conflict.collectAsState()
    val webDav by AppGraph.settings.webDav.collectAsState()
    var menuFor by remember { mutableStateOf<Book?>(null) }
    var importing by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    var showImport by remember { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }
    var askBookId by remember { mutableStateOf(false) }
    var errorDialog by remember { mutableStateOf<Pair<String, String>?>(null) }

    val shelfName = remember(shelves) { shelves.associate { it.id to it.name } }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        scope.launch {
            runCatching { AppGraph.importer.import(uri) }
                .onSuccess {
                    Toast.makeText(context, "已导入《${it.name}》", Toast.LENGTH_SHORT).show()
                    openReader(it)
                }
                .onFailure { Toast.makeText(context, "导入失败：${it.message}", Toast.LENGTH_LONG).show() }
            importing = false
        }
    }

    fun importBookId(bookId: String) {
        importing = true
        scope.launch {
            runCatching { AppGraph.books.importFanqie(bookId) }
                .onSuccess {
                    Toast.makeText(context, "已加入《${it.name}》", Toast.LENGTH_SHORT).show()
                    openReader(it)
                }
                .onFailure { Toast.makeText(context, "导入失败：${it.message}", Toast.LENGTH_LONG).show() }
            importing = false
        }
    }

    Screen(title = "案头", actions = {
        Action("架") { openShelves(null) }
        Action("搜索", openSearch)
        Action("发现", openExplore)
        Action("导入") { showImport = true }
        if (webDav.enabled && webDav.url.isNotBlank()) {
            Action(if (syncing) "同步中" else "同步") {
                if (syncing) return@Action
                syncing = true
                scope.launch {
                    runCatching { AppGraph.webDav.sync() }
                        .onSuccess { Toast.makeText(context, it.message, Toast.LENGTH_SHORT).show() }
                        .onFailure { errorDialog = "同步失败" to (it.message ?: it.toString()) }
                    syncing = false
                }
            }
        }
        Action("更多") { showMore = true }
    }) {
        conflict?.let { c ->
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Text("同步需要处理", style = MaterialTheme.typography.titleMedium)
                Text(c.op.explain(), modifier = Modifier.padding(top = 4.dp))
                Text("现在：${c.where} · ${c.reason}", style = MaterialTheme.typography.bodySmall)
                Row(Modifier.padding(top = 8.dp)) {
                    InkButton("放弃", Modifier.padding(end = 8.dp)) {
                        scope.launch { AppGraph.library.resolve(skip = true) }
                    }
                    InkButton("强制采用") {
                        scope.launch { AppGraph.library.resolve(skip = false) }
                    }
                }
                RowDivider()
            }
        }

        val list = desk
        when {
            importing -> CenterMessage("正在导入…")
            list == null -> CenterMessage("加载中…")
            list.isEmpty() -> CenterMessage(
                "案头是空的。\n\n从「架」拿一本书，或「导入」TXT / EPUB，或去搜索、发现。",
            )
            else -> LazyColumn(Modifier.fillMaxSize()) {
                items(list, key = { it.bookUrl }) { book ->
                    val focused = book.bookUrl == focusId
                    val origin = book.originShelfId?.let { shelfName[it] }?.let { "原在：$it" }
                    val reading = book.durChapterTitle?.let { "读到：$it" }
                    val sub = listOfNotNull(origin, reading, book.author.takeIf { it.isNotBlank() })
                        .joinToString(" · ")
                    ListRow(
                        title = if (focused) "▶ ${book.name}" else book.name,
                        subtitle = sub.ifBlank { null },
                        onLongClick = { menuFor = book },
                        onClick = {
                            scope.launch {
                                if (!focused) {
                                    AppGraph.library.append(
                                        Op(
                                            time = System.currentTimeMillis(),
                                            type = Ops.FOCUS,
                                            bookId = book.bookUrl,
                                        ),
                                    )
                                }
                                openReader(book)
                            }
                        },
                    )
                }
            }
        }
    }

    if (showMore) {
        OptionsDialog(
            "更多",
            listOf("书源" to openSources, "设置" to openSettings),
        ) { showMore = false }
    }
    if (showImport) {
        OptionsDialog(
            "导入",
            listOf(
                "本地 TXT / EPUB" to {
                    showImport = false
                    picker.launch(arrayOf("text/plain", "application/epub+zip", "*/*"))
                },
                "番茄书号" to {
                    showImport = false
                    askBookId = true
                },
            ),
        ) { showImport = false }
    }
    if (askBookId) {
        BookIdDialog(
            onImport = { id ->
                askBookId = false
                importBookId(id)
            },
            onDismiss = { askBookId = false },
        )
    }

    menuFor?.let { book ->
        val originName = book.originShelfId?.let { shelfName[it] }
        val options = buildList {
            if (originName != null && book.originShelfId != null) {
                val shelfId = book.originShelfId!!
                add("放回原架（$originName）" to {
                    scope.launch {
                        AppGraph.library.append(
                            Op(time = System.currentTimeMillis(), type = Ops.PUT, bookId = book.bookUrl, toShelf = shelfId),
                        )
                    }
                    Unit
                })
            }
            add("放到某一架" to { openShelves(book.bookUrl) })
            add("送出库" to {
                scope.launch {
                    AppGraph.library.append(
                        Op(time = System.currentTimeMillis(), type = Ops.LEAVE, bookId = book.bookUrl),
                    )
                }
                Unit
            })
        }
        OptionsDialog(book.name, options) { menuFor = null }
    }

    errorDialog?.let { (title, text) ->
        ErrorDialog(title = title, text = text, onDismiss = { errorDialog = null })
    }
}

package app.ceres.reader.ui

import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import app.ceres.reader.AppGraph
import app.ceres.reader.data.model.Book
import app.ceres.reader.data.model.ShelfEntity
import app.ceres.reader.library.Move
import app.ceres.reader.library.Op
import app.ceres.reader.library.Ops
import app.ceres.reader.library.toCard
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
fun ShelvesScreen(
    putBookId: String?,
    onBack: () -> Unit,
    openShelf: (String) -> Unit,
    openReader: (Book) -> Unit,
    openDetail: (Book) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val shelves by remember { AppGraph.db.shelfDao().observe() }.collectAsState(initial = emptyList())
    var creating by remember { mutableStateOf(false) }
    var renameFor by remember { mutableStateOf<ShelfEntity?>(null) }
    var deleteFor by remember { mutableStateOf<ShelfEntity?>(null) }
    var menuFor by remember { mutableStateOf<ShelfEntity?>(null) }

    val title = if (putBookId != null) "放到…" else "架"
    Screen(title = title, onBack = onBack, actions = {
        if (putBookId == null) Action("新建") { creating = true }
    }) {
        if (shelves.isEmpty()) {
            CenterMessage(if (putBookId != null) "还没有架。先返回新建一架。" else "还没有架。点「新建」加一架。")
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(shelves, key = { it.id }) { shelf ->
                    ListRow(
                        title = shelf.name,
                        onLongClick = if (putBookId == null) ({ menuFor = shelf }) else null,
                        onClick = {
                            if (putBookId != null) {
                                scope.launch {
                                    val card = AppGraph.books.get(putBookId)?.toCard()
                                    AppGraph.library.append(
                                        Op(
                                            time = System.currentTimeMillis(),
                                            type = Ops.PUT,
                                            bookId = putBookId,
                                            toShelf = shelf.id,
                                            shelfName = shelf.name,
                                            card = card,
                                        ),
                                    )
                                    Toast.makeText(context, "已放到「${shelf.name}」", Toast.LENGTH_SHORT).show()
                                    onBack()
                                }
                            } else {
                                openShelf(shelf.id)
                            }
                        },
                    )
                }
            }
        }
    }

    if (creating) {
        NameDialog("新建架", "架") { name ->
            creating = false
            if (name != null) {
                scope.launch {
                    AppGraph.library.append(
                        Op(
                            time = System.currentTimeMillis(),
                            type = Ops.CREATE_SHELF,
                            shelfId = UUID.randomUUID().toString(),
                            shelfName = name,
                        ),
                    )
                }
            }
        }
    }
    renameFor?.let { shelf ->
        NameDialog("改名", shelf.name) { name ->
            renameFor = null
            if (name != null) {
                scope.launch {
                    AppGraph.library.append(
                        Op(
                            time = System.currentTimeMillis(),
                            type = Ops.RENAME_SHELF,
                            shelfId = shelf.id,
                            shelfName = name,
                        ),
                    )
                }
            }
        }
    }
    deleteFor?.let { shelf ->
        ConfirmDialog(
            title = "删除「${shelf.name}」",
            text = "架上的书会全部送出库。也可以先把书挪走再删。",
            confirm = "删除并送出库",
            onConfirm = {
                scope.launch {
                    val books = AppGraph.db.bookDao().onShelfList(shelf.id)
                    AppGraph.library.append(
                        Op(
                            time = System.currentTimeMillis(),
                            type = Ops.DELETE_SHELF,
                            shelfId = shelf.id,
                            moves = books.map { Move(it.bookUrl, Ops.OUT) },
                        ),
                    )
                }
            },
            onDismiss = { deleteFor = null },
        )
    }
    menuFor?.let { shelf ->
        OptionsDialog(
            shelf.name,
            listOf(
                "打开" to { openShelf(shelf.id) },
                "改名" to { renameFor = shelf },
                "删除" to { deleteFor = shelf },
            ),
        ) { menuFor = null }
    }
}

@Composable
fun ShelfBooksScreen(
    shelfId: String,
    onBack: () -> Unit,
    openReader: (Book) -> Unit,
    openDetail: (Book) -> Unit,
    openShelvesForMove: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val shelves by remember { AppGraph.db.shelfDao().observe() }.collectAsState(initial = emptyList())
    val shelf = shelves.find { it.id == shelfId }
    val books by remember(shelfId) { AppGraph.db.bookDao().onShelf(shelfId) }.collectAsState(initial = null)
    var menuFor by remember { mutableStateOf<Book?>(null) }

    Screen(title = shelf?.name ?: "架", onBack = onBack) {
        val list = books
        when {
            list == null -> CenterMessage("加载中…")
            list.isEmpty() -> CenterMessage("这一架是空的。")
            else -> LazyColumn(Modifier.fillMaxSize()) {
                items(list, key = { it.bookUrl }) { book ->
                    val reading = book.durChapterTitle?.let { "读到：$it" } ?: book.author
                    ListRow(
                        title = book.name,
                        subtitle = reading,
                        onLongClick = { menuFor = book },
                        onClick = {
                            scope.launch {
                                AppGraph.library.append(
                                    Op(
                                        time = System.currentTimeMillis(),
                                        type = Ops.TAKE,
                                        bookId = book.bookUrl,
                                        fromShelf = shelfId,
                                        card = book.toCard(),
                                    ),
                                )
                                openReader(book)
                            }
                        },
                    )
                }
            }
        }
    }

    menuFor?.let { book ->
        OptionsDialog(
            book.name,
            listOf(
                "详情" to { openDetail(book) },
                "换到别的架" to { openShelvesForMove(book.bookUrl) },
                "送出库" to {
                    scope.launch {
                        AppGraph.library.append(
                            Op(time = System.currentTimeMillis(), type = Ops.LEAVE, bookId = book.bookUrl),
                        )
                    }
                },
            ),
        ) { menuFor = null }
    }
}

@Composable
private fun NameDialog(title: String, initial: String, onDone: (String?) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text(title) },
        text = {
            OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true)
        },
        confirmButton = {
            TextButton(onClick = { onDone(text.trim().ifBlank { null }) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = { onDone(null) }) { Text("取消") }
        },
    )
}

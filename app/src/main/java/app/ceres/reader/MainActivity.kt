package app.ceres.reader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.ceres.reader.ui.CeresTheme
import app.ceres.reader.ui.DeskScreen
import app.ceres.reader.ui.DetailScreen
import app.ceres.reader.ui.ExploreScreen
import app.ceres.reader.ui.ImportLinkDialog
import app.ceres.reader.ui.LocalPalette
import app.ceres.reader.ui.SearchScreen
import app.ceres.reader.ui.SettingsScreen
import app.ceres.reader.ui.ShelfBooksScreen
import app.ceres.reader.ui.ShelvesScreen
import app.ceres.reader.ui.SourceDebugScreen
import app.ceres.reader.ui.SourceLoginScreen
import app.ceres.reader.ui.SourcesScreen
import app.ceres.reader.ui.TransferScreen
import app.ceres.reader.ui.reader.ReaderScreen
import app.ceres.reader.util.BookIdLink
import app.ceres.reader.util.ImportLink

class MainActivity : ComponentActivity() {

    /** Set by the reader to turn pages with volume / page keys. */
    var keyHandler: ((KeyEvent) -> Boolean)? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (keyHandler?.invoke(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    private var importLink by mutableStateOf<ImportLink?>(null)
    private var sharedBookId by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLink(intent)
    }

    private fun handleLink(intent: Intent?) {
        val data = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            else -> null
        } ?: return
        val link = ImportLink.parse(data)
        val bookId = if (link == null) BookIdLink.parse(data) else null
        when {
            bookId != null -> sharedBookId = bookId
            link == null -> Toast.makeText(this, "无法识别的导入链接", Toast.LENGTH_SHORT).show()
            !link.isBookSource -> Toast.makeText(this, "暂不支持导入 ${link.type}", Toast.LENGTH_SHORT).show()
            else -> importLink = link
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleLink(intent)
        setContent {
            val settings by AppGraph.settings.reader.collectAsState()
            CeresTheme(invert = settings.invertColors) {
                val palette = LocalPalette.current
                SideEffect {
                    val window = window
                    val paper = palette.paper.toArgb()
                    window.statusBarColor = paper
                    window.navigationBarColor = paper
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !settings.invertColors
                        isAppearanceLightNavigationBars = !settings.invertColors
                    }
                }
                importLink?.let { link ->
                    ImportLinkDialog(link) { importLink = null }
                }
                val nav = rememberNavController()
                fun reader(url: String, index: Int? = null) =
                    nav.navigate("reader/${Uri.encode(url)}?index=${index ?: -1}")

                NavHost(
                    navController = nav,
                    startDestination = "desk",
                    enterTransition = { EnterTransition.None },
                    exitTransition = { ExitTransition.None },
                    popEnterTransition = { EnterTransition.None },
                    popExitTransition = { ExitTransition.None },
                ) {
                    composable("desk") {
                        DeskScreen(
                            openReader = { reader(it.bookUrl) },
                            openShelves = { putId ->
                                if (putId == null) nav.navigate("shelves")
                                else nav.navigate("shelves?put=${Uri.encode(putId)}")
                            },
                            openSearch = { nav.navigate("search") },
                            openExplore = { nav.navigate("explore") },
                            openSources = { nav.navigate("sources") },
                            openSettings = { nav.navigate("settings") },
                        )
                    }
                    composable(
                        "shelves?put={put}",
                        arguments = listOf(navArgument("put") { type = NavType.StringType; nullable = true; defaultValue = null }),
                    ) { entry ->
                        val put = entry.arguments?.getString("put")
                        ShelvesScreen(
                            putBookId = put,
                            onBack = { nav.popBackStack() },
                            openShelf = { nav.navigate("shelf/${Uri.encode(it)}") },
                            openReader = { reader(it.bookUrl) },
                            openDetail = { nav.navigate("detail/${Uri.encode(it.bookUrl)}") },
                        )
                    }
                    composable("shelves") {
                        ShelvesScreen(
                            putBookId = null,
                            onBack = { nav.popBackStack() },
                            openShelf = { nav.navigate("shelf/${Uri.encode(it)}") },
                            openReader = { reader(it.bookUrl) },
                            openDetail = { nav.navigate("detail/${Uri.encode(it.bookUrl)}") },
                        )
                    }
                    composable("shelf/{id}") { entry ->
                        val id = entry.arguments?.getString("id").orEmpty()
                        ShelfBooksScreen(
                            shelfId = id,
                            onBack = { nav.popBackStack() },
                            openReader = { reader(it.bookUrl) },
                            openDetail = { nav.navigate("detail/${Uri.encode(it.bookUrl)}") },
                            openShelvesForMove = { bookId ->
                                nav.navigate("shelves?put=${Uri.encode(bookId)}")
                            },
                        )
                    }
                    composable("explore") {
                        ExploreScreen(
                            onBack = { nav.popBackStack() },
                            openDetail = { url -> nav.navigate("detail/${Uri.encode(url)}") },
                        )
                    }
                    composable("search") {
                        SearchScreen(
                            onBack = { nav.popBackStack() },
                            openDetail = { url -> nav.navigate("detail/${Uri.encode(url)}") },
                        )
                    }
                    composable("detail/{url}") { entry ->
                        val url = entry.arguments?.getString("url").orEmpty()
                        DetailScreen(
                            url,
                            onBack = { nav.popBackStack() },
                            openReader = { reader(url, it) },
                            openShelvesForPut = { nav.navigate("shelves?put=${Uri.encode(url)}") },
                        )
                    }
                    composable(
                        "reader/{url}?index={index}",
                        arguments = listOf(navArgument("index") { type = NavType.IntType; defaultValue = -1 }),
                    ) { entry ->
                        val url = entry.arguments?.getString("url").orEmpty()
                        val index = entry.arguments?.getInt("index")?.takeIf { it >= 0 }
                        ReaderScreen(url, index, onBack = {
                            nav.popBackStack("desk", inclusive = false)
                        })
                    }
                    composable("sources") {
                        SourcesScreen(
                            onBack = { nav.popBackStack() },
                            openDebug = { nav.navigate("debug/${Uri.encode(it)}") },
                            openLogin = { nav.navigate("login/${Uri.encode(it)}") },
                        )
                    }
                    composable("login/{url}") { entry ->
                        SourceLoginScreen(entry.arguments?.getString("url").orEmpty(), onBack = { nav.popBackStack() })
                    }
                    composable("debug/{url}") { entry ->
                        SourceDebugScreen(entry.arguments?.getString("url").orEmpty(), onBack = { nav.popBackStack() })
                    }
                    composable("settings") {
                        SettingsScreen(onBack = { nav.popBackStack() }, openTransfer = { nav.navigate("transfer") })
                    }
                    composable("transfer") { TransferScreen(onBack = { nav.popBackStack() }) }
                }
                sharedBookId?.let { id ->
                    LaunchedEffect(id) {
                        val ctx = this@MainActivity
                        Toast.makeText(ctx, "正在导入番茄书籍 $id…", Toast.LENGTH_SHORT).show()
                        runCatching { AppGraph.books.importFanqie(id) }
                            .onSuccess {
                                Toast.makeText(ctx, "已加入《${it.name}》", Toast.LENGTH_SHORT).show()
                                reader(it.bookUrl)
                            }
                            .onFailure { Toast.makeText(ctx, "导入失败：${it.message}", Toast.LENGTH_LONG).show() }
                        sharedBookId = null
                    }
                }
            }
        }
    }
}

package com.evolute.evodeck.ui.files

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.fs.RootFs
import com.evolute.evodeck.ui.home.LineIcon
import com.evolute.evodeck.ui.home.LineIcons
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoAccentSoft
import com.evolute.evodeck.ui.theme.EvoBgGradient
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoIcon
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOnAccent
import com.evolute.evodeck.ui.theme.EvoTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Встроенный файловый менеджер для флешки и внутренней памяти.
 *
 * Системный `ACTION_OPEN_DOCUMENT` на этой прошивке открывает альбом/галерею, а
 * DocumentsUI может отсутствовать вовсе. Поэтому список папок читает [RootFs] через
 * root-shell ADB, без MANAGE_EXTERNAL_STORAGE и MediaStore.
 *
 * Режимы:
 *  - [MODE_PICK_APK] — выбрать `.apk` (для установки), фильтр «Только APK» включён;
 *  - [MODE_PICK_DIR] — выбрать каталог (кнопка внизу), файлы не выбираются;
 *  - [MODE_BROWSE]  — просто посмотреть файлы и вернуть путь.
 *
 * Результат: `RESULT_OK` + [EXTRA_PATH] (файл или каталог).
 */
class FilesActivity : ComponentActivity() {

    /** Счётчик hot-plug событий: Compose перечитывает корни и текущий каталог. */
    private val mediaEvents = MutableStateFlow(0)

    private val mediaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            mediaEvents.value = mediaEvents.value + 1
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_BROWSE
        val start = intent.getStringExtra(EXTRA_START)
        setContent {
            EvoTheme {
                val hotplug by mediaEvents.collectAsState()
                FilesScreen(
                    mode = mode,
                    start = start,
                    hotplug = hotplug,
                    onPick = { path -> finishWith(path) },
                    onClose = { finish() }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // ACTION_MEDIA_* разрешены как исключение из запрета неявных broadcast.
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addDataScheme("file")
        }
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mediaReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(mediaReceiver, filter)
            }
        }
        // Пока экран был в фоне, флешку могли вынуть/вставить: перечитываем.
        mediaEvents.value = mediaEvents.value + 1
    }

    override fun onStop() {
        runCatching { unregisterReceiver(mediaReceiver) }
        super.onStop()
    }

    private fun finishWith(path: String) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_PATH, path))
        finish()
    }

    companion object {
        const val MODE_PICK_APK = "pick_apk"
        const val MODE_PICK_DIR = "pick_dir"
        const val MODE_BROWSE = "browse"

        const val EXTRA_MODE = "mode"
        const val EXTRA_START = "start"
        const val EXTRA_PATH = "path"

        /** Intent для запуска экрана: [start] — необязательный стартовый каталог. */
        fun intent(ctx: Context, mode: String, start: String? = null): Intent =
            Intent(ctx, FilesActivity::class.java)
                .putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_START, start)
    }
}

/** Стартовый каталог: явный [start], иначе Download для APK и корень памяти для остальных. */
private fun initialDir(mode: String, start: String?): String {
    start?.let { p -> RootFs.normalize(p)?.let { return it } }
    if (mode == FilesActivity.MODE_PICK_APK) {
        RootFs.normalize("${RootFs.INTERNAL}/Download")?.let { return it }
    }
    return RootFs.INTERNAL
}

/** Родительский каталог, если он в допустимых пределах (выше корня накопителя не уходим). */
private fun parentOf(curDir: String, rootPath: String?): String? {
    if (rootPath != null && curDir == rootPath) return null
    if (curDir == RootFs.INTERNAL) return null
    val parent = curDir.substringBeforeLast('/')
    if (parent.isEmpty()) return null
    val withinRoot = when {
        rootPath != null -> parent.startsWith(rootPath)
        else -> parent.startsWith("/storage/") || parent.startsWith("/mnt/media_rw/") || parent == "/sdcard"
    }
    return if (withinRoot) parent else null
}

@Composable
private fun FilesScreen(
    mode: String,
    start: String?,
    hotplug: Int,
    onPick: (String) -> Unit,
    onClose: () -> Unit
) {
    val ctx = LocalContext.current
    val adbShell = remember { AdbShell(ctx) }
    var adb by remember { mutableStateOf<Adb?>(null) }

    var roots by remember { mutableStateOf<List<RootFs.Root>>(emptyList()) }
    var curDir by remember { mutableStateOf(initialDir(mode, start)) }
    var entries by remember { mutableStateOf<List<RootFs.Entry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var apkOnly by remember { mutableStateOf(mode == FilesActivity.MODE_PICK_APK) }
    var reload by remember { mutableStateOf(0) }
    var navigated by remember { mutableStateOf(false) }

    // Подключение ADB: один раз на экран, заново — только если соединение умерло.
    // Mutex: два LaunchedEffect (корни и каталог) не должны поднимать DoIP дважды.
    val adbLock = remember { Mutex() }
    suspend fun ensureAdb(): Adb = adbLock.withLock {
        val current = adb
        if (current != null && withContext(Dispatchers.IO) { runCatching { current.alive() }.getOrDefault(false) }) {
            return@withLock current
        }
        // Мёртвое соединение закрываем, чтобы не копить сокеты при реконнекте.
        runCatching { current?.close() }
        val fresh = withContext(Dispatchers.IO) {
            try {
                adbShell.ensureAdb()
            } catch (t: Throwable) {
                throw RootFs.FsError.AdbDown("ADB недоступен: ${t.message ?: "нет связи"}")
            }
        }
        adb = fresh
        fresh
    }

    DisposableEffect(Unit) {
        onDispose { runCatching { adb?.close() } }
    }

    fun open(path: String) {
        val norm = RootFs.normalize(path) ?: return
        navigated = true
        curDir = norm
    }

    // Корни: при открытии и при подключении/отключении флешки.
    LaunchedEffect(hotplug, reload) {
        try {
            val a = ensureAdb()
            roots = withContext(Dispatchers.IO) { RootFs.roots(a) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Причина уже видна в ошибке загрузки каталога ниже.
        }
    }

    // Содержимое текущего каталога.
    LaunchedEffect(curDir, hotplug, reload) {
        loading = true
        error = null
        try {
            val a = ensureAdb()
            entries = withContext(Dispatchers.IO) { RootFs.list(a, curDir) }
            loading = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // На этой прошивке /Download может отсутствовать — сразу уходим в корень.
            if (e is RootFs.FsError.NotFound && !navigated && curDir != RootFs.INTERNAL) {
                curDir = RootFs.INTERNAL
            } else {
                entries = emptyList()
                error = e.message ?: "Ошибка чтения каталога"
                loading = false
            }
        }
    }

    // Флешку вынули, пока мы в её папке: уходим во внутреннюю память.
    LaunchedEffect(roots, curDir) {
        if (roots.isNotEmpty() &&
            roots.none { curDir == it.path || curDir.startsWith(it.path + "/") }
        ) {
            navigated = false
            curDir = RootFs.INTERNAL
        }
    }

    val curRoot = roots.firstOrNull { curDir == it.path || curDir.startsWith(it.path + "/") }
    val upTarget = parentOf(curDir, curRoot?.path)
    BackHandler { if (upTarget != null) open(upTarget) else onClose() }

    val visible = remember(entries, apkOnly) {
        if (apkOnly) entries.filter { it.dir || it.name.endsWith(".apk", ignoreCase = true) } else entries
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(EvoBgGradient)
            .padding(start = 24.dp, top = 18.dp, end = 24.dp, bottom = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text("Файлы", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                Text(modeHint(mode), fontSize = 12.sp, color = EvoMuted)
            }
            Spacer(Modifier.weight(1f))
            FilesButton("Назад", onClick = onClose)
        }

        Spacer(Modifier.height(12.dp))

        // Накопители: внутренняя память и флешки.
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (r in roots) {
                val selected = curDir == r.path || curDir.startsWith(r.path + "/")
                Chip(if (r.removable) r.label else RootFs.INTERNAL_LABEL, selected) { open(r.path) }
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            FilesButton("Вверх", icon = LineIcons.up, enabled = upTarget != null) {
                upTarget?.let { open(it) }
            }
            Spacer(Modifier.width(10.dp))
            Row(
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val rootLabel = curRoot?.label ?: RootFs.INTERNAL_LABEL
                val rootPath = curRoot?.path ?: ""
                val rel = if (rootPath.isNotEmpty() && curDir.length > rootPath.length) {
                    curDir.substring(rootPath.length).trim('/')
                } else ""
                val segs = if (rel.isEmpty()) emptyList() else rel.split('/')
                Crumb(rootLabel, selected = segs.isEmpty()) {
                    if (rootPath.isNotEmpty()) open(rootPath)
                }
                var acc = rootPath
                for ((i, seg) in segs.withIndex()) {
                    LineIcon(LineIcons.chevronRight, EvoMuted, 16.dp, Modifier.padding(horizontal = 2.dp))
                    acc = "$acc/$seg"
                    val target = acc
                    Crumb(seg, selected = i == segs.lastIndex) { open(target) }
                }
            }
            Spacer(Modifier.width(10.dp))
            Chip("Только APK", apkOnly) { apkOnly = true }
            Spacer(Modifier.width(8.dp))
            Chip("Все файлы", !apkOnly) { apkOnly = false }
        }

        Spacer(Modifier.height(12.dp))

        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when {
                loading -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = EvoAccent
                )

                error != null -> Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(error!!, fontSize = 15.sp, color = EvoDanger)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilesButton("Повторить", primary = true) { reload += 1 }
                        if (curDir != RootFs.INTERNAL) {
                            FilesButton("Внутренняя память") { open(RootFs.INTERNAL) }
                        }
                    }
                }

                visible.isEmpty() -> Text(
                    if (entries.isNotEmpty() && apkOnly) "Нет файлов .apk — включите «Все файлы»" else "Пусто",
                    fontSize = 15.sp,
                    color = EvoMuted,
                    modifier = Modifier.align(Alignment.Center)
                )

                else -> LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 8.dp)
                ) {
                    if (entries.size >= 5000) {
                        item {
                            Text(
                                "Показаны первые 5000 — уточните папку",
                                fontSize = 13.sp,
                                color = EvoMuted
                            )
                        }
                    }
                    items(visible, key = { it.path }) { e ->
                        EntryRow(e) {
                            when {
                                e.dir -> open(e.path)
                                mode == FilesActivity.MODE_PICK_APK &&
                                    e.name.endsWith(".apk", ignoreCase = true) -> onPick(e.path)
                                mode == FilesActivity.MODE_PICK_APK ->
                                    Toast.makeText(ctx, "Нужен файл .apk", Toast.LENGTH_SHORT).show()
                                mode == FilesActivity.MODE_PICK_DIR ->
                                    Toast.makeText(ctx, "Выберите папку кнопкой внизу", Toast.LENGTH_SHORT).show()
                                else -> onPick(e.path)
                            }
                        }
                    }
                }
            }
        }

        if (mode == FilesActivity.MODE_PICK_DIR || mode == FilesActivity.MODE_BROWSE) {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    curDir,
                    fontSize = 12.sp,
                    color = EvoMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(12.dp))
                FilesButton(
                    if (mode == FilesActivity.MODE_PICK_DIR) "Выбрать эту папку" else "Выбрать этот путь",
                    primary = true,
                    enabled = !loading && error == null
                ) { onPick(curDir) }
            }
        }
    }
}

private fun modeHint(mode: String): String = when (mode) {
    FilesActivity.MODE_PICK_APK -> "Выберите APK · показываем только .apk"
    FilesActivity.MODE_PICK_DIR -> "Выберите папку"
    else -> "Просмотр файлов"
}

@Composable
private fun EntryRow(entry: RootFs.Entry, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(60.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(EvoCard)
            .border(1.dp, EvoLine, RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LineIcon(if (entry.dir) LineIcons.folder else LineIcons.file, if (entry.dir) EvoAccent else EvoMuted, 24.dp)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                entry.name,
                fontSize = 16.sp,
                color = EvoFg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                if (entry.dir) "папка" else fmtDate(entry.mtimeSec),
                fontSize = 12.sp,
                color = EvoMuted
            )
        }
        if (!entry.dir) {
            Spacer(Modifier.width(12.dp))
            Text(fmtSize(entry.size), fontSize = 13.sp, color = EvoMuted)
        }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(if (selected) EvoAccentSoft else EvoCard)
            .border(1.dp, if (selected) EvoAccent else EvoLine, RoundedCornerShape(22.dp))
            .clickable { onClick() }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) EvoFg else EvoMuted
        )
    }
}

@Composable
private fun Crumb(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text,
        fontSize = 14.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        color = if (selected) EvoFg else EvoAccent,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.clickable { onClick() }
    )
}

/** Кнопка в стиле EvoTheme: 46 dp, скругление 12 dp, без анимаций. */
@Composable
private fun FilesButton(
    text: String,
    icon: EvoIcon? = null,
    primary: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val bg = if (primary && enabled) EvoAccent else EvoCard
    val fg = when {
        !enabled -> EvoMuted
        primary -> EvoOnAccent
        else -> EvoFg
    }
    Box(
        modifier = Modifier
            .height(46.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, if (primary && enabled) Color.Transparent else EvoLine, RoundedCornerShape(12.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                LineIcon(icon, fg, 18.dp)
                Spacer(Modifier.width(8.dp))
            }
            Text(text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = fg)
        }
    }
}

private val DATE_FMT = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.ROOT)

private fun fmtDate(sec: Long): String =
    if (sec <= 0L) "—" else DATE_FMT.format(java.util.Date(sec * 1000L))

private fun fmtSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes Б"
    bytes < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f КБ", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format(Locale.ROOT, "%.1f МБ", bytes / (1024.0 * 1024.0))
    else -> String.format(Locale.ROOT, "%.2f ГБ", bytes / (1024.0 * 1024.0 * 1024.0))
}

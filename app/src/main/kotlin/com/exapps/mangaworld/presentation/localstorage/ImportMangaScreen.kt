package com.exapps.mangaworld.presentation.localstorage
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import coil3.compose.AsyncImage
import com.exapps.mangaworld.core.data.download.DownloadQueueManager
import com.exapps.mangaworld.core.data.local.entity.DownloadedMangaEntity
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import com.exapps.mangaworld.presentation.theme.semanticColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipInputStream

data class ImportedChapter(
    val number: Float,
    val fileName: String,
    val pageCount: Int = 0
)

data class ImportProgress(
    val totalChapters: Int = 0,
    val processedChapters: Int = 0,
    val currentChapter: String = "",
    val isComplete: Boolean = false,
    val error: String? = null
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportMangaScreen(
    onBack: () -> Unit,
    onImportComplete: () -> Unit,
    viewModel: ImportMangaViewModel = hiltViewModel()
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val enterMangaNameMessage = stringResource(R.string.enter_manga_name)
    val chooseMangaFolderMessage = stringResource(R.string.choose_manga_folder)
    val noChaptersFoundMessage = stringResource(R.string.no_chapters_found)
    var mangaName by remember { mutableStateOf("") }
    var mangaDescription by remember { mutableStateOf("") }
    var mangaGenres by remember { mutableStateOf("") }
    var coverUri by remember { mutableStateOf<Uri?>(null) }
    var folderUri by remember { mutableStateOf<Uri?>(null) }
    var folderName by remember { mutableStateOf("") }
    var chapters by remember { mutableStateOf<List<ImportedChapter>>(emptyList()) }
    var importProgress by remember { mutableStateOf<ImportProgress?>(null) }
    var isProcessing by remember { mutableStateOf(false) }

    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        coverUri = uri
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            folderUri = it
            folderName = getFolderDisplayName(context, it)
            scope.launch {
                chapters = scanFolderForChapters(context, it)
            }
        }
    }

    Scaffold(
        containerColor = MangaColors.Background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.import_external_manga), color = MangaColors.OnSurface) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(vertical = 16.dp)
        ) {
            // Folder selection
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MangaColors.Surface),
                    shape = RoundedCornerShape(MangaCorner.xxxl)
                ) {
                    Column(
                        modifier = Modifier.padding(Spacing.xl),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(stringResource(R.string.manga_folder), style = MaterialTheme.typography.titleMedium,
                            color = MangaColors.OnSurface, fontWeight = FontWeight.Bold)
                        Text(stringResource(R.string.choose_manga_folder_desc),
                            style = MaterialTheme.typography.bodySmall, color = MangaColors.OnSurfaceVariant)

                        OutlinedButton(
                            onClick = { folderPicker.launch(null) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Filled.FolderOpen, null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (folderName.isNotBlank()) folderName else stringResource(R.string.choose_folder))
                        }

                        if (chapters.isNotEmpty()) {
                            Text(stringResource(R.string.fmt_069, chapters.size),
                                style = MaterialTheme.typography.bodySmall, color = MangaColors.Cyan)
                            LazyColumn(
                                modifier = Modifier.heightIn(max = 200.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                items(chapters) { chapter ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(MangaColors.SurfaceContainer, RoundedCornerShape(MangaCorner.md))
                                            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Filled.Article, null,
                                            modifier = Modifier.size(16.dp), tint = MangaColors.Primary)
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.fmt_055, chapter.number.toInt(), chapter.fileName),
                                            style = MaterialTheme.typography.bodySmall, color = MangaColors.OnSurface)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Cover selection
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MangaColors.Surface),
                    shape = RoundedCornerShape(MangaCorner.xxxl)
                ) {
                    Column(
                        modifier = Modifier.padding(Spacing.xl),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(stringResource(R.string.manga_cover), style = MaterialTheme.typography.titleMedium,
                            color = MangaColors.OnSurface, fontWeight = FontWeight.Bold)

                        OutlinedButton(
                            onClick = { coverPicker.launch("image/*") },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Filled.Image, null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.choose_cover_image))
                        }

                        coverUri?.let { uri ->
                            AsyncImage(
                                model = uri,
                                contentDescription = stringResource(R.string.cover),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(200.dp)
                                    .clip(RoundedCornerShape(MangaCorner.xl)),
                                contentScale = ContentScale.Crop
                            )
                        }
                    }
                }
            }

            // Manga metadata
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MangaColors.Surface),
                    shape = RoundedCornerShape(MangaCorner.xxxl)
                ) {
                    Column(
                        modifier = Modifier.padding(Spacing.xl),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(stringResource(R.string.manga_info), style = MaterialTheme.typography.titleMedium,
                            color = MangaColors.OnSurface, fontWeight = FontWeight.Bold)

                        OutlinedTextField(
                            value = mangaName,
                            onValueChange = { mangaName = it },
                            label = { Text(stringResource(R.string.manga_name_required)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )

                        OutlinedTextField(
                            value = mangaDescription,
                            onValueChange = { mangaDescription = it },
                            label = { Text(stringResource(R.string.description)) },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 3
                        )

                        OutlinedTextField(
                            value = mangaGenres,
                            onValueChange = { mangaGenres = it },
                            label = { Text(stringResource(R.string.str_140)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                    }
                }
            }

            // Import progress
            importProgress?.let { progress ->
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MangaColors.Surface),
                        shape = RoundedCornerShape(MangaCorner.xxxl)
                    ) {
                        Column(
                            modifier = Modifier.padding(Spacing.xl),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (progress.error != null) {
                                Text(stringResource(R.string.fmt_073, progress.error), color = semanticColors().statusError,
                                    style = MaterialTheme.typography.bodySmall)
                            } else if (progress.isComplete) {
                                Text(stringResource(R.string.str_239), color = MangaColors.Cyan,
                                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    onClick = {
                                        onImportComplete()
                                        onBack()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(stringResource(R.string.ok))
                                }
                            } else {
                                LinearProgressIndicator(
                                    progress = {
                                        if (progress.totalChapters > 0)
                                            progress.processedChapters.toFloat() / progress.totalChapters
                                        else 0f
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text(stringResource(R.string.fmt_072, progress.processedChapters, progress.totalChapters),
                                    style = MaterialTheme.typography.bodySmall, color = MangaColors.OnSurfaceVariant)
                                if (progress.currentChapter.isNotBlank()) {
                                    Text(stringResource(R.string.fmt_060, progress.currentChapter),
                                        style = MaterialTheme.typography.labelSmall, color = MangaColors.Muted)
                                }
                            }
                        }
                    }
                }
            }

            // Import button
            item {
                Button(
                    onClick = {
                        if (mangaName.isBlank()) {
                            Toast.makeText(context, enterMangaNameMessage, Toast.LENGTH_SHORT).show()
                            return@Button
                        }
                        if (folderUri == null) {
                            Toast.makeText(context, chooseMangaFolderMessage, Toast.LENGTH_SHORT).show()
                            return@Button
                        }
                        if (chapters.isEmpty()) {
                            Toast.makeText(context, noChaptersFoundMessage, Toast.LENGTH_SHORT).show()
                            return@Button
                        }
                        isProcessing = true
                        scope.launch {
                            val entity = importManga(
                                context = context,
                                folderUri = folderUri!!,
                                coverUri = coverUri,
                                mangaName = mangaName,
                                description = mangaDescription,
                                genres = mangaGenres.split(",").map { it.trim() }.filter { it.isNotBlank() },
                                chapters = chapters,
                                onProgress = { importProgress = it },
                                // DB-07: import metadata writer stamps the owner uid.
                                stampOwner = { dir -> viewModel.stampCurrentOwnerUid(dir) }
                            )
                            // Persist to Room DB so LocalStorageScreen can display it
                            if (entity != null) {
                                viewModel.upsertImportedManga(entity)
                            }
                            isProcessing = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isProcessing && mangaName.isNotBlank() && folderUri != null && chapters.isNotEmpty()
                ) {
                    if (isProcessing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MangaColors.OnSurface
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.import_manga))
                }
            }

            item { Spacer(Modifier.height(80.dp)) }
        }
    }
}

private fun getFolderDisplayName(context: Context, uri: Uri): String {
    return try {
        val doc = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, uri)
        doc?.name?.takeIf { it.isNotBlank() } ?: run {
            val treeDocId = android.provider.DocumentsContract.getTreeDocumentId(uri)
            treeDocId.substringAfterLast('/').takeIf { it.isNotBlank() } ?: context.getString(R.string.folder)
        }
    } catch (_: Exception) {
        context.getString(R.string.folder)
    }
}

/**
 * Fallback: parse the display name from the tree document ID embedded in the URI.
 * Tree URI format: content://.../tree/primary%3ADownload%2FOmniFetch
 * DocumentsContract.getTreeDocumentId() decodes this to "primary:Download/OmniFetch"
 * → we take the last path segment.
 */
@Composable
private fun extractDisplayNameFromTreeId(uri: Uri): String {
    val fallback = stringResource(R.string.folder)
    return try {
        val treeDocId = android.provider.DocumentsContract.getTreeDocumentId(uri)
        treeDocId.substringAfterLast('/').takeIf { it.isNotBlank() } ?: fallback
    } catch (_: Exception) {
        fallback
    }
}

private suspend fun scanFolderForChapters(context: Context, folderUri: Uri): List<ImportedChapter> {
    return withContext(Dispatchers.IO) {
        val chapters = mutableListOf<ImportedChapter>()

        val doc = try {
            androidx.documentfile.provider.DocumentFile.fromTreeUri(context, folderUri)
        } catch (_: Exception) {
            null
        }

        if (doc == null || !doc.exists() || !doc.isDirectory) {
            return@withContext chapters
        }

        val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif")
        // RAR stays LISTED so the user sees the chapter, but importManga
        // rejects it explicitly (ZipInputStream cannot read RAR) instead
        // of failing obscurely mid-extraction.
        val archiveExtensions = setOf("zip", "cbz", "rar")

        doc.listFiles().forEach { file ->
            val name = file.name ?: "unknown"
            val chapterNumber = name.let { fileName ->
                fileName.replace(Regex("[^0-9.]"), "").split(".").firstOrNull()?.toFloatOrNull()
            } ?: (chapters.size + 1).toFloat()

            when {
                // Archive file → single chapter
                file.isFile && name.substringAfterLast('.', "").lowercase() in archiveExtensions -> {
                    chapters.add(ImportedChapter(number = chapterNumber, fileName = name))
                }
                // Directory containing images → single chapter
                file.isDirectory -> {
                    val hasImages = file.listFiles()?.any {
                        it.name?.substringAfterLast('.', "")?.lowercase() in imageExtensions
                    } == true
                    if (hasImages) {
                        chapters.add(ImportedChapter(number = chapterNumber, fileName = name))
                    }
                }
            }
        }

        chapters.sortedBy { it.number }
    }
}

/**
 * NET-11 (Slice A2): stable token carried by the download engine's
 * InsufficientStorageException (core.data.download) — matched by message so
 * this screen needs no new core.data import (census). Mirrors
 * ChapterDownloadWorker.ERROR_INSUFFICIENT_STORAGE.
 */
private const val INSUFFICIENT_STORAGE_TOKEN = "insufficient_storage"

private suspend fun importManga(
    context: Context,
    folderUri: Uri,
    coverUri: Uri?,
    mangaName: String,
    description: String,
    genres: List<String>,
    chapters: List<ImportedChapter>,
    onProgress: (ImportProgress) -> Unit,
    stampOwner: (File) -> Unit
): DownloadedMangaEntity? {
    return withContext(Dispatchers.IO) {
        try {
            val downloadsDir = File(context.getExternalFilesDir(null), "downloads")
            // Unicode letters survive (Arabic titles must not all collapse to
            // imported____), and the timestamp suffix keeps repeats distinct.
            val idBase = mangaName.replace("[^\\p{L}\\p{Nd}]".toRegex(), "_")
                .trim('_')
                .take(40)
                .lowercase()
                .ifBlank { "manga" }
            val mangaId = "imported_${idBase}_${System.currentTimeMillis() % 100000}"
            val mangaDir = File(downloadsDir, mangaId)
            mangaDir.mkdirs()

            // DB-03 caps: user-picked covers/folders are copied through a
            // counting stream (never an unbounded copyTo) — per-image and
            // per-chapter bounds (the chapter bound mirrors the existing
            // ZIP total cap). A breach deletes the partial file; magic is
            // verified before anything counts as an image.
            val maxImageBytes = 25L * 1024L * 1024L
            val maxChapterBytes = 500L * 1024L * 1024L
            fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long): Long {
                // NET-11 (Slice A2): free-space floor at copy entry — below the
                // 500 MiB reserve this throws the typed InsufficientStorage-
                // Exception (via the manager facade; census), which the lanes
                // below rethrow by token to the outer catch's storage message
                // instead of stamping a partial chapter as imported.
                DownloadQueueManager.assertStorageReserve(mangaDir)
                val buf = ByteArray(32 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n == -1) break
                    total += n
                    if (total > maxBytes) return -1L
                    output.write(buf, 0, n)
                }
                return total
            }

            // Save cover image
            coverUri?.let { uri ->
                val coverFile = File(mangaDir, "cover.jpg")
                try {
                    val input = context.contentResolver.openInputStream(uri)
                    if (input != null) {
                        val copied = input.use { inp ->
                            FileOutputStream(coverFile).use { out ->
                                copyBounded(inp, out, maxImageBytes)
                            }
                        }
                        if (copied < 0L || !DownloadQueueManager.hasImageMagic(coverFile)) coverFile.delete()
                    }
                } catch (e: Exception) {
                    coverFile.delete()
                    // NET-11: a storage-floor failure aborts the whole import
                    // with its own message (outer catch), not a missing cover.
                    if (e.message == INSUFFICIENT_STORAGE_TOKEN) throw e
                }
            }

            val doc = try {
                androidx.documentfile.provider.DocumentFile.fromTreeUri(context, folderUri)
            } catch (_: Exception) { null }

            if (doc == null || !doc.exists() || !doc.isDirectory) {
                throw IllegalStateException(
                    context.getString(R.string.str_228)
                )
            }

            var processedCount = 0
            var failedChapters = 0
            // DB-15: only chapters whose `.completed` marker was actually
            // written count as downloaded — never an assumed total.
            var completedChapters = 0
            var rarRejected = 0

            val archiveExtensions = setOf("zip", "cbz", "rar")
            val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif")

            // Separate archives from image directories
            val archives = doc.listFiles().filter { file ->
                file.isFile && file.name?.substringAfterLast('.', "")?.lowercase() in archiveExtensions
            }
            val imageDirs = doc.listFiles().filter { file ->
                file.isDirectory && file.listFiles()?.any {
                    it.name?.substringAfterLast('.', "")?.lowercase() in imageExtensions
                } == true
            }

            val sortedEntries = archives + imageDirs
            sortedEntries.sortedBy { file ->
                file.name?.let { name ->
                    name.replace(Regex("[^0-9.]"), "").split(".").firstOrNull()?.toFloatOrNull()
                } ?: 0f
            }.forEach { entry ->
                processedCount++
                // Provider names are path segments: strip separators, reject "..".
                val chapterName = entry.name?.substringBeforeLast('.')
                    ?.replace('/', '_')?.replace('\\', '_')?.trim()
                    ?.take(60)
                    ?.takeIf { it.isNotBlank() && it != "." && it != ".." }
                    ?: "chapter_$processedCount"
                val chapterDir = File(mangaDir, chapterName)
                chapterDir.mkdirs()

                onProgress(ImportProgress(
                    totalChapters = chapters.size,
                    processedChapters = processedCount,
                    currentChapter = chapterName
                ))

                // Zip-slip guard: entry names must stay inside chapterDir.
                // DB-03: duplicate names within one chapter (duplicate ZIP
                // entries, or names that sanitise alike) are suffixed
                // (`_2`, `_3`, …) instead of overwriting each other, and a
                // null/blank name falls back to a caller-supplied UNIQUE
                // indexed name (directory lane) — never one shared "page"
                // file for every unnameable image. The ZIP lane passes no
                // fallback and keeps its fail-the-chapter strictness.
                val usedOutputNames = mutableSetOf<String>()
                fun safeOutput(name: String?, fallback: String? = null): File? {
                    val clean = name?.substringAfterLast('/')
                        ?.replace("\\", "_")?.trim()
                        ?.take(80)
                        ?.takeIf { it.isNotBlank() && it != "." && it != ".." }
                        ?: fallback ?: return null
                    val dot = clean.lastIndexOf('.')
                    val stem = if (dot > 0) clean.substring(0, dot) else clean
                    val ext = if (dot > 0) clean.substring(dot) else ""
                    var candidate = clean
                    var suffix = 2
                    while (candidate in usedOutputNames) {
                        candidate = "${stem}_$suffix$ext"
                        suffix++
                    }
                    val out = File(chapterDir, candidate).canonicalFile
                    if (!runCatching {
                            out.canonicalPath.startsWith(chapterDir.canonicalPath + File.separator)
                        }.getOrDefault(false)) return null
                    usedOutputNames += candidate
                    return out
                }
                var chapterFailed = false
                if (entry.isFile && entry.name?.lowercase()?.endsWith(".rar") == true) {
                    // DB-03 owner decision: RAR is REJECTED explicitly —
                    // ZipInputStream cannot read it, so the chapter fails
                    // here with a named reason (surfaced in the final
                    // progress error) instead of a corrupt-zip failure.
                    rarRejected++
                    chapterFailed = true
                } else if (entry.isFile) {
                    // Extract archive (ZIP format)
                    try {
                        val inputStream = context.contentResolver.openInputStream(entry.uri)
                        if (inputStream != null) {
                            ZipInputStream(inputStream).use { zip ->
                                var entry2 = zip.nextEntry
                                var extracted = 0
                                // U-36 zip-bomb caps (per archive): total extracted
                                // image bytes (maxChapterBytes, composed per entry
                                // with maxImageBytes in copyBounded above) and
                                // total entries are bounded so a hostile CBZ
                                // cannot fill the disk. On breach the chapter
                                // fails (no .completed mark) and any partial
                                // file is deleted.
                                val maxZipEntries = 5000
                                var entriesSeen = 0
                                var extractedBytes = 0L
                                while (entry2 != null && !chapterFailed) {
                                    entriesSeen++
                                    if (entriesSeen > maxZipEntries) {
                                        chapterFailed = true
                                        break
                                    }
                                    if (!entry2.isDirectory) {
                                        val ext = entry2.name?.substringAfterLast('.', "")?.lowercase() ?: ""
                                        if (ext in imageExtensions) {
                                            // Use original filename from archive
                                            val outputFile = safeOutput(entry2.name)
                                            if (outputFile == null) {
                                                chapterFailed = true
                                            } else {
                                                runCatching {
                                                    // DB-03: per-entry cap (25 MB)
                                                    // composed with the per-chapter
                                                    // total (500 MB) — a single huge
                                                    // entry can no longer hide under
                                                    // the aggregate cap alone.
                                                    val effectiveMax = minOf(
                                                        maxImageBytes,
                                                        maxChapterBytes - extractedBytes
                                                    )
                                                    val copied = FileOutputStream(outputFile).use { out ->
                                                        copyBounded(zip, out, effectiveMax)
                                                    }
                                                    if (copied < 0L || !DownloadQueueManager.hasImageMagic(outputFile)) {
                                                        outputFile.delete()
                                                        chapterFailed = true
                                                    } else {
                                                        extracted++
                                                        extractedBytes += copied
                                                    }
                                                }.onFailure {
                                                    outputFile.delete()
                                                    // NET-11: storage-floor propagates to the outer catch.
                                                    if (it.message == INSUFFICIENT_STORAGE_TOKEN) throw it
                                                    chapterFailed = true
                                                }
                                            }
                                        }
                                    }
                                    entry2 = zip.nextEntry
                                }
                                // .completed marks a READABLE chapter: no silent
                                // success stamps on corrupt/empty extracts.
                                // DB-15: count only real .completed chapters.
                                if (!chapterFailed && extracted > 0) {
                                    File(chapterDir, ".completed").createNewFile()
                                    completedChapters++
                                } else {
                                    chapterFailed = true
                                }
                            }
                        } else {
                            chapterFailed = true
                        }
                    } catch (e: Exception) {
                        // NET-11: storage-floor propagates to the outer catch.
                        if (e.message == INSUFFICIENT_STORAGE_TOKEN) throw e
                        chapterFailed = true
                    }
                } else if (entry.isDirectory) {
                    // Copy images from directory, preserving original names.
                    // DB-03: bounded counting copies (per-image + per-chapter
                    // caps), magic verified per file, a null stream is a
                    // FAILURE (never a silent no-op later stamped
                    // .completed), unnameable files get a unique indexed
                    // fallback (`page_<n>`), and partials are deleted.
                    val images = entry.listFiles()
                        ?.filter { it.name?.substringAfterLast('.', "")?.lowercase() in imageExtensions }
                        ?.sortedBy { it.name } ?: emptyList()
                    if (images.isEmpty()) chapterFailed = true
                    var copiedImages = 0
                    var chapterBytes = 0L
                    images.forEachIndexed { imageIndex, img ->
                        val outputFile = safeOutput(img.name, "page_${imageIndex + 1}")
                        if (outputFile == null) {
                            chapterFailed = true
                            return@forEachIndexed
                        }
                        try {
                            val input = context.contentResolver.openInputStream(img.uri)
                            if (input == null) {
                                chapterFailed = true
                            } else {
                                val copied = input.use { inp ->
                                    FileOutputStream(outputFile).use { out ->
                                        copyBounded(
                                            inp, out,
                                            minOf(maxImageBytes, maxChapterBytes - chapterBytes)
                                        )
                                    }
                                }
                                if (copied < 0L || !DownloadQueueManager.hasImageMagic(outputFile)) {
                                    outputFile.delete()
                                    chapterFailed = true
                                } else {
                                    copiedImages++
                                    chapterBytes += copied
                                }
                            }
                        } catch (e: Exception) {
                            outputFile.delete()
                            // NET-11: storage-floor propagates to the outer catch.
                            if (e.message == INSUFFICIENT_STORAGE_TOKEN) throw e
                            chapterFailed = true
                        }
                    }
                    // DB-15: .completed only over actually-copied images,
                    // and only such chapters count as downloaded.
                    if (!chapterFailed && copiedImages > 0) {
                        File(chapterDir, ".completed").createNewFile()
                        completedChapters++
                    } else {
                        chapterFailed = true
                    }
                } else {
                    // Neither file nor directory (vanished between scan and
                    // import): failed, never silently counted.
                    chapterFailed = true
                }
                if (chapterFailed) failedChapters++
            }

            // Failure reasons reach the user verbatim: the generic partial
            // count plus the explicit RAR rejection when present.
            val errorParts = mutableListOf<String>()
            if (failedChapters > 0) {
                errorParts += context.getString(R.string.import_partial_failed, failedChapters)
            }
            if (rarRejected > 0) {
                errorParts += context.getString(R.string.import_rar_unsupported, rarRejected)
            }
            val importError = errorParts.joinToString("\n").takeIf { it.isNotBlank() }
                ?: context.getString(R.string.unknown_error)

            // DB-15: an import with ZERO real .completed chapters persists
            // nothing — return null (the caller upserts only non-null
            // entities) and remove the orphan directory so no phantom
            // library row or stranded files survive.
            if (completedChapters == 0) {
                mangaDir.deleteRecursively()
                onProgress(ImportProgress(
                    totalChapters = chapters.size,
                    processedChapters = chapters.size,
                    isComplete = false,
                    error = importError
                ))
                return@withContext null
            }

            // Create manga metadata JSON
            val metadata = JSONObject().apply {
                put("id", mangaId)
                put("title", mangaName)
                put("description", description)
                put("genres", JSONArray(genres))
                put("sourceId", "imported")
                put("importedAt", System.currentTimeMillis())
                put("totalChapters", chapters.size)
                put("isImported", true)
            }
            File(mangaDir, "metadata.json").writeText(metadata.toString())
            // DB-07 (Slice A2): stamp the importing account into the sidecar.
            stampOwner(mangaDir)

            // Partial success is reported, not swallowed: empty/corrupt
            // chapters lack .completed and the count reaches the user.
            // isComplete is true only when every selected chapter landed.
            onProgress(ImportProgress(
                totalChapters = chapters.size,
                processedChapters = chapters.size,
                isComplete = failedChapters == 0 && completedChapters == chapters.size,
                error = errorParts.joinToString("\n").takeIf { it.isNotBlank() }
            ))

            // Return entity so caller can persist it to Room database.
            // DB-15: downloadedChapters is the REAL .completed count.
            val coverPath = File(mangaDir, "cover.jpg")
            DownloadedMangaEntity(
                mangaId = mangaId,
                slug = mangaId,
                title = mangaName,
                coverUrl = "",
                localCoverPath = coverPath.absolutePath.takeIf { coverPath.exists() },
                sourceId = "imported",
                totalChapters = chapters.size,
                downloadedChapters = completedChapters,
                genresJson = JSONArray(genres).toString(),
                description = description
            )
        } catch (e: Exception) {
            // NET-11: the storage-floor token renders its own message.
            val message = if (e.message == INSUFFICIENT_STORAGE_TOKEN) {
                context.getString(R.string.download_insufficient_storage)
            } else {
                context.getString(R.string.unknown_error)
            }
            onProgress(ImportProgress(error = message))
            null
        }
    }
}

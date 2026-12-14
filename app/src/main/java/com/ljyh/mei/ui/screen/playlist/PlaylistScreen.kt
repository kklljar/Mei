package com.ljyh.mei.ui.screen.playlist

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ListItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.media3.common.util.UnstableApi
import androidx.paging.filter
import androidx.paging.compose.collectAsLazyPagingItems
import com.ljyh.mei.constants.DownloadPathKey
import com.ljyh.mei.constants.DownloadQuality
import com.ljyh.mei.constants.DownloadQualityKey
import com.ljyh.mei.constants.UserIdKey
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.PlaylistDetail
import com.ljyh.mei.data.model.toMediaItem
import com.ljyh.mei.data.model.toMediaMetadata
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.playback.SongDownloadInfo
import com.ljyh.mei.playback.queue.ListQueue
import com.ljyh.mei.ui.component.DownloadConfirmDialog
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.local.LocalPlayerConnection
import com.ljyh.mei.ui.model.UiPlaylist
import com.ljyh.mei.ui.screen.Screen
import com.ljyh.mei.utils.DownloadManager
import com.ljyh.mei.utils.rememberEnumPreference
import com.ljyh.mei.utils.rememberPreference
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import timber.log.Timber

@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistScreen(
    id: Long,
    viewModel: PlaylistViewModel = hiltViewModel()
) {
    // 1. 初始化数据请求
    LaunchedEffect(key1 = id) {
        viewModel.getPlaylistDetail(id.toString())
    }

    val context = LocalContext.current
    val navController = LocalNavController.current
    val playerConnection = LocalPlayerConnection.current ?: return
    val scope = rememberCoroutineScope()

    // 2. 状态收集
    val userId by rememberPreference(UserIdKey, "")
    val playlistDetail by viewModel.playlistDetail.collectAsState()
    val removedTrackIds by viewModel.removedTrackIds.collectAsState()
    val subscriberState by viewModel.subscribePlaylist.collectAsState()
    val unSubscriberState by viewModel.unSubscribePlaylist.collectAsState()

    // 3. Paging 数据
    var isPlaylistSearchActive by remember { mutableStateOf(false) }
    var confirmDeletePlaylist by remember { mutableStateOf(false) }
    var deletingPlaylist by remember { mutableStateOf(false) }
    var showTransferPicker by remember { mutableStateOf(false) }
    var transferring by remember { mutableStateOf(false) }
    val myPlaylists by viewModel.playlist.collectAsState()
    LaunchedEffect(showTransferPicker) { if (showTransferPicker) viewModel.getAllMePlaylist() }
    if (showTransferPicker) {
        ModalBottomSheet(onDismissRequest = { if (!transferring) showTransferPicker = false }) {
            val sources = myPlaylists.filter { it.id != id.toString() }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().fillMaxHeight(0.6f).navigationBarsPadding()
            ) {
                item {
                    Text("选择来源歌单", style = androidx.compose.material3.MaterialTheme.typography.titleLarge, modifier = Modifier.padding(20.dp))
                }
                items(sources, key = { it.id }) { source ->
                    ListItem(
                        headlineContent = { Text(source.title) },
                        supportingContent = { Text("${source.count} 首歌曲") },
                        modifier = Modifier.clickable(enabled = !transferring) {
                            transferring = true
                            viewModel.transferPlaylistSongs(source.id, id.toString()) { result ->
                                transferring = false; showTransferPicker = false
                                val message = when (result.outcome) {
                                    PlaylistTransferOutcome.Transferred ->
                                        "已从“${source.title}”添加 ${result.added} 首歌曲"
                                    PlaylistTransferOutcome.Truncated ->
                                        "已添加 ${result.added}/${result.total} 首，其余歌曲无法获取"
                                    PlaylistTransferOutcome.Empty -> "该歌单没有可转移的歌曲"
                                    PlaylistTransferOutcome.Failed ->
                                        if (result.added > 0) "部分歌曲添加失败（已添加 ${result.added} 首）"
                                        else "转移失败，请检查网络后重试"
                                }
                                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                viewModel.getPlaylistDetail(id.toString())
                            }
                        }
                    )
                }
                if (sources.isEmpty()) item {
                    Text("没有其他可用的创建歌单", modifier = Modifier.padding(20.dp))
                }
            }
        }
    }
    if (confirmDeletePlaylist) {
        PlaylistDeleteConfirmDialog(
            deleting = deletingPlaylist,
            onDismiss = { if (!deletingPlaylist) confirmDeletePlaylist = false },
            onConfirm = {
                deletingPlaylist = true
                viewModel.deletePlaylist(id.toString()) { success ->
                    deletingPlaylist = false
                    confirmDeletePlaylist = false
                    if (success) navController.navigateUp()
                    else Toast.makeText(context, "删除歌单失败，请重试", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
    var playlistSearchQuery by remember { mutableStateOf("") }
    // Rebuilding this flow re-creates the paging source and refetches every page, so it only
    // depends on the playlist detail and the search query.
    val basePagingFlow = remember(id, playlistDetail, playlistSearchQuery) {
        viewModel.searchPlaylistTracks(playlistDetail, playlistSearchQuery)
    }
    // The removal filter is applied outside the cached paging data and the flow instance stays
    // stable, so deleting a song hides its row without rebuilding LazyPagingItems (no loading
    // flash, no scroll jump) and without refetching the pages.
    val pagingFlow = remember(basePagingFlow) {
        combine(basePagingFlow, snapshotFlow { removedTrackIds }) { pagingData, removed ->
            pagingData.filter { track -> track.id !in removed }
        }
    }
    val lazyPagingItems = pagingFlow.collectAsLazyPagingItems()

    // Download dialog state
    var showDownloadDialog by remember { mutableStateOf(false) }
    var pendingDownloadTracks by remember { mutableStateOf<List<MediaMetadata>>(emptyList()) }
    var isPreparingDownload by remember { mutableStateOf(false) }
    var isPreparingOrder by remember(id) { mutableStateOf(false) }
    var isSavingOrder by remember(id) { mutableStateOf(false) }
    var orderItems by remember(id) { mutableStateOf<List<PlaylistOrderItem>?>(null) }
    var confirmedOrder by remember(id) { mutableStateOf<List<PlaylistOrderItem>?>(null) }

    val (downloadPath) = rememberPreference(DownloadPathKey, DownloadManager.getDefaultDownloadPath())
    val (downloadQuality) = rememberEnumPreference(DownloadQualityKey, DownloadQuality.EXHIGH)

    // 4. 管理收藏状态 (乐观更新核心)
    // 默认 false，等待数据加载后同步
    var isSubscribed by remember { mutableStateOf(false) }

    // 当网络数据(playlistDetail)加载成功时，同步初始状态
    LaunchedEffect(playlistDetail) {
        if (playlistDetail is Resource.Success) {
            isSubscribed = (playlistDetail as Resource.Success).data.playlist.subscribed
        }
    }

    LaunchedEffect(subscriberState) {
        when(val result=subscriberState){
            is Resource.Success ->{
                if(result.data.code!=200){
                    isSubscribed = false // 回滚为未收藏
                    Toast.makeText(context, "收藏失败: 错误码:${result.data.code}", Toast.LENGTH_SHORT).show()
                }else{
                    Toast.makeText(context, "收藏成功", Toast.LENGTH_SHORT).show()

                }
                Timber.tag("PlaylistScreen").d(result.data.toString())
            }
            is Resource.Error->{
                isSubscribed = false // 回滚为未收藏
                Toast.makeText(context, "收藏失败: ${(subscriberState as Resource.Error).message}", Toast.LENGTH_SHORT).show()
            }
            else -> {}
        }
    }

    LaunchedEffect(unSubscriberState) {
        when(val result=unSubscriberState){
            is Resource.Success ->{
                Timber.tag("PlaylistScreen").d(result.data.toString())
                if(result.data.code!=200){
                    isSubscribed = true // 取消失败，恢复为已收藏
                    Toast.makeText(context, "取消收藏失败: 错误码:${result.data.code}", Toast.LENGTH_SHORT).show()
                }else{
                    Toast.makeText(context, "取消收藏成功", Toast.LENGTH_SHORT).show()
                }
            }
            is Resource.Error->{
                isSubscribed = true // 取消失败，恢复为已收藏
                Toast.makeText(context, "取消收藏失败: ${result.message}", Toast.LENGTH_SHORT).show()
            }
            else -> {}
        }
    }

    // 5. 构建 UI 模型 (移除副作用和内部状态修改)
    val uiData = remember(playlistDetail, userId, removedTrackIds) {
        if (playlistDetail is Resource.Success) {
            val data = (playlistDetail as Resource.Success).data.playlist
            val visibleTrackCount = (data.trackCount - removedTrackIds.size).coerceAtLeast(0)
            UiPlaylist(
                id = data.Id,
                title = data.name,
                count = visibleTrackCount,
                subscriberCount = data.subscribedCount,
                cover = data.coverImgUrl,
                coverList = data.tracks.take(6).map { it.al.picUrl },
                creatorName = data.creator.nickname,
                isCreator = data.creator.userId.toString() == userId,
                description = data.description,
                tracks = data.tracks
                    .map { it.toMediaMetadata() }
                    .filterNot { it.id in removedTrackIds },
                trackCount = visibleTrackCount,
                playCount = data.playCount,
                isSubscribed = data.subscribed // 注意：这里仅用于 UI 初始化，后续由 isSubscribed 状态变量控制
            )
        } else {
            UiPlaylist(
                id = 0L, title = "", cover = "", coverList = emptyList(), creatorName = "", tracks = emptyList(),
                count = 0, subscriberCount = 0, isCreator = false, description = "",
                trackCount = 0, playCount = 0, isSubscribed = false
            )
        }
    }

    // Removing a song is applied locally: the detail is not refetched and the paging flow is kept.
    LaunchedEffect(removedTrackIds) {
        val current = orderItems ?: return@LaunchedEffect
        val kept = current.filterNot { it.id in removedTrackIds }
        if (kept.size != current.size) orderItems = kept
        confirmedOrder = confirmedOrder?.filterNot { it.id in removedTrackIds }
    }

    LaunchedEffect(id, playlistDetail, userId) {
        if (uiData.isCreator && !isSavingOrder) {
            isPreparingOrder = true
            when (val result = viewModel.loadTracksForReorder(id)) {
                is Resource.Success -> {
                    confirmedOrder = result.data
                    orderItems = result.data
                }
                is Resource.Error -> {
                    orderItems = null
                    Toast.makeText(context, "排序准备失败：${result.message}", Toast.LENGTH_SHORT).show()
                }
                Resource.Loading -> Unit
            }
            isPreparingOrder = false
        } else if (!uiData.isCreator) {
            orderItems = null
            confirmedOrder = null
        }
    }

    // 6. 提取构建播放队列的逻辑 (避免重复代码)
    fun buildListQueue(startTrackId: Long? = null): ListQueue? {
        val detail = playlistDetail
        if (detail is Resource.Success) {
            val playlist = detail.data.playlist
            // 优化：在此处构建 map 可能会比较耗时，如果列表很大，建议放到 ViewModel 或 IO 线程处理
            // 但对于点击事件，直接处理通常也能接受
            val mediaItemsMap = playlist.tracks.associate {
                it.id.toString() to it.toMediaMetadata().toMediaItem()
            }.toMutableMap().apply {
                orderItems.orEmpty().forEach { item ->
                    put(item.id.toString(), item.track.toMediaItem())
                }
            }
            // 保持原始顺序
            val orderedIds = orderItems?.map(PlaylistOrderItem::id)
                ?: playlist.trackIds.map { it.id }.filterNot { it in removedTrackIds }
            val allPairs = orderedIds.mapNotNull { trackId ->
                val tid = trackId.toString()
                mediaItemsMap[tid]?.let { Pair(tid, it) }
            }

            return ListQueue(
                id = "playlist_${uiData.id}",
                title = uiData.title,
                items = allPairs,
                startIndex = startTrackId
                    ?.let { trackId -> allPairs.indexOfFirst { it.first == trackId.toString() } }
                    ?.takeIf { it >= 0 }
                    ?: 0
            )
        }
        return null
    }

    // 7. 下载处理逻辑
    fun doBulkDownload(allTracks: List<MediaMetadata>) {
        scope.launch {
            val songIds = allTracks.map { it.id.toString() }
            val result = viewModel.resolveSongUrls(songIds, downloadQuality.toMusicQuality())
            val urlMap = if (result is Resource.Success) {
                result.data.data.associate { it.id.toString() to (it.url to it.encodeType) }
            } else {
                emptyMap()
            }

            val downloadInfos = allTracks.mapNotNull { track ->
                val (url, encodeType) = urlMap[track.id.toString()] ?: return@mapNotNull null
                if (url != null) {
                    SongDownloadInfo(
                        songId = track.id.toString(),
                        url = url,
                        songTitle = track.title,
                        songArtist = track.artists.map { it.name },
                        songAlbum = track.album.title,
                        songCover = track.coverUrl,
                        duration = track.duration,
                        fileType = encodeType
                    )
                } else null
            }

            if (downloadInfos.isEmpty()) {
                Toast.makeText(context, "无法获取歌曲链接，请稍后重试", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val detail = playlistDetail
            val playlistName = if (detail is Resource.Success) {
                detail.data.playlist.name
            } else {
                "未分类"
            }

            DownloadManager.enqueue(
                context = context,
                songs = downloadInfos,
                playlistName = playlistName,
                playlistId = id.toString(),
                downloadPath = downloadPath
            )
            Toast.makeText(context, "已添加 ${downloadInfos.size} 首到下载队列", Toast.LENGTH_SHORT).show()
        }
    }

    fun handleDownload() {
        val detail = playlistDetail
        if (detail !is Resource.Success) return
        val playlist = detail.data.playlist

        if (playlist.trackCount > 500) {
            Toast.makeText(context, "暂不支持超过500首歌曲下载", Toast.LENGTH_SHORT).show()
            return
        }

        if (isPreparingDownload) return
        isPreparingDownload = true

        scope.launch {
            val allIds = playlist.trackIds
                .map { it.id }
                .filterNot { it in removedTrackIds }
            val knownTracks = playlist.tracks.associateBy { it.id }.toMutableMap()

            val missingIds = allIds.filter { it !in knownTracks }.map { it.toString() }
            if (missingIds.isNotEmpty()) {
                missingIds.chunked(200).forEach { chunk ->
                    try {
                        val details = viewModel.getSongDetails(chunk)
                        details.songs.forEach { track ->
                            knownTracks[track.id] = track
                        }
                    } catch (_: Exception) {}
                }
            }

            val allTracks = allIds.mapNotNull { id ->
                knownTracks[id]?.toMediaMetadata()
            }

            isPreparingDownload = false
            pendingDownloadTracks = allTracks
            showDownloadDialog = true
        }
    }

    fun handleTrackDownload(track: MediaMetadata) {
        pendingDownloadTracks = listOf(track)
        showDownloadDialog = true
    }

    if (showDownloadDialog) {
        DownloadConfirmDialog(
            currentQuality = downloadQuality,
            downloadPath = downloadPath,
            onDismiss = { showDownloadDialog = false },
            onConfirm = {
                showDownloadDialog = false
                doBulkDownload(pendingDownloadTracks)
            },
            onGoToSettings = {
                showDownloadDialog = false
                Screen.DownloadSettings.navigate(navController)
            },
            onGoToDownloadManage = {
                showDownloadDialog = false
                Screen.DownloadManage.navigate(navController)
            }
        )
    }

    // 8. UI 渲染
    if (playlistDetail is Resource.Error) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Error: ${(playlistDetail as Resource.Error).message}")
        }
    } else {
        CommonSongListScreen(
            uiData = uiData,
            onAddSong = { showTransferPicker = true },
            onEditPlaylist = { Toast.makeText(context, "编辑歌单暂不可用", Toast.LENGTH_SHORT).show() },
            onDeletePlaylist = { confirmDeletePlaylist = true },
            pagingItems = lazyPagingItems,
            isLoading = playlistDetail is Resource.Loading,

            // 收藏按钮逻辑
            headerActionIcon = if (isSubscribed) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
            headerActionLabel = if (isSubscribed) "取消收藏" else "收藏",
            onHeaderAction = {
                if(uiData.isCreator){
                    Toast.makeText(context, "不能收藏自己创建的歌单", Toast.LENGTH_SHORT).show()
                    return@CommonSongListScreen
                }
                // 乐观更新：立即改变 UI 状态
                val newState = !isSubscribed
                isSubscribed = newState

                // 发起网络请求
                if (newState) {
                    viewModel.subscribePlaylist(uiData.id.toString())
                } else {
                    viewModel.unsubscribePlaylist(uiData.id.toString())
                }
            },

            // 下载
            onDownload = { handleDownload() },
            onTrackDownload = { track -> handleTrackDownload(track) },

            // 播放全部
            onPlayAll = {
                buildListQueue()?.let { queue ->
                    playerConnection.playQueue(queue)
                }
            },

            // 点击单曲播放
            onTrackClick = { mediaMetadata, index ->
                playerConnection.onTrackClicked(
                    trackId = mediaMetadata.id.toString(),
                    buildQueue = { buildListQueue(mediaMetadata.id) }
                )
            },

            playlistSearchQuery = playlistSearchQuery,
            isPlaylistSearchActive = isPlaylistSearchActive,
            onPlaylistSearchQueryChange = { playlistSearchQuery = it },
            onPlaylistSearchActiveChange = { active ->
                isPlaylistSearchActive = active
                if (!active) playlistSearchQuery = ""
            },
            reorderItems = orderItems.takeIf { uiData.isCreator && !isPreparingOrder },
            reorderSaving = isSavingOrder,
            onMoveTrack = { from, to ->
                val current = orderItems
                if (!isSavingOrder && current != null && from in current.indices && to in current.indices) {
                    orderItems = current.toMutableList().apply { add(to, removeAt(from)) }
                }
            },
            onReorderFinished = {
                val snapshot = orderItems
                if (!isSavingOrder && snapshot != null &&
                    snapshot.map(PlaylistOrderItem::id) != confirmedOrder?.map(PlaylistOrderItem::id)) {
                    isSavingOrder = true
                    scope.launch {
                        when (val result = viewModel.saveTrackOrder(id, snapshot)) {
                            is Resource.Success -> {
                                if (result.data.code == 200) {
                                    confirmedOrder = snapshot
                                    Toast.makeText(context, "歌曲顺序已保存", Toast.LENGTH_SHORT).show()
                                } else {
                                    orderItems = confirmedOrder
                                    Toast.makeText(context, "排序保存失败（${result.data.code}），已恢复", Toast.LENGTH_SHORT).show()
                                }
                            }
                            is Resource.Error -> {
                                orderItems = confirmedOrder
                                Toast.makeText(context, "排序保存失败：${result.message}", Toast.LENGTH_SHORT).show()
                            }
                            Resource.Loading -> Unit
                        }
                        isSavingOrder = false
                    }
                }
            },
            onBack = { navController.popBackStack() }
        )
    }
}

/** Shared confirmation for deleting a playlist from the detail page and the library list. */
@Composable
fun PlaylistDeleteConfirmDialog(
    deleting: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        title = { Text("删除歌单？") },
        text = { Text("删除后无法恢复，确定要删除这个歌单吗？") },
        confirmButton = {
            TextButton(enabled = !deleting, onClick = onConfirm) {
                Text(if (deleting) "删除中…" else "删除")
            }
        },
        dismissButton = {
            TextButton(enabled = !deleting, onClick = onDismiss) { Text("取消") }
        },
    )
}

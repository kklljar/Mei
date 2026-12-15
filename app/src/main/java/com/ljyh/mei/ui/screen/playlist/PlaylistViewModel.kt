package com.ljyh.mei.ui.screen.playlist

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.ljyh.mei.AppContext
import com.ljyh.mei.constants.MusicQuality
import com.ljyh.mei.constants.UserIdKey
import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.PlaylistDetail
import com.ljyh.mei.data.model.Tracks
import com.ljyh.mei.data.model.api.BaseMessageResponse
import com.ljyh.mei.data.model.api.BaseResponse
import com.ljyh.mei.data.model.api.CreatePlaylistResult
import com.ljyh.mei.data.model.api.GetSongDetails
import com.ljyh.mei.data.model.api.ManipulateTrackResult
import com.ljyh.mei.data.model.room.Like
import com.ljyh.mei.data.model.room.Playlist
import com.ljyh.mei.data.model.toMediaMetadata
import com.ljyh.mei.data.model.weapi.EveryDaySongs
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.data.network.api.ApiService
import com.ljyh.mei.data.repository.PlaylistRepository
import com.ljyh.mei.data.repository.UserRepository
import com.ljyh.mei.di.repository.LikeRepository
import com.ljyh.mei.utils.dataStore
import com.ljyh.mei.utils.get
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
class PlaylistViewModel @Inject constructor(
    private val repository: PlaylistRepository,
    private val userRepository: UserRepository,
    private val likeRepository: LikeRepository,
    private val localPlaylistRepository: com.ljyh.mei.di.repository.LocalPlaylistRepository,
    val apiService: ApiService
) : ViewModel() {
    private val userIdState = AppContext.instance.dataStore.data
        .map { preferences -> preferences[UserIdKey].orEmpty() }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = ""
        )

    val userId: String
        get() = userIdState.value
    private val _playlistDetail = MutableStateFlow<Resource<PlaylistDetail>>(Resource.Loading)
    val playlistDetail: StateFlow<Resource<PlaylistDetail>> = _playlistDetail

    private val _removedTrackIds = MutableStateFlow<Set<Long>>(emptySet())
    val removedTrackIds: StateFlow<Set<Long>> = _removedTrackIds

    private val _manipulateTracks =
        MutableStateFlow<Resource<ManipulateTrackResult>>(Resource.Loading)
    val manipulateTracks: StateFlow<Resource<ManipulateTrackResult>> = _manipulateTracks


    private val _playlist = MutableStateFlow<List<Playlist>>(emptyList())
    val playlist: StateFlow<List<Playlist>> = _playlist


    private val _everyDay = MutableStateFlow<Resource<EveryDaySongs>>(Resource.Loading)
    val everyDay: StateFlow<Resource<EveryDaySongs>> = _everyDay

    // 创建歌单状态
    private val _createPlaylist = MutableStateFlow<Resource<CreatePlaylistResult>>(Resource.Loading)
    val createPlaylist: StateFlow<Resource<CreatePlaylistResult>> = _createPlaylist

    // 收藏/取消收藏歌单状态
    private val _subscribePlaylist = MutableStateFlow<Resource<BaseResponse>>(Resource.Loading)
    val subscribePlaylist: StateFlow<Resource<BaseResponse>> = _subscribePlaylist

    private val _unSubscribePlaylist = MutableStateFlow<Resource<BaseResponse>>(Resource.Loading)
    val unSubscribePlaylist: StateFlow<Resource<BaseResponse>> = _unSubscribePlaylist

    // 删除歌单状态
    private val _deletePlaylist = MutableStateFlow<Resource<BaseMessageResponse>>(Resource.Loading)
    val deletePlaylist: StateFlow<Resource<BaseMessageResponse>> = _deletePlaylist

    fun getPlaylistDetail(id: String) {
        viewModelScope.launch {
            _removedTrackIds.value = emptySet()
            _playlistDetail.value = Resource.Loading
            _playlistDetail.value = repository.getPlaylistDetail(id)
            localPlaylistRepository.touchPlaylist(id, System.currentTimeMillis())
        }
    }

    suspend fun loadTracksForReorder(playlistId: Long): Resource<List<PlaylistOrderItem>> {
        val detail = (_playlistDetail.value as? Resource.Success)?.data?.playlist
            ?: return Resource.Error("歌单尚未加载完成")
        val currentUserId = userIdState.value
        if (detail.Id != playlistId || currentUserId.isBlank() ||
            detail.creator.userId.toString() != currentUserId) {
            return Resource.Error("只能调整自己创建的歌单")
        }

        return try {
            val removed = _removedTrackIds.value
            val visibleIds = detail.trackIds.map { it.id }
                .filterNot { it in removed }
            val tracksById = detail.tracks.associateBy { it.id }.toMutableMap()
            visibleIds.filterNot(tracksById::containsKey).chunked(200).forEach { ids ->
                getSongDetails(ids.map(Long::toString)).songs.forEach { track ->
                    tracksById[track.id] = track
                }
            }
            val items = visibleIds.mapNotNull { id ->
                tracksById[id]?.toMediaMetadata()?.let { PlaylistOrderItem(id, it) }
            }
            if (items.size != visibleIds.size) {
                Resource.Error("部分歌曲信息加载失败")
            } else {
                Resource.Success(items)
            }
        } catch (e: Exception) {
            Resource.Error(e.message ?: "加载完整歌单失败")
        }
    }

    suspend fun saveTrackOrder(
        playlistId: Long,
        items: List<PlaylistOrderItem>,
    ): Resource<BaseResponse> {
        (_playlistDetail.value as? Resource.Success)?.data?.playlist
            ?: return Resource.Error("歌单尚未加载完成")
        val currentUserId = userIdState.value
        val ids = items.map(PlaylistOrderItem::id)
        // Re-read right before committing: the submitted list must cover every song the playlist
        // currently has, otherwise the update would drop the ones the detail never returned.
        val fresh = repository.getPlaylistDetail(playlistId.toString())
        if (fresh !is Resource.Success) {
            return Resource.Error("无法确认歌单当前歌曲数，请稍后重试")
        }
        val detail = fresh.data.playlist
        val removed = _removedTrackIds.value
        val expectedIds = detail.trackIds.map { it.id }.filterNot { it in removed }
        if (detail.Id != playlistId || currentUserId.isBlank() ||
            detail.creator.userId.toString() != currentUserId) {
            return Resource.Error("只能调整自己创建的歌单")
        }
        if (ids.size != expectedIds.size || ids.toSet() != expectedIds.toSet()) {
            return Resource.Error("歌单歌曲已变化，请重新打开歌单")
        }
        // The freshly read detail already reflects the local removals that reached the server, so
        // its trackCount is the baseline; subtracting the removed ids again would hide a real gap.
        val expectedCount = detail.trackCount.coerceAtLeast(0)
        if (detail.trackIds.size < expectedCount) {
            // Strict on purpose: this repository has no endpoint that enumerates every song id, so
            // reordering an incomplete id list would silently drop the remainder. The gap is usually
            // caused by unavailable (下架) tracks rather than by a transient API problem.
            return Resource.Error(
                "接口未返回该歌单的全部歌曲（可能含已下架歌曲：共 ${detail.trackCount} 首，" +
                    "仅返回 ${detail.trackIds.size} 首），为避免丢失歌曲已取消本次排序"
            )
        }
        val result = repository.updatePlaylistTrackOrder(playlistId.toString(), ids)
        if (result !is Resource.Success || result.data.code != 200) return result
        // Backstop: if the count still shrinks, the update dropped songs, so surface it loudly.
        val refreshed = repository.getPlaylistDetail(playlistId.toString())
        if (refreshed is Resource.Success) {
            val updatedCount = refreshed.data.playlist.trackCount
            if (updatedCount < expectedCount) {
                // Songs are really gone now, so refresh once here to show what the server kept.
                // The pre-save rejection above deliberately does not refresh to avoid a double jump.
                _playlistDetail.value = refreshed
                return Resource.Error(
                    "排序后歌单歌曲数由 $expectedCount 变为 $updatedCount，可能有歌曲未保留，请检查歌单"
                )
            }
        }
        return result
    }

    // 分页加载，不是根据歌单id加载，而是根据歌曲id加载
    fun getPlaylistTracks(
        playlistDetailResource: Resource<PlaylistDetail>,
    ): Flow<PagingData<MediaMetadata>> {
        return when (playlistDetailResource) {
            is Resource.Success -> {
                val playlist = playlistDetailResource.data.playlist

                // 【本人歌单】直接全量，不分页
                if (playlist.name.endsWith("喜欢的音乐")) {
                    flowOf(
                        PagingData.from(playlist.tracks.map { it.toMediaMetadata() })
                    )
                } else {
                    Pager(
                        config = PagingConfig(pageSize = 20, enablePlaceholders = false),
                        pagingSourceFactory = {
                            PlaylistTrackSource(
                                apiService = apiService,
                                firstData = playlist.tracks,
                                ids = playlist.trackIds.map { it.id.toString() }
                            )
                        }
                    ).flow
                }
            }
            else -> flowOf(PagingData.empty())
        }.cachedIn(viewModelScope)
    }

    /**
     * Loads every track in a playlist before filtering it.  The playlist detail endpoint only
     * includes an initial batch of tracks, so filtering that batch alone would miss results in
     * larger playlists.
     *
     * Locally removed tracks are filtered by the caller, outside the cached paging data, so a
     * deletion takes effect immediately without rebuilding (and refetching) this flow.
     */
    fun searchPlaylistTracks(
        playlistDetailResource: Resource<PlaylistDetail>,
        query: String,
    ): Flow<PagingData<MediaMetadata>> {
        if (playlistDetailResource !is Resource.Success || query.isBlank()) {
            return getPlaylistTracks(playlistDetailResource)
        }

        val playlist = playlistDetailResource.data.playlist
        return kotlinx.coroutines.flow.flow {
            val tracksById = playlist.tracks.associateBy { it.id }.toMutableMap()
            playlist.trackIds
                .map { it.id }
                .filterNot(tracksById::containsKey)
                .chunked(200)
                .forEach { ids ->
                    apiService.getSongDetail(GetSongDetails(ids.joinToString(","))).songs.forEach { track ->
                        tracksById[track.id] = track
                    }
                }

            val matchingTracks = playlist.trackIds
                .mapNotNull { tracksById[it.id] }
                .map { it.toMediaMetadata() }
                .filter { it.matchesPlaylistSearch(query) }
            emit(PagingData.from(matchingTracks))
        }.cachedIn(viewModelScope)
    }


    fun updateAllLike(likes: List<Like>) {
        viewModelScope.launch {
            likeRepository.updateAllLike(likes)
        }
    }

    fun addSongToPlaylist(
        pid: String,
        trackIds: String,
        previousTrackCount: Int,
        onComplete: (PlaylistTrackAddOutcome) -> Unit = {}
    ) {
        viewModelScope.launch {
            _manipulateTracks.value = Resource.Loading
            val result = repository.manipulateTrack("add", pid, trackIds)
            _manipulateTracks.value = result
            val outcome = result.toPlaylistTrackAddOutcome(previousTrackCount)
            Timber.tag("PlaylistAdd").d(
                "pid=%s trackIds=%s previousCount=%d result=%s outcome=%s",
                pid,
                trackIds,
                previousTrackCount,
                result,
                outcome
            )
            onComplete(outcome)
        }
    }

    fun transferPlaylistSongs(
        sourceId: String,
        targetId: String,
        onComplete: (PlaylistTransferResult) -> Unit = {},
    ) {
        viewModelScope.launch {
            val detail = repository.getPlaylistDetail(sourceId)
            if (detail !is Resource.Success) {
                onComplete(PlaylistTransferResult(PlaylistTransferOutcome.Failed, 0, 0))
                return@launch
            }
            val playlist = detail.data.playlist
            val ids = playlist.trackIds.map { it.id }
            // Same dynamic rule as reordering: the playlist's own song count decides whether the
            // returned id list is complete, with no fixed interface limit involved.
            val total = playlist.trackCount.takeIf { it > 0 } ?: ids.size
            val truncated = total > ids.size
            if (ids.isEmpty()) {
                onComplete(PlaylistTransferResult(PlaylistTransferOutcome.Empty, 0, total))
                return@launch
            }
            var added = 0
            var failed = false
            ids.map(Long::toString).chunked(100).forEach { chunk ->
                val result = repository.manipulateTrack("add", targetId, chunk.joinToString(","))
                if (result is Resource.Success && result.data.code == 200) added += chunk.size else failed = true
            }
            val outcome = when {
                failed -> PlaylistTransferOutcome.Failed
                truncated -> PlaylistTransferOutcome.Truncated
                else -> PlaylistTransferOutcome.Transferred
            }
            onComplete(PlaylistTransferResult(outcome, added, total))
        }
    }

    fun deleteSongFromPlaylist(
        pid: String,
        trackIds: String,
        onComplete: (Boolean) -> Unit = {}
    ) {
        viewModelScope.launch {
            _manipulateTracks.value = Resource.Loading
            val result = repository.manipulateTrack("del", pid, trackIds)
            _manipulateTracks.value = result
            onComplete(result is Resource.Success && result.data.code == 200)
        }
    }

    fun markTrackRemoved(trackId: Long) {
        _removedTrackIds.value = _removedTrackIds.value + trackId
    }
    fun getAllMePlaylist(){
        viewModelScope.launch {
            val uid = userIdState.value
            if (uid.isBlank()) {
                _playlist.value = emptyList()
                return@launch
            }
            _playlist.value = localPlaylistRepository.getPlaylistByAuthor(uid)
            if (uid.isNotEmpty()) {
                when (val result = userRepository.getAllUserPlaylists(uid, 100)) {
                    is Resource.Success -> {
                        localPlaylistRepository.reconcileUserPlaylists(
                            result.data.playlist,
                            remoteComplete = !result.data.more,
                        )
                        _playlist.value = localPlaylistRepository.getPlaylistByAuthor(uid)
                    }
                    is Resource.Error -> {}
                    Resource.Loading -> {}
                }
            }
        }
    }

    fun getEveryDayRecommendSongs() {
        viewModelScope.launch {
            _everyDay.value = Resource.Loading
            _everyDay.value = repository.getEveryDayRecommendSongs()
        }

    }

    /*
     * 创建歌单
     */
    fun createPlaylist(
        name: String,
        privacy: Boolean =  false, // 0 普通歌单, 10 隐私歌单
        type: String = "NORMAL", // 默认 NORMAL, VIDEO 视频歌单, SHARED 共享歌单
        onComplete: (Resource<CreatePlaylistResult>) -> Unit = {}
    ) {
        viewModelScope.launch {
            _createPlaylist.value = Resource.Loading
            val result = repository.createPlaylist(name, privacy, type)
            _createPlaylist.value = result
            val uid = userIdState.value
            if (result is Resource.Success && result.data.code == 200 && uid.isNotBlank()) {
                when (val playlists = userRepository.getAllUserPlaylists(uid, 100)) {
                    is Resource.Success -> {
                        localPlaylistRepository.reconcileUserPlaylists(
                            playlists.data.playlist,
                            remoteComplete = !playlists.data.more,
                        )
                        _playlist.value = localPlaylistRepository.getPlaylistByAuthor(uid)
                    }
                    is Resource.Error, Resource.Loading -> Unit
                }
            }
            onComplete(result)
        }
    }

    /*
     * 收藏歌单
     */
    fun subscribePlaylist(id: String) {
        viewModelScope.launch {
            _subscribePlaylist.value = Resource.Loading
            _subscribePlaylist.value = repository.subscribePlaylist(id)
        }
    }

    /*
     * 取消收藏歌单
     */
    fun unsubscribePlaylist(id: String) {
        viewModelScope.launch {
            _unSubscribePlaylist.value = Resource.Loading
            val result = repository.unSubscribePlaylist(id)
            _unSubscribePlaylist.value = result
            // Only drop the local row once the server confirms the playlist is no longer followed.
            if (result is Resource.Success && result.data.code == 200) {
                localPlaylistRepository.deletePlaylistById(id)
            }
        }
    }

    /*
     * 删除歌单
     */
    fun deletePlaylist(id: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            _deletePlaylist.value = Resource.Loading
            val result = repository.deletePlaylist(id)
            _deletePlaylist.value = result
            val success = result is Resource.Success && result.data.code == 200
            if (success) localPlaylistRepository.deletePlaylistById(id)
            onResult(success)
        }
    }

    suspend fun resolveSongUrls(ids: List<String>, quality: MusicQuality) =
        repository.getSongUrlV1(ids, quality)

    suspend fun getSongDetails(ids: List<String>): Tracks =
        apiService.getSongDetail(GetSongDetails(c = ids.joinToString(",")))



}

enum class PlaylistTrackAddOutcome {
    Added,
    AlreadyExists,
    Failed
}

internal fun Resource<ManipulateTrackResult>.toPlaylistTrackAddOutcome(
    previousTrackCount: Int
): PlaylistTrackAddOutcome =
    when (this) {
        is Resource.Success -> when {
            data.code == 502 && data.message == "歌单内歌曲重复" ->
                PlaylistTrackAddOutcome.AlreadyExists
            data.code != 200 -> PlaylistTrackAddOutcome.Failed
            data.count > previousTrackCount -> PlaylistTrackAddOutcome.Added
            data.count == previousTrackCount -> PlaylistTrackAddOutcome.AlreadyExists
            else -> PlaylistTrackAddOutcome.Failed
        }
        else -> PlaylistTrackAddOutcome.Failed
    }

enum class PlaylistTransferOutcome {
    /** Every available track was added. */
    Transferred,

    /** The source playlist has no tracks at all. */
    Empty,

    /** The list was added, but the source playlist is larger than the interface returned. */
    Truncated,

    /** A request failed; [PlaylistTransferResult.added] may still be non-zero. */
    Failed,
}

data class PlaylistTransferResult(
    val outcome: PlaylistTransferOutcome,
    val added: Int,
    val total: Int,
)

internal fun MediaMetadata.matchesPlaylistSearch(query: String): Boolean {
    val keyword = query.trim()
    return title.contains(keyword, ignoreCase = true) ||
        album.title.contains(keyword, ignoreCase = true) ||
        artists.any { artist ->
            artist.name.contains(keyword, ignoreCase = true) ||
                artist.alias.orEmpty().any { it.contains(keyword, ignoreCase = true) }
        }
}

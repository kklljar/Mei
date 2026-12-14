package com.ljyh.mei.data.repository

import com.ljyh.mei.data.model.AlbumPhoto
import com.ljyh.mei.data.model.UserAccount
import com.ljyh.mei.data.model.UserDetail
import com.ljyh.mei.data.model.UserVipInfo
import com.ljyh.mei.data.model.UserAlbumList
import com.ljyh.mei.data.model.UserPlaylist
import com.ljyh.mei.data.model.ListenDataRealtimeResponse
import com.ljyh.mei.data.model.ListenDataReportResponse
import com.ljyh.mei.data.model.api.GetAlbumList
import com.ljyh.mei.data.model.api.GetUserPhotoAlbum
import com.ljyh.mei.data.model.api.GetUserPlaylist
import com.ljyh.mei.data.model.weapi.UserSubcount
import com.ljyh.mei.data.network.api.ApiService
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.data.network.api.EApiService
import com.ljyh.mei.data.network.api.WeApiService
import com.ljyh.mei.data.network.safeApiCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext


class UserRepository(private val apiService: ApiService,private val eApiService: EApiService, private val weApiService: WeApiService) {
    suspend fun getUserAccount(): Resource<UserAccount> {
        return withContext(Dispatchers.IO) {
            safeApiCall { apiService.getAccountDetail() }
        }
    }

    suspend fun getUserDetail(uid: String): Resource<UserDetail> = withContext(Dispatchers.IO) {
        safeApiCall { apiService.getUserDetail(uid) }
    }

    suspend fun getUserVipInfo(uid: String): Resource<UserVipInfo> = withContext(Dispatchers.IO) {
        safeApiCall { weApiService.getUserVipInfo(mapOf("userId" to uid)) }
    }

    suspend fun getUserPlaylist(uid: String, limit: Int): Resource<UserPlaylist> {
        return withContext(Dispatchers.IO) {
            safeApiCall {
                apiService.getUserPlaylist(
                    GetUserPlaylist(
                        uid = uid,
                        limit = limit.toString()
                    )
                )
            }
        }
    }

    /**
     * Loads every page of the user's playlists and reports whether the list is complete through
     * [UserPlaylist.more]. A later page failure returns the pages fetched so far as an incomplete
     * list instead of discarding them; callers must not delete cached rows for incomplete lists.
     */
    suspend fun getAllUserPlaylists(uid: String, pageSize: Int = 100): Resource<UserPlaylist> {
        return withContext(Dispatchers.IO) {
            val playlists = linkedMapOf<Long, UserPlaylist.Playlist>()
            var offset = 0
            var pageCount = 0
            var complete = false
            var failure: Exception? = null
            while (!complete && pageCount < MAX_USER_PLAYLIST_PAGES) {
                pageCount++
                try {
                    val page = apiService.getUserPlaylist(
                        GetUserPlaylist(
                            uid = uid,
                            limit = pageSize.toString(),
                            offset = offset.toString()
                        )
                    )
                    page.playlist.forEach { playlists[it.id] = it }
                    if (!page.more) {
                        complete = true
                    } else if (page.playlist.isEmpty()) {
                        failure = IllegalStateException("用户歌单分页未返回数据")
                        break
                    } else {
                        offset += page.playlist.size
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e
                    break
                }
            }
            val error = failure
            when {
                complete -> Resource.Success(
                    UserPlaylist(code = 200, more = false, playlist = playlists.values.toList())
                )
                // Nothing was fetched: keep the original error semantics so the UI can retry.
                playlists.isEmpty() -> Resource.Error(error?.message ?: "用户歌单分页异常，请稍后重试")
                else -> Resource.Success(
                    UserPlaylist(code = 200, more = true, playlist = playlists.values.toList())
                )
            }
        }
    }

    suspend fun getPhotoAlbum(id: String): Resource<AlbumPhoto> {
        return withContext(Dispatchers.IO) {
            safeApiCall {
                apiService.getUserPhotoAlbum(
                    GetUserPhotoAlbum(
                        userId = id
                    )
                )
            }
        }
    }

    suspend fun getAlbumList(): Resource<UserAlbumList> {
        return withContext(Dispatchers.IO) {
            safeApiCall {
                apiService.getCollectAlbumList(
                    GetAlbumList()
                )
            }
        }
    }

    suspend fun getUsrSubcount(): Resource<UserSubcount> {
        return withContext(Dispatchers.IO) {
            safeApiCall {
                weApiService.getUserSubcount()
            }
        }
    }

    suspend fun getListenDataRealtimeReport(type: String): Resource<ListenDataRealtimeResponse> =
        withContext(Dispatchers.IO) {
            safeApiCall {
                eApiService.getListenDataRealtimeReport(mapOf("type" to type))
            }
        }

    suspend fun getListenDataReport(
        type: String,
        endTime: Long? = null,
    ): Resource<ListenDataReportResponse> = withContext(Dispatchers.IO) {
        safeApiCall {
            eApiService.getListenDataReport(
                buildMap {
                    put("type", type)
                    endTime?.let { put("endTime", it.toString()) }
                },
            )
        }
    }

    private companion object {
        /** Defensive upper bound for playlist pagination (100 pages of 100 playlists). */
        const val MAX_USER_PLAYLIST_PAGES = 100
    }
}

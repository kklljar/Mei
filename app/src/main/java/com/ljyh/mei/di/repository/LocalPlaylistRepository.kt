package com.ljyh.mei.di.repository

import com.ljyh.mei.data.model.room.Playlist
import com.ljyh.mei.data.model.room.PlaylistType
import com.ljyh.mei.data.model.UserPlaylist
import com.ljyh.mei.data.model.room.PlaylistSongCrossRef
import com.ljyh.mei.di.dao.PlaylistDao
import com.ljyh.mei.di.dao.PlaylistSongCrossRefDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import javax.inject.Inject

class LocalPlaylistRepository @Inject constructor(private val playlistDao: PlaylistDao) {
    suspend fun getPlaylist(id: String): Playlist? = playlistDao.getPlaylist(id)
    suspend fun getPlaylistByAuthor(author: String): List<Playlist> = playlistDao.getPlaylistByAuthor(author)
    fun getAllPlaylist(): Flow<List<Playlist>> = playlistDao.getAllPlaylist()
    suspend fun insertPlaylist(playlist: Playlist) = playlistDao.insertPlaylist(playlist)
    suspend fun insertPlaylists(playlists: List<Playlist>) = playlistDao.insertPlaylists(playlists)
    suspend fun reconcileUserPlaylists(
        remote: List<UserPlaylist.Playlist>,
        remoteComplete: Boolean = true,
    ) {
        val existing = playlistDao.getAllPlaylist().first()
        val existingMap = existing.associateBy { it.id }
        val now = System.currentTimeMillis()
        val playlistsToInsert = remote.map {
            val cached = existingMap[it.id.toString()]
            Playlist(
                id = it.id.toString(),
                title = it.name,
                cover = it.coverImgUrl,
                author = it.creator.userId.toString(),
                authorName = it.creator.nickname,
                authorAvatar = it.creator.avatarUrl,
                count = it.trackCount,
                type = cached?.type ?: PlaylistType.NETEAST,
                description = cached?.description,
                createdAt = cached?.createdAt ?: now,
                // updatedAt is the "last seen in a complete remote sync" stamp used by the cleanup
                // grace period below; an incomplete sync must not refresh it.
                updatedAt = if (remoteComplete) now else cached?.updatedAt ?: now,
                playCount = it.playCount,
                lastPlayTime = cached?.lastPlayTime ?: 0L,
                localPlayCount = cached?.localPlayCount ?: 0
            )
        }
        insertPlaylists(playlistsToInsert)
        // A remote list can be incomplete (partial pagination or a failed page). Only drop local
        // rows after a confirmed complete sync, and only once they have been missing from every
        // complete sync for longer than the grace period, so a bad response cannot wipe the library.
        if (!remoteComplete) return
        val remoteIds = remote.mapTo(hashSetOf()) { it.id.toString() }
        existing.asSequence()
            .filter { it.type == PlaylistType.NETEAST && it.id !in remoteIds }
            .forEach { stale ->
                if (stale.updatedAt <= 0L) {
                    // Rows written before this timestamp existed have an unknown age; stamp them so
                    // they get a full grace period instead of being dropped on the first sync.
                    playlistDao.insertPlaylist(stale.copy(updatedAt = now))
                } else if (now - stale.updatedAt > MISSING_PLAYLIST_GRACE_MS) {
                    playlistDao.deletePlaylistById(stale.id)
                }
            }
    }
    suspend fun deletePlaylistById(id: String) = playlistDao.deletePlaylistById(id)
    suspend fun touchPlaylist(id: String, timestamp: Long) = playlistDao.touchPlaylist(id, timestamp)

    private companion object {
        /** Rows missing from the remote list are only removed after this grace period. */
        const val MISSING_PLAYLIST_GRACE_MS = 24 * 60 * 60 * 1_000L
    }
}

class PlaylistSongCrossRefRepository @Inject constructor(private val dao: PlaylistSongCrossRefDao) {
    fun getSongIdsByPlaylist(playlistId: String): Flow<List<String>> = dao.getSongIdsByPlaylist(playlistId)
    suspend fun insert(crossRef: PlaylistSongCrossRef) = dao.insert(crossRef)
    suspend fun insertAll(crossRefs: List<PlaylistSongCrossRef>) = dao.insertAll(crossRefs)
    suspend fun deleteByPlaylist(playlistId: String) = dao.deleteByPlaylist(playlistId)
    suspend fun delete(playlistId: String, songId: String) = dao.delete(playlistId, songId)
}

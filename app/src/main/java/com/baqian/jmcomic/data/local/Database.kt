package com.baqian.jmcomic.data.local

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "cached_comics")
data class CachedComic(@PrimaryKey val id:String,val name:String="",val author:String="",val tags:String="",val cover:String="",val localCoverPath:String="",val isFavorite:Boolean=false,val favoriteFolder:String="",val isPinned:Boolean=false,val pinOrder:Int=0,val addTime:Long=System.currentTimeMillis())

@Entity(tableName = "cached_details")
data class CachedDetail(@PrimaryKey val comicId:String,val detailJson:String="",val updateTime:Long=System.currentTimeMillis())

@Entity(tableName = "cached_chapters")
data class CachedChapter(@PrimaryKey val chapterId:String,val comicId:String="",val chapterJson:String="",val updateTime:Long=System.currentTimeMillis())

@Entity(tableName = "favorite_folders")
data class FavoriteFolderEntity(@PrimaryKey val id:String,val name:String="",val sortOrder:Int=0)

@Entity(tableName = "favorite_tags")
data class FavoriteTagEntity(@PrimaryKey val filterVal:String,val name:String="",val addTime:Long=System.currentTimeMillis())

@Entity(tableName = "search_history")
data class SearchHistory(@PrimaryKey(autoGenerate = true) val id:Long=0,val query:String,val time:Long=System.currentTimeMillis())

@Entity(tableName = "cached_images")
data class CachedImage(@PrimaryKey val url:String,val localPath:String="",val cacheTime:Long=System.currentTimeMillis())

@Entity(tableName = "watch_history")
data class WatchHistory(@PrimaryKey val comicId:String,val name:String="",val author:String="",val cover:String="",val viewTime:Long=System.currentTimeMillis())

@Entity(tableName = "trash")
data class TrashItem(@PrimaryKey val id:String,val name:String="",val author:String="",val tags:String="",val cover:String="",val favoriteFolder:String="",val folderName:String="",val addTime:Long=0,val deletedTime:Long=System.currentTimeMillis())

@Dao interface ComicDao {
    @Query("SELECT * FROM cached_comics ORDER BY pinOrder ASC, addTime DESC") suspend fun getAll(): List<CachedComic>
    @Query("SELECT * FROM cached_comics WHERE id=:id") suspend fun getById(id:String): CachedComic?
    @Query("SELECT * FROM cached_comics WHERE isFavorite=1 ORDER BY pinOrder ASC, addTime DESC") suspend fun getFavorites(): List<CachedComic>
    @Query("SELECT * FROM cached_comics WHERE isFavorite=1 ORDER BY pinOrder ASC, addTime ASC") suspend fun getFavoritesAsc(): List<CachedComic>
    @Query("SELECT * FROM cached_comics WHERE isFavorite=1 AND favoriteFolder=:fid ORDER BY pinOrder ASC, addTime DESC") suspend fun getFavoritesByFolder(fid:String): List<CachedComic>
    @Query("SELECT * FROM cached_comics WHERE isFavorite=1 AND favoriteFolder=:fid ORDER BY pinOrder ASC, addTime ASC") suspend fun getFavoritesByFolderAsc(fid:String): List<CachedComic>
    @Query("SELECT * FROM cached_comics WHERE isFavorite=1 AND (name LIKE '%'||:q||'%' OR author LIKE '%'||:q||'%' OR tags LIKE '%'||:q||'%') ORDER BY addTime DESC") suspend fun searchFavorites(q:String): List<CachedComic>
    @Query("SELECT COUNT(*) FROM cached_comics WHERE isFavorite=1") suspend fun getFavCount(): Int
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(c: CachedComic)
    @Query("UPDATE cached_comics SET isFavorite=:f,favoriteFolder=:ff WHERE id=:id") suspend fun updateFav(id:String,f:Boolean,ff:String="")
    @Query("UPDATE cached_comics SET isPinned=:p,pinOrder=:po WHERE id=:id") suspend fun updatePin(id:String,p:Boolean,po:Int)
    @Query("UPDATE cached_comics SET addTime=:t WHERE id=:id") suspend fun updateAddTime(id:String,t:Long)
    @Query("DELETE FROM cached_comics WHERE isFavorite=1 AND id IN (:ids)") suspend fun deleteFavs(ids:List<String>)
}
@Dao interface DetailDao {
    @Query("SELECT * FROM cached_details WHERE comicId=:id") suspend fun get(id:String): CachedDetail?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(d: CachedDetail)
}
@Dao interface ChapterDao {
    @Query("SELECT * FROM cached_chapters WHERE chapterId=:id") suspend fun get(id:String): CachedChapter?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(c: CachedChapter)
}
@Dao interface FolderDao {
    @Query("SELECT * FROM favorite_folders ORDER BY sortOrder ASC") suspend fun getAll(): List<FavoriteFolderEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(f: FavoriteFolderEntity)
    @Query("DELETE FROM favorite_folders WHERE id=:id") suspend fun delete(id:String)
    @Query("UPDATE favorite_folders SET name=:n WHERE id=:id") suspend fun rename(id:String,n:String)
}
@Dao interface TagDao {
    @Query("SELECT * FROM favorite_tags ORDER BY addTime DESC") suspend fun getAll(): List<FavoriteTagEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(t: FavoriteTagEntity)
    @Query("DELETE FROM favorite_tags WHERE filterVal IN (:fvs)") suspend fun delete(fvs:List<String>)
}
@Dao interface SearchHistoryDao {
    @Query("SELECT * FROM search_history ORDER BY time DESC LIMIT 50") suspend fun getRecent(): List<SearchHistory>
    @Query("SELECT * FROM search_history ORDER BY time DESC") suspend fun getAll(): List<SearchHistory>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(h: SearchHistory)
    @Query("DELETE FROM search_history WHERE query=:q") suspend fun deleteByQuery(q: String)
    @Query("DELETE FROM search_history") suspend fun clear()
}
@Dao interface WatchHistoryDao {
    @Query("SELECT * FROM watch_history ORDER BY viewTime DESC") suspend fun getAll(): List<WatchHistory>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(h: WatchHistory)
    @Query("DELETE FROM watch_history WHERE comicId=:id") suspend fun delete(id:String)
    @Query("DELETE FROM watch_history") suspend fun clear()
}
@Dao interface TrashDao {
    @Query("SELECT * FROM trash ORDER BY deletedTime DESC") suspend fun getAll(): List<TrashItem>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(t: TrashItem)
    @Query("DELETE FROM trash WHERE id IN (:ids)") suspend fun deleteByIds(ids:List<String>)
    @Query("DELETE FROM trash") suspend fun clear()
}
@Database(entities=[CachedComic::class,CachedDetail::class,CachedChapter::class,FavoriteFolderEntity::class,FavoriteTagEntity::class,SearchHistory::class,CachedImage::class,WatchHistory::class,TrashItem::class],version=4,exportSchema=false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun comicDao(): ComicDao; abstract fun detailDao(): DetailDao; abstract fun chapterDao(): ChapterDao
    abstract fun folderDao(): FolderDao; abstract fun tagDao(): TagDao; abstract fun searchHistoryDao(): SearchHistoryDao
    abstract fun watchHistoryDao(): WatchHistoryDao; abstract fun trashDao(): TrashDao
}

val MIGRATION_2_3 = object : Migration(2,3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `trash` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `author` TEXT NOT NULL, `tags` TEXT NOT NULL, `cover` TEXT NOT NULL, `favoriteFolder` TEXT NOT NULL, `addTime` INTEGER NOT NULL, `deletedTime` INTEGER NOT NULL, PRIMARY KEY(`id`))")
    }
}

// 回收站项增加"删除时所在文件夹名"快照字段，使文件夹被删后回收站仍能显示分类
val MIGRATION_3_4 = object : Migration(3,4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `trash` ADD COLUMN `folderName` TEXT NOT NULL DEFAULT ''")
    }
}

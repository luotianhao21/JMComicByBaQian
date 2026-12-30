package com.baqian.jmcomic.data.local

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "cached_comics")
data class CachedComic(@PrimaryKey val id:String,val name:String="",val author:String="",val tags:String="",val cover:String="",val localCoverPath:String="",val isFavorite:Boolean=false,val favoriteFolder:String="",val isPinned:Boolean=false,val pinOrder:Int=0,val addTime:Long=System.currentTimeMillis())

@Entity(tableName = "cached_details")
data class CachedDetail(@PrimaryKey val comicId:String,val detailJson:String="",val updateTime:Long=System.currentTimeMillis())

@Entity(tableName = "cached_chapters")
data class CachedChapter(@PrimaryKey val chapterId:String,val comicId:String="",val chapterJson:String="",val updateTime:Long=System.currentTimeMillis())

/**
 * 收藏文件夹（v5 起是**树**：parentId 为空表示根目录）。
 *
 * 为什么 4 个字段全给默认值：备份 ZIP 里的 folders.json 是 Gson 直接反序列化的。
 * 全默认 → Kotlin 生成 public 无参构造 → Gson 走无参构造而不是 UnsafeAllocator，
 * 老备份（没有 parentId 字段）解析出来是 ""，不会给 Room 塞 null 触发 NOT NULL 约束崩溃。
 */
@Entity(tableName = "favorite_folders")
data class FavoriteFolderEntity(
    @PrimaryKey val id: String = "",
    val name: String = "",
    val sortOrder: Int = 0,
    val parentId: String = ""
)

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

/**
 * 本子在收藏树里的位置（v5 新表）。
 *
 * 为什么不复用 cached_comics.favoriteFolder：那张表一行一本、表达不了「同层顺序」，
 * 而拖拽重排必须靠 (folderId, sortIndex)。老列继续保留只做兼容（备份导出 / 回收站快照）。
 * sortIndex 升序 = 展示顺序；新建收藏与「移到最前」取「当前最小值 - 1」，避免每次全表重排。
 */
@Entity(tableName = "favorite_items")
data class FavoriteItemEntity(
    @PrimaryKey val comicId: String,
    val folderId: String = "",
    val sortIndex: Int = 0,
    val updatedAt: Long = 0
)

/**
 * 本子标签（v5 新表）。
 * source: "jm" = 本子详情页带来的官方标签（收藏时镜像），"custom" = 用户自己加的。
 * 主键 (comicId, tag)：同一本同一标签只留一行，重复写入走 REPLACE。
 */
@Entity(tableName = "comic_tags", primaryKeys = ["comicId", "tag"])
data class ComicTagEntity(
    val comicId: String,
    val tag: String,
    val source: String = "custom",
    val updatedAt: Long = 0
)

/** 标签聚合投影（不是表）：tag → 收藏了带该标签的本子数（按 2 列倒序，见 ComicTagDao.stats） */
data class TagCountRow(val tag: String, val cnt: Int)

/**
 * 本子离线下载记录（v6 新表）。一行 = 一本。
 *
 * 为什么**不**存页级进度：磁盘上「文件在不在」是唯一事实来源。
 * 进程被杀、下载中断、用户手动删文件……任何一种情况下扫盘都能还原真实进度，
 * 而 DB 里的计数器会各说各话。这里只存「给列表看」的聚合值与状态。
 *
 * status 取值见 companion 常量；下载中由 ComicDownloader 实时刷新，
 * 完成后以磁盘实际大小回填 sizeBytes。
 */
@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val comicId: String,
    val name: String = "",
    val cover: String = "",
    val chaptersTotal: Int = 0,
    val chaptersDone: Int = 0,
    val totalPages: Int = 0,
    val donePages: Int = 0,
    val status: Int = STATUS_RUNNING,
    val sizeBytes: Long = 0L,
    val updatedAt: Long = 0L,
    val error: String = "",
    /**
     * 作者（v7 新增）。下载页卡片要显示作者，而离线态**不该**再回网络查详情，
     * 所以发起下载时把详情页拿到的 author 一起落库。老记录迁移后是空串（不崩、不显示）。
     */
    val author: String = ""
) {
    companion object {
        const val STATUS_RUNNING = 0
        const val STATUS_DONE = 1
        const val STATUS_PAUSED = 2
        const val STATUS_FAILED = 3
    }
}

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
    /**
     * 收藏 id 的**响应式**投影（v7）：只取主键列，供全站卡片徽标聚合。
     * 为什么不用 getFavorites()：徽标要跟着收藏变化实时刷新，Flow 才能让
     * 收藏/取消收藏后所有页面的卡片自动重绘，而不是等下次进页面才更新。
     */
    @Query("SELECT id FROM cached_comics WHERE isFavorite=1") fun favoriteIdsFlow(): Flow<List<String>>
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
    @Query("SELECT * FROM favorite_folders WHERE id=:id") suspend fun getById(id: String): FavoriteFolderEntity?
    @Query("SELECT * FROM favorite_folders WHERE parentId=:parentId ORDER BY sortOrder ASC") suspend fun getByParent(parentId: String): List<FavoriteFolderEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(f: FavoriteFolderEntity)
    @Query("DELETE FROM favorite_folders WHERE id=:id") suspend fun delete(id:String)
    @Query("UPDATE favorite_folders SET name=:n WHERE id=:id") suspend fun rename(id:String,n:String)
    /** 移动文件夹（换父 + 换层内序号） */
    @Query("UPDATE favorite_folders SET parentId=:parentId, sortOrder=:order WHERE id=:id") suspend fun move(id: String, parentId: String, order: Int)
    @Query("UPDATE favorite_folders SET sortOrder=:order WHERE id=:id") suspend fun setSort(id: String, order: Int)
    /** 删除文件夹时把它的子文件夹整体上移到 to（一般是被删文件夹的父层） */
    @Query("UPDATE favorite_folders SET parentId=:to WHERE parentId=:from") suspend fun reparentChildren(from: String, to: String)
}
@Dao interface FavoriteItemDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsert(i: FavoriteItemEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsertAll(list: List<FavoriteItemEntity>)
    @Query("SELECT * FROM favorite_items WHERE folderId=:folderId ORDER BY sortIndex ASC") suspend fun byFolder(folderId: String): List<FavoriteItemEntity>
    @Query("SELECT * FROM favorite_items ORDER BY sortIndex ASC") suspend fun all(): List<FavoriteItemEntity>
    @Query("SELECT * FROM favorite_items WHERE comicId=:comicId") suspend fun byComic(comicId: String): FavoriteItemEntity?
    @Query("SELECT * FROM favorite_items WHERE comicId IN (:ids)") suspend fun byComics(ids: List<String>): List<FavoriteItemEntity>
    @Query("SELECT MIN(sortIndex) FROM favorite_items WHERE folderId=:folderId") suspend fun minSort(folderId: String): Int?
    @Query("SELECT MAX(sortIndex) FROM favorite_items WHERE folderId=:folderId") suspend fun maxSort(folderId: String): Int?
    @Query("SELECT COUNT(*) FROM favorite_items WHERE folderId=:folderId") suspend fun countInFolder(folderId: String): Int
    @Query("UPDATE favorite_items SET folderId=:folderId, sortIndex=:index, updatedAt=:now WHERE comicId=:comicId") suspend fun place(comicId: String, folderId: String, index: Int, now: Long)
    @Query("UPDATE favorite_items SET sortIndex=:index WHERE comicId=:comicId") suspend fun setSortIndex(comicId: String, index: Int)
    @Query("DELETE FROM favorite_items WHERE comicId=:comicId") suspend fun delete(comicId: String)
    @Query("DELETE FROM favorite_items WHERE comicId IN (:ids)") suspend fun deleteByIds(ids: List<String>)
}
@Dao interface ComicTagDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsert(t: ComicTagEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsertAll(list: List<ComicTagEntity>)
    @Query("SELECT * FROM comic_tags WHERE comicId=:comicId ORDER BY source DESC, tag ASC") suspend fun byComic(comicId: String): List<ComicTagEntity>
    @Query("SELECT * FROM comic_tags") suspend fun all(): List<ComicTagEntity>
    @Query("DELETE FROM comic_tags WHERE comicId=:comicId AND tag=:tag") suspend fun delete(comicId: String, tag: String)
    @Query("DELETE FROM comic_tags WHERE comicId=:comicId") suspend fun deleteByComic(comicId: String)
    @Query("DELETE FROM comic_tags WHERE comicId IN (:ids)") suspend fun deleteByComics(ids: List<String>)
    /** 标签统计：只按「本子」去重计数，同一本重复打同一标签不会翻倍 */
    @Query("SELECT tag, COUNT(DISTINCT comicId) AS cnt FROM comic_tags GROUP BY tag ORDER BY cnt DESC, tag ASC") suspend fun stats(): List<TagCountRow>
}
@Dao interface TagDao {
    @Query("SELECT * FROM favorite_tags ORDER BY addTime DESC") suspend fun getAll(): List<FavoriteTagEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(t: FavoriteTagEntity)
    @Query("DELETE FROM favorite_tags WHERE filterVal IN (:fvs)") suspend fun delete(fvs:List<String>)
}
@Dao interface DownloadDao {
    @Query("SELECT * FROM downloads ORDER BY updatedAt DESC") suspend fun getAll(): List<DownloadEntity>
    @Query("SELECT * FROM downloads WHERE comicId=:id") suspend fun get(id: String): DownloadEntity?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsert(d: DownloadEntity)
    @Query("UPDATE downloads SET status=:status, error=:error, updatedAt=:now WHERE comicId=:id") suspend fun setStatus(id: String, status: Int, error: String, now: Long)
    @Query("DELETE FROM downloads WHERE comicId=:id") suspend fun delete(id: String)
    @Query("SELECT COUNT(*) FROM downloads") suspend fun count(): Int
    /** 全部下载记录的响应式投影（v7）：卡片徽标只需要 comicId + status，但整行取出来更省事且行数很少 */
    @Query("SELECT * FROM downloads") fun allFlow(): Flow<List<DownloadEntity>>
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
@Database(entities=[CachedComic::class,CachedDetail::class,CachedChapter::class,FavoriteFolderEntity::class,FavoriteTagEntity::class,SearchHistory::class,CachedImage::class,WatchHistory::class,TrashItem::class,FavoriteItemEntity::class,ComicTagEntity::class,DownloadEntity::class],version=7,exportSchema=false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun comicDao(): ComicDao; abstract fun detailDao(): DetailDao; abstract fun chapterDao(): ChapterDao
    abstract fun folderDao(): FolderDao; abstract fun tagDao(): TagDao; abstract fun searchHistoryDao(): SearchHistoryDao
    abstract fun watchHistoryDao(): WatchHistoryDao; abstract fun trashDao(): TrashDao
    abstract fun favoriteItemDao(): FavoriteItemDao; abstract fun comicTagDao(): ComicTagDao
    abstract fun downloadDao(): DownloadDao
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

/**
 * v4 → v5：收藏从「一行一本 + 一个扁平文件夹 id」升级成「文件树 + 标签」。
 *
 * 迁移步骤：
 *  1. favorite_folders 加 parentId（默认 '' = 根），老文件夹全部落在根层，顺序沿用 sortOrder；
 *  2. 建 favorite_items：本子在哪个文件夹、同层排第几；
 *  3. 建 comic_tags：标签镜像（jm 来源）；
 *  4. 回填：cached_comics 里 isFavorite=1 的行按 addTime **倒序** 赋 sortIndex
 *     （老收藏页是“最新在前”，倒序赋值能让迁移后第一屏观感不变）；
 *     同时把 cached_comics.tags（逗号串）拆成 tag 行写成 source='jm'，
 *     否则筛选面板在没有任何新收藏动作时会一片空白。
 *
 * 为什么回填用游标循环而不是一条窗口函数 SQL：minSdk 26，SQLite 3.25 的窗口函数
 * 要到 Android 11 才有，低版本会直接报语法错误。
 *
 * 注意：**不建索引**。Room 的 TableInfo 校验会把库里多出来的索引当成 schema 不一致
 * （迁移后打开就崩），而收藏表最多几千行，全表扫完全够用。
 */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `favorite_folders` ADD COLUMN `parentId` TEXT NOT NULL DEFAULT ''")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `favorite_items` (" +
                "`comicId` TEXT NOT NULL, `folderId` TEXT NOT NULL DEFAULT '', " +
                "`sortIndex` INTEGER NOT NULL DEFAULT 0, `updatedAt` INTEGER NOT NULL DEFAULT 0, " +
                "PRIMARY KEY(`comicId`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `comic_tags` (" +
                "`comicId` TEXT NOT NULL, `tag` TEXT NOT NULL, `source` TEXT NOT NULL DEFAULT 'custom', " +
                "`updatedAt` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`comicId`, `tag`))"
        )

        val now = System.currentTimeMillis()
        // 按 addTime 倒序回填：index 0 = 收藏页原本的第一本
        db.query("SELECT `id`, `favoriteFolder`, `tags` FROM `cached_comics` WHERE `isFavorite`=1 ORDER BY `addTime` DESC").use { c ->
            var index = 0
            while (c.moveToNext()) {
                val id = c.getString(0) ?: ""
                if (id.isEmpty()) continue
                val folderId = c.getString(1) ?: ""
                val tagText = c.getString(2) ?: ""
                db.execSQL(
                    "INSERT OR REPLACE INTO `favorite_items`(`comicId`, `folderId`, `sortIndex`, `updatedAt`) VALUES(?,?,?,?)",
                    arrayOf<Any>(id, folderId, index, now)
                )
                tagText.split(',', '，', ';', '；').asSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .forEach { tag ->
                        db.execSQL(
                            "INSERT OR IGNORE INTO `comic_tags`(`comicId`, `tag`, `source`, `updatedAt`) VALUES(?,?,'jm',?)",
                            arrayOf<Any>(id, tag, now)
                        )
                    }
                index++
            }
        }
    }
}

/**
 * v5 → v6：新增离线下载表。
 *
 * 只建表、不动老数据。列顺序/类型必须与 [DownloadEntity] 完全一致，
 * 否则 Room 打开库时的 TableInfo 校验会判定 schema 不一致并直接崩。
 * 不用 DEFAULT：实体里没有 @ColumnInfo(defaultValue)，期望 schema 就不带默认值。
 */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `downloads` (" +
                "`comicId` TEXT NOT NULL, `name` TEXT NOT NULL, `cover` TEXT NOT NULL, " +
                "`chaptersTotal` INTEGER NOT NULL, `chaptersDone` INTEGER NOT NULL, " +
                "`totalPages` INTEGER NOT NULL, `donePages` INTEGER NOT NULL, " +
                "`status` INTEGER NOT NULL, `sizeBytes` INTEGER NOT NULL, " +
                "`updatedAt` INTEGER NOT NULL, `error` TEXT NOT NULL, " +
                "PRIMARY KEY(`comicId`))"
        )
    }
}

/**
 * v6 → v7：downloads 表加 `author` 列（下载页卡片离线显示作者，不必回网络查详情）。
 *
 * 为什么带 `NOT NULL DEFAULT ''`：ALTER TABLE 加列时 SQLite 必须给已存在的行一个值，
 * 而实体里 author 是非空 String；不给默认值，老记录读出来就是 null → Room 反序列化直接崩。
 * 实体没写 @ColumnInfo(defaultValue)，所以期望 schema 不带默认值——Room 的 TableInfo 校验
 * 只在「两侧都来自实体」时比较默认值，这与本文件 MIGRATION_3_4（trash.folderName）同一套路，
 * 已在 v1.1.x 线上验证过不会误判 schema 不一致。
 *
 * 新装用户不走这里：Room 直接按实体建 v7 表（列含 author），两条路径的最终 schema 必须一致。
 */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `downloads` ADD COLUMN `author` TEXT NOT NULL DEFAULT ''")
    }
}

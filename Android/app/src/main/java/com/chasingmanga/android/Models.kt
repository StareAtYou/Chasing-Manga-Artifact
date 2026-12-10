package com.chasingmanga.android

data class MangaSource(val id:String, val name:String, val baseUrl:String, val kind:String, val enabled:Boolean=true, val custom:Boolean=false)
data class MangaWork(val sourceId:String, val url:String, val title:String, val cover:String="", val author:String="", val summary:String="") { val key:String get() = "$sourceId|$url" }
data class MangaChapter(val workKey:String, val url:String, val title:String, val ordinal:Int, val access:String="available") { val key:String get() = "$workKey|$url" }
data class MangaPage(val url:String, val referer:String?=null, val encoding:String?=null)
data class MangaGenre(val title:String, val url:String)
data class MangaSection(val title:String, val works:List<MangaWork>, val url:String="")
data class MangaCatalog(val genres:List<MangaGenre>, val sections:List<MangaSection>)
data class ShelfEntry(val id:String, val title:String, val works:List<MangaWork>, val preferredKey:String, val addedAt:Long=System.currentTimeMillis())
data class ReadingProgress(val workKey:String, val chapterUrl:String, val chapterTitle:String, val page:Int=0, val offset:Float=0f, val updatedAt:Long=System.currentTimeMillis())
data class DownloadEntry(val id:String, val work:MangaWork, val chapter:MangaChapter, val state:String="queued", val completed:Int=0, val total:Int=0, val error:String="")
data class ReaderPreferences(val mode:String="scroll", val rtl:Boolean=false, val background:String="system")

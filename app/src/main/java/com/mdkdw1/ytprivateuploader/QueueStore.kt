package com.mdkdw1.ytprivateuploader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class QueueItem(
    val uri: String,
    var title: String,
    var status: String = "대기", // 대기/업로드 중/완료/건너뜀/실패
    var error: String = "",
    var target: String = "youtube", // youtube/drive
    var progress: Int = 0 // 현재 항목 업로드 진행률 0~100
)

object QueueStore {
    const val MAX = 8

    fun load(context: Context): MutableList<QueueItem> {
        val raw = context.getSharedPreferences("upload", Context.MODE_PRIVATE)
            .getString("queue", "[]") ?: "[]"
        val list = mutableListOf<QueueItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(QueueItem(
                    o.getString("uri"), o.getString("title"),
                    o.optString("status", "대기"), o.optString("error", ""),
                    o.optString("target", "youtube"),
                    o.optInt("progress", 0).coerceIn(0, 100)
                ))
            }
        } catch (_: Exception) { }
        return list
    }

    fun save(context: Context, items: List<QueueItem>) {
        val arr = JSONArray()
        items.take(MAX).forEach {
            arr.put(JSONObject().apply {
                put("uri", it.uri); put("title", it.title); put("status", it.status)
                put("error", it.error); put("target", it.target); put("progress", it.progress)
            })
        }
        context.getSharedPreferences("upload", Context.MODE_PRIVATE).edit()
            .putString("queue", arr.toString()).apply()
    }

    fun summary(items: List<QueueItem>): String {
        if (items.isEmpty()) return "선택된 동영상 없음"
        val done = items.count { it.status == "완료" || it.status == "건너뜀" }
        return items.mapIndexed { i, it ->
            "${i + 1}. [${it.status}] [${if (it.target == "drive") "드라이브" else "유튜브"}] ${it.title}" +
                if (it.error.isNotBlank()) "\n   실패 사유: ${it.error}" else ""
        }.joinToString("\n") + "\n전체 진행률: $done/${items.size} 완료"
    }
}

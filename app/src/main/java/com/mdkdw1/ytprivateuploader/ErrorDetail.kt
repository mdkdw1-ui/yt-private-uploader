package com.mdkdw1.ytprivateuploader

import org.json.JSONObject

/** 업로드/로그인 실패를 종류별로 구분해 원문 그대로 보여주기 위한 상세 오류. */
class UploadException(
    val category: String,
    val httpCode: Int = 0,
    val reason: String = "",
    val apiMessage: String = "",
    val body: String = "",
    cause: Throwable? = null
) : Exception(apiMessage.ifBlank { category }, cause) {

    fun detail(): String {
        val sb = StringBuilder()
        sb.append("분류: ").append(category)
        if (httpCode != 0) sb.append("\nHTTP 상태 코드: ").append(httpCode)
        if (reason.isNotBlank()) sb.append("\nreason: ").append(reason)
        if (apiMessage.isNotBlank()) sb.append("\nerror.message: ").append(apiMessage)
        cause?.let {
            sb.append("\n예외: ").append(it.javaClass.name)
            if (!it.message.isNullOrBlank()) sb.append(": ").append(it.message)
        }
        if (body.isNotBlank() && body.trim() != apiMessage.trim()) {
            sb.append("\n응답 본문: ").append(body.take(2000))
        }
        return sb.toString()
    }
}

object ErrorDetail {

    /** YouTube API 오류 본문(JSON)에서 code/message/reason을 꺼내 분류한다. */
    fun fromHttp(stage: String, httpCode: Int, body: String): UploadException {
        var reason = ""
        var message = ""
        var status = ""
        try {
            val err = JSONObject(body).optJSONObject("error")
            if (err != null) {
                message = err.optString("message", "")
                status = err.optString("status", "")
                val errors = err.optJSONArray("errors")
                if (errors != null && errors.length() > 0) {
                    reason = errors.getJSONObject(0).optString("reason", "")
                }
                if (reason.isBlank()) reason = status
            }
        } catch (_: Exception) { }
        if (message.isBlank()) message = body.take(500)
        val category = classify(httpCode, reason, message)
        return UploadException("$stage · $category", httpCode, reason, message, body)
    }

    fun classify(httpCode: Int, reason: String, message: String): String {
        val r = reason.lowercase()
        val m = message.lowercase()
        return when {
            r.contains("quota") || r.contains("dailylimit") || r.contains("uploadlimit") ||
                r.contains("ratelimit") || m.contains("quota") ->
                "할당량 초과 (YouTube API 쿼터/업로드 한도)"
            httpCode == 401 || r.contains("autherror") || r.contains("invalidcredentials") ||
                m.contains("invalid credentials") || m.contains("unauthorized") ->
                "토큰 오류 (인증 만료/무효 · 다시 로그인 필요)"
            httpCode == 403 && (r.contains("forbidden") || r.contains("insufficient") ||
                r.contains("permission") || m.contains("permission") || m.contains("forbidden")) ->
                "권한 거부 (채널 권한/스코프 부족)"
            httpCode == 403 -> "권한 거부 (HTTP 403)"
            httpCode == 400 -> "요청 오류 (HTTP 400 · 제목/파일 형식 확인)"
            httpCode in 500..599 -> "YouTube 서버 오류 (HTTP $httpCode · 잠시 후 재시도)"
            httpCode != 0 -> "HTTP 오류 ($httpCode)"
            else -> "알 수 없는 오류"
        }
    }

    /** 일반 예외를 종류·메시지·원인 체인까지 그대로 문자열로 만든다. */
    fun fromThrowable(stage: String, e: Throwable): String {
        val sb = StringBuilder()
        sb.append("분류: ").append(stage)
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth < 5) {
            sb.append(if (depth == 0) "\n예외: " else "\n원인: ")
                .append(cur.javaClass.name)
            if (!cur.message.isNullOrBlank()) sb.append(": ").append(cur.message)
            cur = cur.cause
            depth++
        }
        return sb.toString()
    }
}

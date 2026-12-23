package com.example.testcases.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Понятная человеку ошибка сервера. [code] — код Firebase, по нему решаем, что делать дальше. */
class CloudException(message: String, val code: String = "") : Exception(message)

internal class CloudTokens(val idToken: String, val refreshToken: String, val uid: String, val expiresAt: Long)

/** Кейс, прочитанный с сервера. */
internal class RemoteCase(
    val id: String,
    val contentHash: String,
    val status: String,
    val hasBug: Boolean,
    val bugText: String,
    val updatedAt: String,
    val updateTime: String
)

/**
 * Запросы к Firebase обычным HTTPS, без дополнительных библиотек.
 * Ключ ниже не секретный: он же виден в коде веб-страницы. Данные защищают правила доступа на сервере.
 */
internal object CloudApi {
    private const val KEY = "AIzaSyBURRrz-GS1xD5AlTFbxSHPitR19m2bQnI"
    private const val DOCS = "projects/testcases-df1a1/databases/(default)/documents"

    var authUrl = "https://identitytoolkit.googleapis.com/v1"
    var tokenUrl = "https://securetoken.googleapis.com/v1"
    var storeUrl = "https://firestore.googleapis.com/v1"

    // ------------------------------------------------------------------ вход

    /** Вход по почте и паролю. Пароль нигде не сохраняется. */
    fun signIn(email: String, password: String): CloudTokens {
        val r = JSONObject(
            post(
                "$authUrl/accounts:signInWithPassword?key=$KEY",
                JSONObject().put("email", email).put("password", password).put("returnSecureToken", true).toString()
            )
        )
        return CloudTokens(
            r.getString("idToken"), r.getString("refreshToken"), r.getString("localId"),
            expiry(r.getString("expiresIn"))
        )
    }

    fun isEmailVerified(idToken: String): Boolean {
        val r = JSONObject(
            post("$authUrl/accounts:lookup?key=$KEY", JSONObject().put("idToken", idToken).toString())
        )
        return r.getJSONArray("users").getJSONObject(0).optBoolean("emailVerified", false)
    }

    fun refresh(refreshToken: String): CloudTokens {
        val r = JSONObject(
            post(
                "$tokenUrl/token?key=$KEY",
                "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(refreshToken, "UTF-8"),
                type = "application/x-www-form-urlencoded"
            )
        )
        return CloudTokens(
            r.getString("id_token"), r.getString("refresh_token"), r.getString("user_id"),
            expiry(r.getString("expires_in"))
        )
    }

    // Обновляем за пять минут до конца срока
    private fun expiry(seconds: String) = System.currentTimeMillis() + ((seconds.toLongOrNull() ?: 3600L) - 300L) * 1000L

    // ------------------------------------------------------------------ чтение

    /** Кейсы проекта; если задан [after] — только изменённые позже этого времени. */
    fun cases(token: String, remoteId: String, after: String?): List<RemoteCase> {
        val query = JSONObject().put("from", JSONArray().put(JSONObject().put("collectionId", "cases")))
        if (after != null) {
            query.put("where", filter("updatedAt", "GREATER_THAN", JSONObject().put("timestampValue", after)))
        }
        return runQuery(token, "$DOCS/projects/$remoteId", query).map { d ->
            val f = d.optJSONObject("fields") ?: JSONObject()
            RemoteCase(
                id = d.getString("name").substringAfterLast('/'),
                contentHash = value(f, "h", "stringValue"),
                status = value(f, "status", "stringValue"),
                hasBug = f.optJSONObject("hasBug")?.optBoolean("booleanValue", false) ?: false,
                bugText = value(f, "bugText", "stringValue"),
                updatedAt = value(f, "updatedAt", "timestampValue"),
                updateTime = d.getString("updateTime")
            )
        }
    }

    /** Все проекты владельца на сервере: id и название. */
    fun ownProjects(token: String, uid: String): List<Pair<String, String>> {
        val query = JSONObject()
            .put("from", JSONArray().put(JSONObject().put("collectionId", "projects")))
            .put("where", filter("owner", "EQUAL", text(uid)))
        return runQuery(token, DOCS, query).map { d ->
            d.getString("name").substringAfterLast('/') to
                value(d.optJSONObject("fields") ?: JSONObject(), "name", "stringValue")
        }
    }

    private fun filter(field: String, op: String, value: JSONObject) = JSONObject().put(
        "fieldFilter",
        JSONObject().put("field", JSONObject().put("fieldPath", field)).put("op", op).put("value", value)
    )

    private fun runQuery(token: String, parent: String, query: JSONObject): List<JSONObject> {
        val rows = JSONArray(
            post("$storeUrl/$parent:runQuery", JSONObject().put("structuredQuery", query).toString(), token)
        )
        return (0 until rows.length()).mapNotNull { rows.getJSONObject(it).optJSONObject("document") }
    }

    private fun value(fields: JSONObject, name: String, type: String): String =
        fields.optJSONObject(name)?.optString(type, "") ?: ""

    // ------------------------------------------------------------------ запись

    fun projectPath(remoteId: String) = "$DOCS/projects/$remoteId"
    fun casePath(remoteId: String, caseId: String) = "$DOCS/projects/$remoteId/cases/$caseId"

    fun text(v: String): JSONObject = JSONObject().put("stringValue", v)
    fun number(v: Int): JSONObject = JSONObject().put("integerValue", v.toString())
    fun flag(v: Boolean): JSONObject = JSONObject().put("booleanValue", v)
    fun empty(): JSONObject = JSONObject().put("nullValue", JSONObject.NULL)
    fun list(items: List<JSONObject>): JSONObject =
        JSONObject().put("arrayValue", JSONObject().put("values", JSONArray().also { a -> items.forEach { a.put(it) } }))
    fun map(items: Map<String, JSONObject>): JSONObject =
        JSONObject().put("mapValue", JSONObject().put("fields", fields(items)))

    private fun fields(items: Map<String, JSONObject>) =
        JSONObject().also { o -> items.forEach { (k, v) -> o.put(k, v) } }

    /**
     * Запись документа: меняются только поля из [items], время ставит сервер.
     * [expected] — версия, которую мы видели; если документ с тех пор изменили, сервер откажет.
     * [create] — документа ещё не должно быть.
     */
    fun write(path: String, items: Map<String, JSONObject>, expected: String? = null, create: Boolean = false): JSONObject {
        val w = JSONObject()
            .put("update", JSONObject().put("name", path).put("fields", fields(items)))
            .put(
                "updateTransforms",
                JSONArray().put(JSONObject().put("fieldPath", "updatedAt").put("setToServerValue", "REQUEST_TIME"))
            )
        if (!create) {
            w.put("updateMask", JSONObject().put("fieldPaths", JSONArray().also { a -> items.keys.forEach { a.put(it) } }))
        }
        if (create) {
            w.put("currentDocument", JSONObject().put("exists", false))
        } else if (expected != null) {
            w.put("currentDocument", JSONObject().put("updateTime", expected))
        }
        return w
    }

    fun delete(path: String): JSONObject = JSONObject().put("delete", path)

    /** Отправляет записи одним пакетом: либо проходят все, либо ни одна. Возвращает новые версии документов. */
    fun commit(token: String, writes: List<JSONObject>): List<String> {
        val body = JSONObject().put("writes", JSONArray().also { a -> writes.forEach { a.put(it) } })
        val r = JSONObject(post("$storeUrl/$DOCS:commit", body.toString(), token))
        val commitTime = r.optString("commitTime", "")
        val results = r.optJSONArray("writeResults") ?: JSONArray()
        return writes.indices.map { i -> results.optJSONObject(i)?.optString("updateTime", commitTime) ?: commitTime }
    }

    // ------------------------------------------------------------------ сеть

    private fun post(url: String, body: String, token: String? = null, type: String = "application/json"): String {
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "$type; charset=utf-8")
                if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val status = c.responseCode
                if (status in 200..299) {
                    return c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                }
                val answer = c.errorStream?.use { it.readBytes() }?.toString(Charsets.UTF_8).orEmpty()
                throw failure(status, answer)
            } finally {
                c.disconnect()
            }
        } catch (e: IOException) {
            throw CloudException("Нет связи с сервером. Проверьте интернет.", "NETWORK")
        }
    }

    private fun failure(status: Int, answer: String): CloudException {
        val root = runCatching {
            if (answer.trimStart().startsWith("[")) JSONArray(answer).getJSONObject(0) else JSONObject(answer)
        }.getOrNull()
        val error = root?.optJSONObject("error")
        val message = error?.optString("message", "").orEmpty()
        val code = message.substringBefore(' ').takeIf { it.matches(Regex("[A-Z_]{5,}")) }
            ?: error?.optString("status", "").orEmpty()
        val text = when (code) {
            "INVALID_LOGIN_CREDENTIALS", "EMAIL_NOT_FOUND", "INVALID_PASSWORD" -> "Неверная почта или пароль."
            "INVALID_EMAIL" -> "Проверьте адрес почты."
            "TOO_MANY_ATTEMPTS_TRY_LATER" -> "Слишком много попыток. Подождите немного и попробуйте снова."
            "TOKEN_EXPIRED", "INVALID_REFRESH_TOKEN", "USER_NOT_FOUND", "USER_DISABLED", "UNAUTHENTICATED" ->
                "Вход устарел. Выйдите и войдите ещё раз."
            "PERMISSION_DENIED" -> "Сервер не дал доступ. Войдите с почтой владельца."
            "RESOURCE_EXHAUSTED" -> "Исчерпан бесплатный дневной лимит сервера. Попробуйте завтра."
            else -> "Ошибка сервера ($status${if (code.isEmpty()) "" else " $code"})."
        }
        return CloudException(text, code)
    }
}

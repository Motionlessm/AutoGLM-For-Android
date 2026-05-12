package com.kevinluo.autoglm.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.kevinluo.autoglm.action.AgentAction
import com.kevinluo.autoglm.util.Logger
import org.json.JSONArray
import org.json.JSONObject

data class MemoryActionRecord(
    val stepNumber: Int,
    val actionType: String,
    val summary: String,
    val success: Boolean,
    val message: String? = null,
)

private data class MemoryIntent(
    val targetApp: String?,
    val actionTypes: List<String>,
)

private data class MemoryHint(
    val source: String,
    val actionType: String,
    val targetApp: String?,
    val successCount: Int,
    val sequence: String,
)

class MemoryManager private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE atomic_memory (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                action_type TEXT NOT NULL,
                target_app TEXT,
                parameter TEXT,
                ui_feature TEXT NOT NULL DEFAULT 'global',
                success_sequence TEXT NOT NULL,
                success_count INTEGER NOT NULL DEFAULT 1,
                last_used INTEGER NOT NULL,
                UNIQUE(action_type, target_app, parameter, ui_feature)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_atomic_lookup ON atomic_memory(action_type, target_app, success_count, last_used)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS atomic_memory")
        onCreate(db)
    }

    fun buildMemoryPrompt(task: String): String {
        val hints = retrieveHints(task)
        if (hints.isEmpty()) {
            return ""
        }

        return buildString {
            appendLine("【本地成功经验】")
            appendLine("以下经验来自本机历史成功原子操作，只作为参考；如果当前界面不匹配，请重新观察截图并自行探索。")
            hints.forEachIndexed { index, hint ->
                append("- 经验 ${index + 1}: ")
                append(formatAtomicHint(hint))
                append(" 成功次数: ${hint.successCount}。")
                val sequenceSummary = summarizeSequence(hint.sequence)
                if (sequenceSummary.isNotBlank()) {
                    append(" 动作摘要: $sequenceSummary")
                }
                appendLine()
            }
        }.trim()
    }

    fun recordSuccessfulTask(task: String, actions: List<MemoryActionRecord>) {
        if (task.isBlank() || actions.isEmpty()) {
            return
        }

        val now = System.currentTimeMillis()
        val db = writableDatabase

        db.beginTransaction()
        try {
            extractAtomicMemories(task, actions).forEach { atom ->
                upsertAtomicMemory(
                    db = db,
                    actionType = atom.actionType,
                    targetApp = atom.targetApp,
                    parameter = atom.parameter,
                    sequence = atom.sequence,
                    now = now,
                )
            }
            db.setTransactionSuccessful()
            Logger.i(TAG, "Recorded atomic local memory: actions=${actions.size}")
        } catch (e: Exception) {
            Logger.e(TAG, "Failed to record local memory", e)
        } finally {
            db.endTransaction()
        }
    }

    fun createActionRecord(
        stepNumber: Int,
        action: AgentAction,
        success: Boolean,
        message: String?,
    ): MemoryActionRecord =
        MemoryActionRecord(
            stepNumber = stepNumber,
            actionType = action.toMemoryActionType(),
            summary = action.toSafeSummary(),
            success = success,
            message = message?.take(MAX_MESSAGE_LENGTH),
        )

    private fun retrieveHints(task: String): List<MemoryHint> {
        val db = readableDatabase
        val hints = mutableListOf<MemoryHint>()

        val intent = inferIntent(task)
        val whereParts = mutableListOf<String>()
        val args = mutableListOf<String>()

        if (intent.actionTypes.isNotEmpty()) {
            whereParts += "action_type IN (${intent.actionTypes.joinToString(",") { "?" }})"
            args += intent.actionTypes
        }
        intent.targetApp?.let {
            whereParts += "target_app = ?"
            args += it
        }

        if (whereParts.isNotEmpty()) {
            db.query(
                "atomic_memory",
                arrayOf("action_type", "target_app", "success_sequence", "success_count"),
                whereParts.joinToString(" OR "),
                args.toTypedArray(),
                null,
                null,
                "success_count DESC, last_used DESC",
                "3",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    hints += MemoryHint(
                        source = SOURCE_ATOMIC,
                        actionType = cursor.getString(cursor.getColumnIndexOrThrow("action_type")),
                        targetApp = cursor.getString(cursor.getColumnIndexOrThrow("target_app")),
                        successCount = cursor.getInt(cursor.getColumnIndexOrThrow("success_count")),
                        sequence = cursor.getString(cursor.getColumnIndexOrThrow("success_sequence")),
                    )
                }
            }
        }

        return hints.distinctBy { "${it.source}:${it.actionType}:${it.targetApp}:${it.sequence}" }.take(MAX_HINTS)
    }

    private fun upsertAtomicMemory(
        db: SQLiteDatabase,
        actionType: String,
        targetApp: String?,
        parameter: String?,
        sequence: String,
        now: Long,
    ) {
        val values =
            ContentValues().apply {
                put("action_type", actionType)
                put("target_app", targetApp)
                put("parameter", parameter)
                put("ui_feature", UI_FEATURE_GLOBAL)
                put("success_sequence", sequence)
                put("success_count", 1)
                put("last_used", now)
            }
        val rowId = db.insertWithOnConflict("atomic_memory", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        if (rowId == -1L) {
            db.execSQL(
                """
                UPDATE atomic_memory
                SET success_sequence = ?, success_count = success_count + 1, last_used = ?
                WHERE action_type = ?
                  AND IFNULL(target_app, '') = IFNULL(?, '')
                  AND IFNULL(parameter, '') = IFNULL(?, '')
                  AND ui_feature = ?
                """.trimIndent(),
                arrayOf(sequence, now, actionType, targetApp, parameter, UI_FEATURE_GLOBAL),
            )
        }
    }

    private fun extractAtomicMemories(task: String, actions: List<MemoryActionRecord>): List<AtomicCandidate> {
        val intent = inferIntent(task)
        val candidates = mutableListOf<AtomicCandidate>()

        actions.filter { it.success && it.actionType == "open_app" }.forEach { action ->
            candidates +=
                AtomicCandidate(
                    actionType = "open_app",
                    targetApp = intent.targetApp,
                    parameter = null,
                    sequence = serializeSequence(listOf(action)),
                )
        }

        val typeActions = actions.filter { it.success && it.actionType in setOf("type_text", "type_name") }
        if (typeActions.isNotEmpty() && "search_contact" in intent.actionTypes) {
            candidates +=
                AtomicCandidate(
                    actionType = "search_contact",
                    targetApp = intent.targetApp,
                    parameter = null,
                    sequence = serializeSequence(typeActions.take(2)),
                )
        }
        if (typeActions.isNotEmpty() && "send_message" in intent.actionTypes) {
            candidates +=
                AtomicCandidate(
                    actionType = "send_message",
                    targetApp = intent.targetApp,
                    parameter = null,
                    sequence = serializeSequence(actions.takeLast(4)),
                )
        }

        return candidates
    }

    private fun inferIntent(task: String): MemoryIntent {
        val lower = task.lowercase()
        val actionTypes = mutableListOf<String>()
        if (lower.contains("打开") || lower.contains("启动") || lower.contains("open")) {
            actionTypes += "open_app"
        }
        if (lower.contains("搜索") || lower.contains("查找") || lower.contains("联系人") || lower.contains("给")) {
            actionTypes += "search_contact"
        }
        if (lower.contains("发送") || lower.contains("发") || lower.contains("消息") || lower.contains("send")) {
            actionTypes += "send_message"
        }

        val targetApp =
            COMMON_APPS.entries.firstOrNull { (keyword, _) -> task.contains(keyword, ignoreCase = true) }?.value

        return MemoryIntent(targetApp = targetApp, actionTypes = actionTypes.distinct())
    }

    private fun serializeSequence(actions: List<MemoryActionRecord>): String {
        val array = JSONArray()
        actions.forEach { action ->
            array.put(
                JSONObject()
                    .put("step", action.stepNumber)
                    .put("type", action.actionType)
                    .put("summary", action.summary)
                    .put("success", action.success),
            )
        }
        return array.toString()
    }

    private fun summarizeSequence(sequence: String): String =
        try {
            val array = JSONArray(sequence)
            buildList {
                for (i in 0 until minOf(array.length(), MAX_SEQUENCE_SUMMARY_ITEMS)) {
                    add(array.getJSONObject(i).optString("summary"))
                }
            }.filter { it.isNotBlank() }.joinToString(" -> ")
        } catch (_: Exception) {
            ""
        }

    private fun formatAtomicHint(hint: MemoryHint): String =
        when (hint.actionType) {
            "open_app" -> "打开应用时，优先使用历史成功的启动方式。"
            "search_contact" -> "查找联系人时，优先寻找搜索入口并输入联系人名称。"
            "send_message" -> "发送消息时，先确认输入框，再输入内容并点击发送。"
            else -> "可参考过去的同类操作经验。"
        }

    private fun AgentAction.toMemoryActionType(): String =
        when (this) {
            is AgentAction.Launch -> "open_app"
            is AgentAction.Type -> "type_text"
            is AgentAction.TypeName -> "type_name"
            is AgentAction.Tap -> "tap"
            is AgentAction.Swipe -> "swipe"
            is AgentAction.LongPress -> "long_press"
            is AgentAction.DoubleTap -> "double_tap"
            is AgentAction.Wait -> "wait"
            is AgentAction.Finish -> "finish"
            is AgentAction.Back -> "back"
            is AgentAction.Home -> "home"
            is AgentAction.Batch -> "batch"
            else -> this::class.simpleName ?: "action"
        }

    private fun AgentAction.toSafeSummary(): String =
        when (this) {
            is AgentAction.Launch -> "启动应用"
            is AgentAction.Type -> "输入文本"
            is AgentAction.TypeName -> "输入名称"
            is AgentAction.Tap -> "点击坐标($x,$y)"
            is AgentAction.Swipe -> "滑动($startX,$startY)->($endX,$endY)"
            is AgentAction.LongPress -> "长按坐标($x,$y)"
            is AgentAction.DoubleTap -> "双击坐标($x,$y)"
            is AgentAction.Wait -> "等待${durationSeconds}秒"
            is AgentAction.Finish -> "完成任务"
            is AgentAction.Back -> "返回"
            is AgentAction.Home -> "回到主页"
            is AgentAction.Batch -> "批量操作${steps.size}步"
            else -> formatForDisplay().take(MAX_SUMMARY_LENGTH)
        }

    private data class AtomicCandidate(
        val actionType: String,
        val targetApp: String?,
        val parameter: String?,
        val sequence: String,
    )

    companion object {
        private const val TAG = "MemoryManager"
        private const val DB_NAME = "local_memory.db"
        private const val DB_VERSION = 1
        private const val SOURCE_ATOMIC = "atomic"
        private const val UI_FEATURE_GLOBAL = "global"
        private const val MAX_HINTS = 3
        private const val MAX_MESSAGE_LENGTH = 80
        private const val MAX_SUMMARY_LENGTH = 80
        private const val MAX_SEQUENCE_SUMMARY_ITEMS = 5

        private val COMMON_APPS =
            mapOf(
                "钉钉" to "com.alibaba.android.rimet",
                "微信" to "com.tencent.mm",
                "飞书" to "com.ss.android.lark",
                "lark" to "com.ss.android.lark",
                "qq" to "com.tencent.mobileqq",
            )

        @Volatile
        private var instance: MemoryManager? = null

        fun getInstance(context: Context): MemoryManager =
            instance ?: synchronized(this) {
                instance ?: MemoryManager(context.applicationContext).also { instance = it }
            }
    }
}

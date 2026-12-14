package com.dailysatori.service.assistant.data

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.AssistantStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Small on-device concept space, not an embedding model. Each concept is one dimension; a phrase
 * can activate multiple dimensions. Local document frequency downweights ubiquitous concepts.
 * Only numeric weights and record identities survive a query, never text or an open cursor.
 */
internal class AssistantSemanticIndex(driver: SqlDriver) {
    data class Hit(val score: Int, val field: Int = -1, val start: Int = 0)
    private val store = AssistantStore(driver)
    private val mutex = Mutex()
    private data class Vector(val version: String, val weights: Map<Int, Double>)
    private val cache = mutableMapOf<String, MutableMap<String, Vector>>()
    internal var builds = 0L
        private set

    suspend fun rank(spec: AssistantSource, query: Map<Int, Double>, visible: String,
        fields: Collection<String>, range: LongRange?, scrub: (String) -> String): Map<String, Hit> {
        if (query.isEmpty() || spec.name !in AssistantFeatureIndex.sources) return emptyMap()
        return mutex.withLock {
            val entries = cache.getOrPut(spec.name) { mutableMapOf() }
            val versions = versions(spec, visible)
            entries.keys.retainAll(versions.keys)
            val changed = versions.filter { (id, version) -> entries[id]?.version != version.first }.keys
            if (changed.isNotEmpty()) {
                val projection = fields.joinToString { "substr($it,1,$FIELD_LIMIT)" }
                val sql = "SELECT r.id, $projection FROM ${spec.table} r WHERE r.id IN (" +
                    changed.joinToString { "?" } + ") AND $visible"
                store.rows(sql, *changed.toTypedArray()) { cursor ->
                    val id = cursor.getString(0)!!
                    val text = fields.indices.joinToString("\n") { cursor.getString(it + 1).orEmpty() }
                    entries[id] = Vector(versions.getValue(id).first, weights(scrub(text)))
                    builds++
                }
            }
            val candidates = entries.filter { (id, _) -> range == null || versions.getValue(id).second in range }
            val pending = score(query, candidates).mapValues { Hit(it.value) }
            (pending + persisted(spec, query, visible, range)).entries.sortedByDescending { it.value.score }
                .take(8).associate { it.toPair() }
        }
    }

    /** Match a single window, not unrelated concepts in different parts of a document. */
    private fun persisted(spec: AssistantSource, query: Map<Int, Double>, visible: String, range: LongRange?): Map<String, Hit> {
        val dimensions = query.keys.joinToString()
        val weight = query.entries.joinToString(" ") { (dim, value) -> "WHEN $dim THEN $value" }
        val date = if (range == null) "" else "AND r.created_at BETWEEN ${range.first} AND ${range.last}"
        val sql = """SELECT w.record_id,p.field_no,p.position,
            SUM(p.weight * (CASE p.dimension $weight END)) AS dot,
            (SELECT SUM(z.weight*z.weight) FROM assistant_feature_posting z
                WHERE z.version=p.version AND z.field_no=p.field_no AND z.position=p.position) AS norm
            FROM assistant_feature_posting p JOIN assistant_feature_work w ON w.version=p.version
            JOIN ${spec.table} r ON r.id=w.record_id
            WHERE w.source=? AND w.ready=1 AND p.dimension IN ($dimensions) AND $visible $date
            GROUP BY p.version,p.field_no,p.position
            ORDER BY dot*dot/norm DESC,r.created_at DESC,p.position ASC LIMIT 64"""
        val queryNorm = sqrt(query.values.sumOf { it * it })
        return store.rows(sql, spec.name) {
            val similarity = it.getDouble(3)!! / (sqrt(it.getDouble(4)!!) * queryNorm)
            it.getString(0)!! to Hit((similarity * 90).toInt(), it.getLong(1)!!.toInt(), it.getLong(2)!!.toInt())
        }.filter { it.second.score >= 31 }.distinctBy { it.first }.take(8).toMap()
    }

    private fun versions(spec: AssistantSource, visible: String): Map<String, Pair<String, Long>> {
        if (store.text("""SELECT 1 FROM assistant_feature_cursor WHERE source=? AND last_key=?
                AND NOT EXISTS(SELECT 1 FROM assistant_feature_work WHERE ready=0 AND source=?)""",
                spec.name, Long.MAX_VALUE, spec.name) != null) return emptyMap()
        val version = when (spec.name) {
            "article" -> """r.updated_at || ':' || COALESCE((SELECT s.body_hash || ':' || COALESCE(MAX(ar.rowid),0)
                FROM article_ai_source s LEFT JOIN article_ai_result ar ON ar.body_hash=s.body_hash
                WHERE s.article_id=r.id), '')"""
            "idea_topic" -> "r.updated_at || ':' || r.context_revision"
            else -> "r.updated_at"
        }
        return store.rows("SELECT r.id, ($version) || ':' || COALESCE(w.version,0), r.created_at FROM ${spec.table} r " +
            "LEFT JOIN assistant_feature_work w ON w.source='${spec.name}' AND w.record_id=CAST(r.id AS TEXT) " +
            "WHERE COALESCE(w.ready,0)=0 AND $visible " +
            "ORDER BY r.created_at DESC,r.id DESC LIMIT $MAX_RECORDS") {
            it.getString(0)!! to (it.getString(1).orEmpty() to it.getLong(2)!!)
        }.toMap()
    }

    private fun score(query: Map<Int, Double>, docs: Map<String, Vector>): Map<String, Int> {
        val frequencies = docs.values.flatMap { it.weights.keys }.groupingBy { it }.eachCount()
        val idf = frequencies.mapValues { (_, n) -> 1.0 + ln((docs.size + 1.0) / (n + 1)) }
        fun norm(v: Map<Int, Double>) = sqrt(v.entries.sumOf { (i, w) ->
            val weighted = w * (idf[i] ?: 1.0)
            weighted * weighted
        })
        val queryNorm = norm(query)
        return docs.mapNotNull { (id, doc) ->
            val dot = query.entries.sumOf { (i, weight) ->
                val factor = idf[i] ?: 1.0
                weight * (doc.weights[i] ?: 0.0) * factor * factor
            }
            if (dot == 0.0) return@mapNotNull null
            val similarity = dot / (queryNorm * norm(doc.weights))
            if (similarity < 0.35) null else id to (similarity * 90).toInt()
        }.sortedByDescending { it.second }.take(8).toMap()
    }

    companion object {
        private const val MAX_RECORDS = 96
        const val FIELD_LIMIT = 1024
        // General everyday vocabulary, deliberately independent of record IDs and sample questions.
        private val families = """
            睡眠 失眠 睡不着 入睡 作息 熬夜 早醒 睡觉
            压力 焦虑 紧张 放松 解压 情绪 心理 调节心态
            运动 健身 锻炼 训练 热身 拉伸 体育
            跑步 慢跑 马拉松 长跑 跑鞋
            健康 就医 看病 医疗 医院 诊疗 治疗
            饮食 营养 食谱 膳食 餐饮
            亲子 育儿 孩子 儿童 小朋友 幼儿 家长
            沟通 交流 表达 倾听 谈话 对话
            教育 学习 课程 授课 教学 培训
            阅读 读书 看书 书籍 读物 书单
            写作 创作 撰写 写文章 文稿
            专注 注意力 分心 干扰 集中精力
            时间管理 日程 待办 优先级 时间规划 时间安排 日历
            效率 效能 生产力 自动化 提效
            复盘 回顾 总结 反思 经验教训
            离职 辞职 跳槽 换工作 辞呈
            工作 职业 职场 办公 上班 就业
            远程 异地 线上 在线办公 居家办公
            协作 合作 团队 配合 协同
            创业 初创 公司创立 创办 企业家
            通勤 上班路 代步 出行
            骑行 自行车 单车 骑车
            旅游 旅行 出游 度假 休假 旅途 游玩
            天气 气温 气候 气象 预报
            高温 暑热 炎热 避暑 酷暑 纳凉 消暑
            摄影 照相 相机 拍摄 拍照 镜头
            音乐 乐器 演奏 旋律 乐曲
            绘画 画画 油画 美术 画作
            烹饪 做饭 下厨 料理 烧菜
            烘焙 面包 吐司 糕点 蛋糕 烤箱
            家居 居家 房间 住宅 家庭 家里
            收纳 断舍离 杂物 闲置物 整理房间
            栽培 种植 种菜 园艺 植物 蔬菜
            生态 环境 环保 低碳 减排 污染
            森林 林地 树木 植被 林业
            财务 理财 收支 资金 金钱
            存款 储蓄 存钱 积蓄 储备金
            应急 备用金 救急 紧急 预备金
            支出 开销 开支 花销 花费 生活费
            预算 省钱 节约 节省 成本控制
            投资 证券 股票 债券 资产配置 仓位 基金 理财
            退休金 养老金 养老保险 退休 养老
            房贷 按揭 贷款 借贷 借款
            备份 容灾 恢复数据 备灾 数据恢复
            文档 文件 资料 文献
            计算机 电脑 笔记本电脑 主机
            开发 编程 程序 代码 软件 工程师
            机器学习 人工智能 大模型 深度学习 神经网络
            数据库 存储 数据表 索引
            隐私 权限 授权 个人信息
            交通 公交 地铁 公共汽车 公共运输
            心情 情感 感受 情绪
            爱好 兴趣 嗜好
            猫咪 小猫 宠物猫 猫粮
            狗狗 犬类 小狗 宠物犬
        """.trimIndent().lines().map { it.split(' ').distinct() }
        private val phrases = families.flatMapIndexed { dimension, words -> words.map { it to dimension } }
            .groupBy { it.first.first() }

        // Unlike retrieval weights, no substring or shared character can establish a
        // relation here. The caller must separately prove a class request and action.
        fun sameFamily(topic: String, member: String) =
            families.any { topic in it && member in it }

        /** SQLite substr uses Unicode code points; Kotlin read_record uses UTF-16 in redacted text. */
        fun locate(text: String, hit: Hit, query: Map<Int, Double>): Int? {
            var start = 0
            repeat(hit.start.coerceAtMost(text.length)) {
                if (start >= text.length) return null
                start += if (text[start].isHighSurrogate()) 2 else 1
            }
            val end = (start + AssistantFeatureIndex.STEP + AssistantFeatureIndex.OVERLAP).coerceAtMost(text.length)
            return (start until end).firstOrNull { i ->
                phrases[text[i]]?.any { (word, dimension) -> dimension in query && text.startsWith(word, i) } == true
            }
        }

        fun weights(text: String): Map<Int, Double> {
            val counts = mutableMapOf<Int, Int>()
            text.forEachIndexed { i, char ->
                phrases[char]?.forEach { (word, dimension) ->
                    if (text.startsWith(word, i)) counts[dimension] = (counts[dimension] ?: 0) + 1
                }
            }
            return counts.mapValues { 1.0 + ln(it.value.toDouble()) }
        }
    }
}

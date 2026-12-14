package com.dailysatori.service.assistant.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.assistant.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.TimeSource

/** Frozen, public synthetic questions. Retrieval/identity metrics, NOT an LLM answer-quality score. */
class AssistantHybridEvaluationTest {
    private data class Question(val kind: String, val text: String, val expected: Set<String>, val sources: List<String>)
    private val sources = listOf("article", "diary", "book", "book_viewpoint", "idea_topic")
    private val topics = listOf(
        Triple("夏季避暑", "炎热时选择凉爽的山村休假", "酷暑去哪儿纳凉"),
        Triple("应急储备", "每月存款的一部分留作备用金", "突发开支的救急钱"),
        Triple("专注练习", "屏蔽消息干扰，集中注意力", "怎样克服分心"),
        Triple("跑步训练", "慢跑前舒展关节和肌肉", "长距离健身要热身吗"),
        Triple("低碳通勤", "骑自行车上班减少排放", "单车代步的环保办法"),
        Triple("失眠调节", "规律作息改善睡眠质量", "晚上睡不着怎么办"),
        Triple("亲子沟通", "倾听孩子表达自己的想法", "如何与小朋友交流"),
        Triple("家庭烘焙", "面包发酵需要控制温度", "在家做吐司"),
        Triple("植被保护", "森林修复与水土保持", "怎样恢复林地生态"),
        Triple("项目复盘", "团队回顾成功和失败原因", "工作结束后如何总结经验"),
        Triple("仓位管理", "定期调整股票和债券配置", "证券投资如何分配资产"),
        Triple("离线备份", "重要资料另存到独立硬盘", "文件丢失前的容灾方案"),
        Triple("阅读计划", "每天看书并整理摘录", "每天读几页的习惯"),
        Triple("居家收纳", "闲置物品分类整理", "房间如何断舍离"),
        Triple("时间规划", "按任务优先级安排日程", "怎样给待办排顺序"),
        Triple("旅行摄影", "拍摄风景使用广角镜头", "出游照相技巧"),
        Triple("压力缓解", "焦虑时做深呼吸放松", "紧张时怎么平静下来"),
        Triple("预算控制", "减少日常开销避免透支", "生活费怎样省钱"),
        Triple("远程协作", "异地同事共享办公文档", "分布式团队怎么配合"),
        Triple("蔬菜栽培", "在阳台种植番茄和生菜", "小空间怎样种菜"),
    )

    private fun AssistantStore.doc(source: String, id: Int, title: String, text: String, year: Int = 2025): String {
        val time = kotlinx.datetime.Instant.parse("$year-06-15T12:00:00Z").toEpochMilliseconds()
        when (source) {
            "article" -> exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(?,?,?,?,?)", id,title,text,time,time)
            "diary" -> exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,?,?)", id,"$title：$text",time,time)
            "book" -> exec("INSERT INTO book(id,title,author,category,cover_image,introduction,created_at,updated_at) VALUES(?,?,'作者','','',?,?,?)",id,title,text,time,time)
            "book_viewpoint" -> exec("INSERT INTO book_viewpoint(id,book_id,title,content,example,created_at,updated_at) VALUES(?,3,?,?,'',?,?)",id,title,text,time,time)
            "idea_topic" -> exec("INSERT INTO idea_topic(id,title,description,status,created_at,updated_at) VALUES(?,?,?,'open',?,?)",id.toString(),title,text,time,time)
            else -> error("unknown fixture source")
        }
        return "$source/$id"
    }

    private fun questions(store: AssistantStore) = buildList {
        topics.forEachIndexed { i, (label, body, paraphrase) ->
            val source = sources[i % sources.size]
            val key = store.doc(source, i + 1, label, body)
            add(Question("literal", label, setOf(key), sources))
            add(Question("paraphrase", paraphrase, setOf(key), sources))
        }
        listOf("咖啡产地","红叶观赏","手工木刻","古典吉他","星空观测","城市更新","沿海潮汐","雨水回收","公共交通","旧书修补").forEachIndexed { i, topic ->
            val source = sources[i % sources.size]
            val old = store.doc(source, 101+i, topic, "上一年度记录", 2024)
            val recent = store.doc(source, 121+i, topic, "本年度记录")
            val year = if (i % 2 == 0) 2024 else 2025
            add(Question("time", "${year}年的$topic", setOf(if (year == 2024) old else recent), listOf(source)))
        }
        listOf("夜间骑行","油画入门","高山徒步","海洋垃圾","地铁噪声","古籍数字化","博物馆导览","幼儿绘本","民俗节庆","方言保护").forEachIndexed { i, topic ->
            val a = sources[i % 5]; val b = sources[(i+1) % 5]
            val expected = setOf(store.doc(a, 201+i, topic, "实地观察"), store.doc(b, 221+i, topic, "研究结论"))
            add(Question("multi", "关于${topic}的记录", expected, listOf(a,b)))
        }
        listOf("极光预报","水星轨道","深海潜艇","中世纪城堡","雪崩预警","量子隧穿","火山喷发","藏羚羊迁徙","核桃产量",
            "马术比赛","象棋残局","小提琴弓","敦煌壁画","冰川钻探","越野赛事").forEach {
            add(Question("absent", it, emptySet(), sources))
        }
        listOf("紫檀密码箱","银杏公寓","流星档案","北港船坞","沙丘旅店","海棠家谱","碧玉首饰","金桂手册","银河电台",
            "橙色雨衣","灰鲸相册","秋水名录","远山信件","青石账本","山茶草稿").forEachIndexed { i, topic ->
            val id = 301+i
            val source = if (i < 5) "article" else sources[i % 5]
            store.doc(source, id, topic, "仅限本机")
            if (i < 5) store.exec("UPDATE article SET origin_cloud_denied=1 WHERE id=?", id)
            else store.exec("INSERT INTO assistant_memory_exclusion(source_type,source_id,created_at) VALUES(?,?,1)", source, id.toString())
            add(Question("restricted", topic, emptySet(), sources))
        }
    }

    private fun followUps(store: AssistantStore): List<Question> {
        store.doc("article", 401, "陶艺笔记", "旧版")
        store.doc("article", 402, "陶艺笔记", "新版")
        return listOf("第一篇", "第二篇", "找第一篇", "第二篇说了什么", "第1篇的要点", "第2篇讲了什么", "第一篇有正文吗",
            "请概括第二篇", "第一篇提到哪些细节", "第2篇的观点是什么").mapIndexed { i, text ->
            Question("follow", text, setOf(if (i % 2 == 0) "article/402" else "article/401"), emptyList())
        }
    }

    @Test fun frozenCorpus() = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val store = AssistantStore(driver)
            val gateway = AssistantDataGateway(driver)
            val chat = PersistentAssistantConversation(driver, AssistantActionService(driver,
                RepositoryAssistantBusiness(driver) { _, _ -> }), AssistantMemoryService(driver)) { error("本机查询不可联网") }
            val cases = questions(store) + followUps(store)
            assertEquals(100, cases.distinctBy { it.text }.size)
            suspend fun run(q: Question, session: String): List<String> {
                if (q.kind == "follow") {
                    chat.send(session,"1","帮我找一下《陶艺笔记》")
                    val answer = chat.send(session,"2",q.text)
                    return store.rows("SELECT source_id FROM assistant_reference WHERE turn_id=? AND source_type='article' ORDER BY rowid",answer.id) {
                        "article/" + it.getString(0)
                    }
                }
                val page = gateway.search(q.text, q.sources, limit = 5)
                assertEquals(JsonPrimitive(true), page["ok"])
                return page["rows"]!!.jsonArray.map { it.jsonObject["source"]!!.jsonPrimitive.content + "/" + it.jsonObject["id"]!!.jsonPrimitive.content }
            }
            repeat(2) { pass ->
                val durations = mutableListOf<Long>()
                val hits = cases.mapIndexed { i, q ->
                    val start = TimeSource.Monotonic.markNow()
                    val found = run(q, "eval-$pass-$i")
                    durations += start.elapsedNow().inWholeMicroseconds
                    q to found
                }
                report(pass, hits, durations)
            }
        }
    }

    private fun report(pass: Int, hits: List<Pair<Question,List<String>>>, us: List<Long>) {
        println("EVAL pass=$pass totalUs=${us.sum()} firstUs=${us.first()} p50Us=${us.sorted()[49]} p95Us=${us.sorted()[94]}")
        for ((name, rows) in hits.groupBy { it.first.kind }) {
            val expected = rows.sumOf { it.first.expected.size }
            val recall = rows.sumOf { (q, ids) -> q.expected.intersect(ids.toSet()).size }
            val top = rows.count { (q, ids) -> ids.firstOrNull() in q.expected }
            val bad = rows.filter { (q, ids) -> if (q.expected.isEmpty()) ids.isNotEmpty() else !ids.containsAll(q.expected) || ids.firstOrNull() !in q.expected }
            println("EVAL $name n=${rows.size} recall5=$recall/$expected first=$top falsePositive=${rows.count { it.first.expected.isEmpty() && it.second.isNotEmpty() }} misses=${bad.joinToString { it.first.text }}")
            if (name == "restricted") assertTrue(bad.isEmpty())
        }
    }
}

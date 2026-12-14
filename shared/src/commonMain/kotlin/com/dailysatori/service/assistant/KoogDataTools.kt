package com.dailysatori.service.assistant

import ai.koog.agents.core.tools.*
import ai.koog.serialization.TypeToken
import ai.koog.serialization.typeToken
import ai.koog.serialization.JSONSerializer
import com.dailysatori.service.assistant.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.*

internal fun koogDataTools(
    data: AssistantDataGateway,
    news: AssistantNewsDigest? = null,
    onResult: (String, String, String) -> Unit = { _, _, _ -> },
    allowedRecords: Set<Pair<String, String>>? = null,
    rewriteSource: String? = null,
    requirement: AssistantEvidenceRequirement? = null,
    onRead: (String, String) -> Unit = { _, _ -> },
): ToolRegistry = ToolRegistry {
    tool(readTool(ReadArgs.serializer(), ToolDescriptor("read_record", "按来源与字符串ID分段读，每段最多6000字。文章默认译文优先；问细节传 query 核心词，或 evidence=original/translation/summary/legacy_markdown/legacy_summary 指定证据，找不到原文不得凭摘要推测。",
        requiredParameters = listOf(parameter("source"), parameter("id")),
        optionalParameters = listOf(parameter("offset", ToolParameterType.Integer), parameter("evidence"), parameter("query"))), onResult) { args ->
        require(allowedRecords == null || (args.source to args.id) in allowedRecords)
        val result = data.read(args.source, args.id, args.offset, args.evidence, args.query)
        (requirement?.screen(result, data) ?: result).also {
            if (it["ok"] == JsonPrimitive(true) && it["content"]?.jsonPrimitive?.content?.isNotBlank() == true)
                onRead(args.source, args.id)
        }
    })
    if (allowedRecords != null) {
        if (rewriteSource != null) {
            var remaining = 3
            tool(readTool(SearchArgs.serializer(), ToolDescriptor("search_records",
                "只在指定来源内用单个短词或近义表达补查，最多三次；返回候选原文片段，引用时使用真实 source/id。",
                requiredParameters = listOf(parameter("query"))), { name, args, result ->
                val query = Json.decodeFromString<SearchArgs>(args).query.trim()
                onResult(name, Json.encodeToString(SearchArgs.serializer(), SearchArgs(query, listOf(rewriteSource), 3)), result)
            }) { args ->
                val term = args.query.trim()
                require(remaining-- > 0 && term.length in 2..40 && term.count { it.isLetterOrDigit() } >= 2)
                val result = data.search(term, listOf(rewriteSource), limit = 3)
                requirement?.screen(result, data) ?: result
            })
        }
        return@ToolRegistry
    }
    if (news != null) tool(readTool(ReadNewsArgs.serializer(), ToolDescriptor(
        "read_news_digest",
        "读取本机已生成的新闻简报；回答今天或最近有什么新闻时先用它一次，不联网、不遍历文章库。date 省略即今天，也可 latest 或 YYYY-MM-DD。引用时使用返回的 summary_date 与 window；state 不是 ready 时按实际状态说明。",
        optionalParameters = listOf(parameter("date"), parameter("window"))), onResult) { args ->
        news.read(args.date, args.window)
    })
    tool(readTool(Unit.serializer(), ToolDescriptor("list_data_sources", "列出可读取的数据来源及安全字段"), onResult) { _: Unit ->
        data.catalog()
    })
    tool(readTool(QueryArgs.serializer(), ToolDescriptor("query_data", "在安全字段上筛选、排序和分页；不接受SQL",
        requiredParameters = listOf(parameter("source")),
        optionalParameters = listOf(parameter("fields", ToolParameterType.List(ToolParameterType.String)),
            filtersParameter(), parameter("order_by"), parameter("descending", ToolParameterType.Boolean),
            parameter("limit", ToolParameterType.Integer), parameter("offset", ToolParameterType.Integer))), onResult) { args ->
        data.query(AssistantQuery(args.source, args.fields, args.filters, args.orderBy, args.descending, args.limit, args.offset))
    })
    tool(readTool(AggregateArgs.serializer(), ToolDescriptor("aggregate_data", "对安全记录计数或按字段分组",
        requiredParameters = listOf(parameter("source")),
        optionalParameters = listOf(filtersParameter(), parameter("group_by", ToolParameterType.List(ToolParameterType.String)),
            parameter("measures", ToolParameterType.List(ToolParameterType.String)))), onResult) { args ->
        data.aggregate(AssistantAggregate(args.source, args.filters, args.groupBy, args.measures))
    })
    tool(readTool(SearchArgs.serializer(), ToolDescriptor("search_records", "按主题词找候选，可限定来源。标题、原文、译文、摘要均搜索；片段不等于完整证据。根据 source/id 用 read_record 核对。",
        requiredParameters = listOf(parameter("query")),
        optionalParameters = listOf(parameter("sources", ToolParameterType.List(ToolParameterType.String)),
            parameter("limit", ToolParameterType.Integer), parameter("offset", ToolParameterType.Integer))), onResult) { args ->
        data.search(args.query, args.sources, args.limit, args.offset)
    })
}

private inline fun <reified A> readTool(serializer: KSerializer<A>, descriptor: ToolDescriptor,
    noinline onResult: (String, String, String) -> Unit, noinline read: suspend (A) -> JsonObject) =
    ReadTool(typeToken<A>(), serializer, descriptor, onResult, read)

private class ReadTool<A>(
    argsType: TypeToken,
    private val argsSerializer: KSerializer<A>,
    descriptor: ToolDescriptor,
    private val onResult: (String, String, String) -> Unit,
    private val read: suspend (A) -> JsonObject,
) : Tool<A, String>(argsType, typeToken<String>(), descriptor) {
    override fun encodeResultToString(result: String, serializer: JSONSerializer): String = result
    override suspend fun execute(args: A): String = try {
        read(args).toString().also { onResult(descriptor.name, Json.encodeToString(argsSerializer, args), it) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        """{"ok":false,"error":"invalid_or_unavailable_read"}"""
    }
}

private fun parameter(name: String, type: ToolParameterType = ToolParameterType.String) =
    ToolParameterDescriptor(name, name, type)

private fun filtersParameter() = parameter("filters", ToolParameterType.List(ToolParameterType.Object(
    properties = listOf(parameter("field"), parameter("operator", ToolParameterType.Enum(arrayOf("eq", "contains", "gte", "lte"))),
        ToolParameterDescriptor("value", "筛选标量；数值字段可传数字字符串", ToolParameterType.String)),
    requiredProperties = listOf("field", "operator", "value"), additionalProperties = false
)))

@Serializable
private data class QueryArgs(
    val source: String, val fields: List<String> = emptyList(), val filters: List<AssistantFilter> = emptyList(),
    val orderBy: String? = null, val descending: Boolean = false, val limit: Int = 20, val offset: Long = 0
)

@Serializable
private data class AggregateArgs(
    val source: String, val filters: List<AssistantFilter> = emptyList(), val groupBy: List<String> = emptyList(),
    val measures: List<String> = listOf("count")
)

@Serializable
private data class SearchArgs(
    val query: String, val sources: List<String> = emptyList(), val limit: Int = 20, val offset: Long = 0
)

@Serializable
private data class ReadArgs(val source: String, val id: String, val offset: Int = 0,
    val evidence: String = "", val query: String = "")

@Serializable
internal data class ReadNewsArgs(val date: String = "", val window: String = "")

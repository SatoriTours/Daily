# 远程新闻接口标准

本文档定义 Daily Satori 远程新闻源需要支持的接口格式。新增远程新闻服务时，应优先兼容本文档中的 `top_articles_today` 列表接口。

## RSS 订阅地址（App 当前使用方式）

远程新闻设置只填写一个「完整 URL」，App 直接请求该地址并按 RSS/Atom 解析：

- URL 原样保存与请求，路径和查询参数全部保留；Token 等鉴权参数直接写在 URL 里，例如
  `https://feed.example.com/rss?token=<TOKEN>&category=tech`，不再单独填写 Token。
- 旧版本保存过的独立 Token 仅作为内部兼容继续沿用，不再出现在设置表单中。
- 设置列表展示地址时会隐藏 Token 类查询参数的值。

当前解析器已支持且被测试覆盖的格式：

| 格式 | 根元素/条目 | 主要字段 |
|------|-------------|----------|
| RSS 0.91 / 0.92 / 2.0 | `rss/channel/item` | title、link、guid、description、content:encoded、pubDate |
| RSS 1.0 (RDF) | `rdf:RDF/item` | title、link、rdf:about、description、dc:date |
| Atom 1.0 | `feed/entry` | title、link(rel=alternate/self)、id、summary、content、published/updated |

JSON Feed 等 JSON 格式不是 XML 订阅，当前不支持。

### 分页文档、首次历史与读取上限

RFC 5005 分页（next／previous／first／last）与归档（prev-archive／next-archive）文档按声明的链接顺序读取，不猜测分页参数。首次导入历史、增量缺口与手动补全各有独立预算，每次运行有界且可续：读取预算用尽时保留已保存的文档、已读页数与游标，下一轮从同一位置继续。

读取上限有两层含义，App 分开处理：

- 本轮页数、请求数或时间不足：同一文档在下一轮仍可读取，属于可恢复的暂停，不标记失败、不推进同步边界。
- 单个文档超过单页上限（默认 4 MB）：后续任何轮次都无法读取，历史补全标记为「单页超出上限」并停止，不再自动重试同一地址。安全上限不会被放宽来绕过这种情况。

历史补全的字节上限按文档独立计算：每一页都拿完整的单页上限去读取，前一页已经读过的字节不会挤占下一页，也不累计整轮字节数；一轮的边界只由页数、请求数和时间决定。

未验证：Atom 0.3（`modified`/`issued`/带 mode 的 `content`）、各类私有扩展命名空间字段。这些情况下条目可能能读出，但时间或正文可能缺失，不承诺完整支持。

## 核心约定

远程新闻服务只需要提供一个列表接口：

```http
GET /api/v1/external/top_articles_today?page=1&per_page=50&limit=50
Authorization: Bearer <TOKEN>
X-Api-Token: <TOKEN>
```

APP 从该接口获取新闻列表。每篇新闻应直接包含详情页需要的完整内容，点开新闻详情时直接显示列表接口返回的文章内容，不依赖单独的文章详情接口。

## 请求示例

```http
GET https://your-domain.com/api/v1/external/top_articles_today?page=1&per_page=50&limit=50
Authorization: Bearer YOUR_TOKEN
X-Api-Token: YOUR_TOKEN
```

## Query 参数

| 参数 | 类型 | 必需 | 说明 |
|------|------|------|------|
| `page` | number | 否 | 页码，默认 `1` |
| `per_page` | number | 否 | 每页数量，默认 `50` |
| `limit` | number | 否 | 返回数量上限，建议与 `per_page` 一致 |

## 鉴权

服务端建议同时兼容以下两种 Token 传递方式：

```http
Authorization: Bearer YOUR_TOKEN
X-Api-Token: YOUR_TOKEN
```

## 推荐响应格式

```json
{
  "articles": [
    {
      "id": 123,
      "title": "OpenAI 发布新的编程模型",
      "url": "https://example.com/original-article",
      "summary": "这是一段中文摘要，概括文章核心内容。",
      "viewpoints": [
        "观点一：模型提升了代码生成稳定性",
        "观点二：支持更长上下文",
        "观点三：面向开发者和企业场景优化"
      ],
      "content": "# OpenAI 发布新的编程模型\n\n这里是完整文章正文，建议使用 Markdown。\n\n## 背景\n\n正文内容……",
      "cover_url": "https://example.com/cover.jpg",
      "domain": "example.com",
      "feed_id": 12,
      "feed_name": "Example Feed",
      "source_type": "rss",
      "importance_score": 0.87,
      "status": "completed",
      "published_at": "2026-05-30T07:30:00Z",
      "created_at": "2026-05-30T08:00:00Z",
      "processed_at": "2026-05-30T08:10:00Z"
    }
  ],
  "pagination": {
    "page": 1,
    "per_page": 50,
    "total": 120,
    "total_pages": 3,
    "next": 2
  }
}
```

## 最小必需字段

每篇文章至少需要返回：

```json
{
  "id": 123,
  "title": "文章标题",
  "url": "https://example.com/original-article",
  "summary": "文章摘要",
  "content": "完整正文 Markdown"
}
```

## 推荐完整字段

```json
{
  "id": 123,
  "title": "文章标题",
  "url": "https://example.com/original-article",
  "summary": "文章摘要",
  "viewpoints": ["关键观点 1", "关键观点 2"],
  "content": "完整正文 Markdown",
  "cover_url": "https://example.com/cover.jpg",
  "domain": "example.com",
  "feed_id": 12,
  "feed_name": "信息源名称",
  "source_type": "rss",
  "importance_score": 0.87,
  "status": "completed",
  "published_at": "2026-05-30T07:30:00Z",
  "created_at": "2026-05-30T08:00:00Z",
  "processed_at": "2026-05-30T08:10:00Z"
}
```

## 字段说明

| 字段 | 类型 | 必需 | 说明 |
|------|------|------|------|
| `id` | number | 是 | 文章唯一 ID，必须稳定 |
| `title` | string | 是 | 文章标题 |
| `url` | string | 是 | 原始文章 URL；用于打开浏览器、收藏去重、英文文章本地 AI 重处理 |
| `summary` | string | 是 | 摘要页显示内容，建议中文 |
| `content` | string | 是 | 详情页正文内容，建议 Markdown |
| `viewpoints` | string[] | 否 | 关键观点列表，推荐中文 |
| `cover_url` | string | 否 | 封面图 URL |
| `domain` | string | 否 | 来源域名 |
| `feed_id` | number | 否 | 信息源 ID |
| `feed_name` | string | 否 | 信息源名称 |
| `source_type` | string | 否 | 来源类型，例如 `rss`、`manual` |
| `importance_score` | number | 否 | 重要性分数 |
| `status` | string | 否 | 文章状态，建议 `completed` |
| `published_at` | string | 否 | 原文发布时间，ISO-8601 格式；优先用于文章显示和本地保存发布时间 |
| `created_at` | string | 否 | 创建时间，ISO-8601 格式 |
| `processed_at` | string | 否 | 处理完成时间，ISO-8601 格式 |

## 服务端逻辑要求

远程新闻服务不只是返回 JSON 字段，还需要保证列表中的每篇文章已经具备可阅读的详情内容。APP 不再依赖单独的详情接口，因此服务端应在返回列表前完成抓取、清洗、摘要和正文准备。

### 文章收集范围

`top_articles_today` 应返回“当前自然日或服务端定义的今日窗口”内的新闻。建议服务端使用固定时区，例如 `Asia/Shanghai`，并在内部保持一致。

如果服务端有多个来源，应合并 RSS、网页、手动添加等来源后统一排序返回。不同来源的文章需要使用同一套字段格式。

### 文章入选条件

列表中建议只返回可展示的文章：

1. 必须有稳定 `id`。
2. 必须有 `title` 或可生成的标题。
3. 必须有 `url`，除非文章来自内部手动录入且没有外部链接。
4. 必须有 `summary` 或 `viewpoints`。
5. 必须有 `content`，且 `content` 应是可阅读正文而不是空字符串、抓取日志、错误堆栈或 HTML 噪音。

如果文章仍在抓取或 AI 处理中，建议暂不返回，或返回 `status: "processing"` 但仍提供当前可用的 `summary` 和 `content`。不建议返回只有标题、没有正文的文章。

### 正文处理要求

服务端应在 `content` 中返回完整正文，推荐 Markdown。正文处理建议满足以下要求：

1. 去除导航、广告、版权栏、推荐阅读、脚本、样式等非正文噪音。
2. 保留正文的标题层级、段落、列表、代码块、表格、引用、链接和图片。
3. 图片使用公开可访问的 URL，不要使用本地文件路径或需要登录的临时地址。
4. 不要只返回摘要；详情页会直接显示 `content`。
5. 如果原文是英文，可以返回英文正文；APP 收藏到本地时会触发本地 AI 中文重处理。

### 摘要和观点要求

`summary` 用于详情页摘要 Tab 和列表卡片简介，建议是中文自然语言摘要。`viewpoints` 用于展示关键观点，建议返回 2 到 5 条。

摘要和观点应遵守以下要求：

1. 只基于正文内容，不编造事实。
2. 不输出服务端处理说明，例如“以下是摘要”。
3. 不包含调试信息、Prompt、模型返回原始 JSON 或异常信息。
4. 中文新闻源优先返回中文摘要；英文源如果服务端已具备翻译能力，也建议返回中文摘要。

### 去重要求

服务端应尽量避免同一篇文章重复出现在列表中。推荐按以下优先级去重：

1. 规范化后的原文 `url`。
2. 来源内部文章 ID。
3. 标题加来源域名。

如果同一篇文章出现在多个 feed 中，建议只返回一条，`feed_name` 可以使用最主要的来源名称。

### 排序要求

列表应优先返回最重要或最新的文章。推荐排序规则：

1. `importance_score` 高的优先。
2. `published_at`、`processed_at` 或 `created_at` 新的优先。
3. 同分时使用稳定的 `id` 倒序。

排序必须稳定。同样的请求参数在短时间内不应频繁改变顺序，否则 APP 刷新和分页体验会不稳定。

### 分页要求

`page` 从 `1` 开始。服务端应根据 `page` 和 `per_page` 返回对应页的数据，并设置 `pagination.next`。

分页建议：

1. 有下一页时，`next` 返回下一页页码。
2. 没有下一页时，`next` 返回 `null`。
3. 不支持分页时，也应返回第一页数据，并设置 `next: null`。
4. `total` 和 `total_pages` 可以为估算值，但不应与 `next` 明显矛盾。

### 缓存和性能要求

因为列表接口需要返回完整正文，服务端应避免每次请求都实时抓取和 AI 处理所有文章。推荐服务端提前异步抓取和处理，然后接口只读取已处理结果。

建议：

1. 对 feed 抓取和正文解析做后台任务。
2. 对摘要、观点和 Markdown 正文做持久化缓存。
3. 接口响应时间建议控制在 3 秒以内。
4. 如果后台任务失败，应返回上一份可用结果，而不是让接口整体 500。

### 失败隔离要求

单篇文章处理失败不应导致整个列表接口失败。服务端应跳过失败文章，或返回其他可用文章。

只有以下情况才建议返回非 `200`：

1. Token 缺失或无效。
2. 请求参数非法。
3. 服务整体不可用，例如数据库连接失败。
4. 触发限流或权限限制。

### 安全要求

服务端返回内容前应做基本清洗：

1. 不返回 API Token、Cookie、内部路径、堆栈、环境变量等敏感信息。
2. 不返回未转义的脚本内容。
3. 图片和链接 URL 应使用 `http` 或 `https`。
4. 不要返回 `file://`、`javascript:` 等危险链接。

### 稳定性要求

`id` 和 `url` 必须尽量稳定。APP 会用它们做列表 key、详情打开、收藏去重和本地文章关联。

不推荐：

1. 每次请求都重新生成随机 `id`。
2. `url` 带一次性 token 或短期签名参数。
3. 同一篇文章今天返回一个 `id`，明天返回另一个 `id`。

## 分页字段说明

```json
{
  "pagination": {
    "page": 1,
    "per_page": 50,
    "total": 120,
    "total_pages": 3,
    "next": 2
  }
}
```

| 字段 | 类型 | 必需 | 说明 |
|------|------|------|------|
| `page` | number | 否 | 当前页码 |
| `per_page` | number | 否 | 每页数量 |
| `total` | number | 否 | 总文章数 |
| `total_pages` | number | 否 | 总页数 |
| `next` | number/null | 否 | 下一页页码；没有下一页时返回 `null` |

## 兼容格式

如果服务端暂时不方便返回 `{ articles, pagination }` 对象，也可以直接返回数组：

```json
[
  {
    "id": 123,
    "title": "文章标题",
    "url": "https://example.com/original-article",
    "summary": "文章摘要",
    "content": "完整正文 Markdown"
  }
]
```

但推荐使用标准对象格式：

```json
{
  "articles": [],
  "pagination": {}
}
```

## 空列表格式

当天没有新闻时，应返回 `200 OK` 和空数组，不要用 `404` 表示今天没有新闻。

```json
{
  "articles": [],
  "pagination": {
    "page": 1,
    "per_page": 50,
    "total": 0,
    "total_pages": 0,
    "next": null
  }
}
```

## 错误响应格式

推荐错误格式：

```json
{
  "error": {
    "code": "unauthorized",
    "message": "Invalid token"
  }
}
```

也兼容简单格式：

```json
{
  "error": "bad_request",
  "message": "page must be greater than 0"
}
```

APP 会优先读取 `error.message`，其次读取顶层 `message`，最后读取字符串形式的 `error`。

## HTTP 状态码约定

| 状态码 | 含义 | 建议响应 |
|--------|------|----------|
| `200` | 请求成功 | 返回文章列表，空列表也用 `200` |
| `400` | 参数错误 | 返回错误 JSON，例如 `page` 或 `per_page` 非法 |
| `401` | Token 缺失或无效 | 返回 `unauthorized` 错误 JSON |
| `403` | Token 有效但无权限 | 返回 `forbidden` 错误 JSON |
| `429` | 请求过于频繁 | 返回 `rate_limited` 错误 JSON，可带 `Retry-After` 响应头 |
| `500` | 服务端异常 | 返回 `internal_error` 错误 JSON |
| `503` | 服务暂时不可用 | 返回 `service_unavailable` 错误 JSON |

APP 当前主要按 HTTP 状态码区分客户端错误、服务端错误和网络错误；如果响应体中包含上述错误 JSON，会优先展示其中的 `message`。

## 字段兼容别名

列表容器兼容以下形式：

| 标准字段 | 兼容字段 |
|----------|----------|
| `articles` | `data`、`data.articles`、`top_articles`、`items`、`results`、直接数组 |

文章字段兼容以下别名：

| 标准字段 | 兼容字段 |
|----------|----------|
| `id` | `article_id` |
| `title` | `headline` |
| `url` | `link` |
| `summary` | `description` |
| `source_type` | `sourceType` |
| `feed_id` | `feedId` |
| `feed_name` | `feedName` |
| `importance_score` | `importanceScore` |
| `cover_url` | `coverUrl` |
| `published_at` | `publishedAt` |
| `created_at` | `createdAt` |
| `processed_at` | `processedAt` |

`viewpoints` 推荐返回字符串数组，也兼容换行分隔的字符串和 `null`。

## 字段缺失时的 APP 行为

| 字段 | 缺失或为空时的行为 |
|------|--------------------|
| `id` | 该文章会被忽略，无法进入列表 |
| `title` | 卡片和详情标题可能为空，不推荐 |
| `url` | 仍可显示，但无法在浏览器打开；收藏去重和英文文章本地 AI 重处理会受影响 |
| `summary` | 摘要页会主要依赖 `viewpoints`；两者都空时摘要内容不足 |
| `content` | 详情原文页会显示“暂无原文内容”，不推荐 |
| `viewpoints` | 不显示关键观点，仅显示摘要 |
| `cover_url` | 不显示封面图 |
| `published_at` / `created_at` / `processed_at` | 时间信息可能缺失，保存到本地时发布时间可能丢失 |

## 内容、时间与图片规范

`content` 推荐返回 Markdown，不推荐返回 HTML。正文图片使用标准 Markdown 图片语法：

```markdown
![图片描述](https://example.com/image.jpg)
```

链接使用标准 Markdown 链接语法：

```markdown
[链接文本](https://example.com)
```

不要返回 base64 图片，也不要返回需要登录后才能访问的图片 URL。

时间字段推荐 ISO-8601 格式：

```text
2026-05-30T08:10:00Z
2026-05-30T08:10:00+08:00
```

不推荐返回以下格式：

```text
2026/05/30 08:10
May 30, 2026
```

因为 APP 可能无法解析这些时间格式。

时间语义：

1. `published_at` 表示原文实际发表时间，优先用于展示和保存到本地文章的 `pub_date`。
2. `created_at` 表示远程新闻服务收录或创建该文章记录的时间。
3. `processed_at` 表示远程新闻服务完成正文解析、摘要或 AI 处理的时间。
4. 如果三个字段同时存在，APP 按 `published_at`、`processed_at`、`created_at` 的优先级选择本地文章发布时间。

## 大小建议

由于详情页直接使用列表接口返回的 `content`，列表响应不宜过大：

1. 单篇 `content` 建议控制在 200KB 以内。
2. 单次响应建议控制在 5MB 以内。
3. 如果文章正文特别长，服务端可以保留主要正文，但不要只返回摘要。

## 注意事项

1. `content` 应包含完整文章正文，APP 新闻详情页会直接显示它。
2. `content` 建议使用 Markdown。
3. `summary` 和 `viewpoints` 建议返回中文。
4. 如果 `content` 是英文，APP 收藏到本地新闻时会触发本地 AI 重新生成中文内容。
5. `url` 必须尽量稳定，否则本地收藏去重会失效。
6. `id` 必须稳定，否则列表刷新和详情打开可能出现错乱。
7. `viewpoints` 推荐返回字符串数组，也兼容换行字符串。
8. 未列出的额外字段 APP 会忽略。

## 不再要求的接口

以后不建议依赖单独的文章详情接口：

```http
GET /api/v1/external/articles/{id}
```

新的 APP 逻辑应以 `top_articles_today` 返回的每篇文章完整内容为准。

## RSS / Atom 订阅

文章 AI 只使用可信的正文（RSS `content:encoded` 或内联 Atom `content`）；仅有
`description` 的条目另作预览。两个字段重复且尾部有截断或「阅读全文」信号的导语也只作预览，
不因重复本身否定完整短文。文档在下载字节上限内解析并保留原文，只有 AI 工作按预算使用带标记的前缀。
旧数据在无法证明正文出处时仍保留阅读；可手动刷新来源重新验证正文。首次导入及历史回填
默认不产生文章 AI 请求，须在远程新闻设置先统计、再主动启动处理。

**来源摘要只免重复生成**：条目自带来源明确的摘要时，本地不再生成摘要或观点。标题、来源摘要和
正文仍各自判断是否需要翻成简体中文；原文保留，简介或预览不当作全文。若排队后收到来源摘要，
在发请求前去掉已不需要的摘要生成工作。

RSS 同时提供正文和独立 `description` 时，普通 `description` 保存为来源简介，可单独翻译并显示
在列表里；它不是正式摘要，也不影响无摘要长文的生成规则。

摘要必须有明确语义来源，不靠“不重复正文且长度合适”推断。只接受三种来源：

1. 专用摘要元素/字段（Atom `summary` 元素或上游摘要字段）：长度 6–500 字符，不含省略号截断或
   「阅读全文」等导语信号，且不是正文本身或正文开头段落。
2. 正文内由订阅方明确标注的摘要段（`TL;DR`、`摘要`、`总结`、`Summary`，标记独占一行或以
   分隔符引出）：只取该段，正文完整保留，上限 1200 字符且超限时拒绝而不是截断；该段不能是正文
   开头，也不能覆盖正文的大部分。
3. 没有单独正文、只有明确标注摘要的条目：保存该标记段作为可读摘要，条目仍标为预览。

RSS 2.0 的 `description` 按惯例只是导语，**任何措辞都不作为摘要**；同样文字放进专用摘要元素才复用。
`TL;DR` 后紧跟的 `Size: …`、`字数：…` 是生成参数而非摘要内容，只在标记下方首行被忽略，摘要正文
中的同类文字照常保留。正文只提到产品的「AI 总结」等功能不构成标记；`media:content` 等附件不是
正文，整条只有附件时按缺失正文处理。

远程新闻订阅现在直接按 RSS / Atom 拉取，JSON `top_articles_today` 接口不再作为默认协议：

- 设置中的「完整 URL」必须填写订阅源地址本身，APP 原样请求（保留路径与查询参数，不追加 `/api/v1/external/...`，也不追加分页参数）。
- 支持 RSS 2.0、Atom 与 RSS 1.0（RDF）。标题取 `title`，链接取 `link`（Atom 取 `rel="alternate"` 的 `href`，相对链接按订阅地址解析），摘要/正文取 `description`、`summary`、`content`、`content:encoded`，时间取 `pubDate`、`published`、`updated`、`dc:date`。
- 普通公开订阅无需 Token；需要鉴权的私有订阅可在设置中填写 Token，APP 仅在该值非空时发送 `Authorization: Bearer <TOKEN>`。
- 文章身份优先使用 `guid`/`id`，缺失时使用文章链接；同一个 guid 在多次同步中映射到同一篇本地文章，旧协议已同步的文章不会因换源、同步失败或新 feed 缺少旧条目而删除。
- 返回内容不是有效 RSS/Atom（例如登录页 HTML）会按失败处理并给出提示，不会清空已同步内容。

### RFC 5005 分页与归档订阅

订阅文档头部声明 RFC 5005 关系时（Atom 使用 `atom:link`，RSS 2.0/1.0 使用绑定 `http://www.w3.org/2005/Atom` 命名空间的 `atom:link`），APP 按标准遍历，绝不猜测 `page`/`date` 等地址：

- 分页订阅：从入口文档出发沿 `next` 追更旧文档（`first`/`last` 表示序列首尾，`prev`/`previous` 指回更新的文档，不能当成更早的历史）；`fh:complete` 文档视为完整订阅，不继续遍历。
- 归档订阅：入口是订阅文档，历史沿 `prev-archive` 递归，`next-archive` 指向更新的归档，`current` 指回订阅文档，`fh:archive` 标记归档文档。分页链与归档链不混合遍历。
- 相对链接按文档地址与 `xml:base` 解析；只接受 http(s) 且与入口同源的分页/归档链接，跨站链接直接停止，Token 也只发送给入口同源地址。
- 首次同步只收入口文档的全部有效条目作为起点，不自动导入订阅前全部历史；之后每轮先入口追新，再在有限请求/字节/时间内向更早文档补抓，超限记录为待续，下一轮从记录位置继续（不盲目信任旧页码，衔接不上时记缺口）。
- 同一份已下载文档不会被列表 50 条上限截断；文章按 guid/链接去重，已读状态保留，原文实质变化会触发原有 AI 重新整理，旧结果不会覆盖新原文。
- 设置中的「测试链接」只读校验：检查可访问性、格式、是否发现 RFC 5005 分页或归档链接、有界验证后续页与是否存在正文，并提示"普通订阅模式：每次同步当前 URL"或"支持标准分页同步"；只验证少量页面，不保证全部历史或全文完整，测试不写库、不调用 AI、不启动同步。

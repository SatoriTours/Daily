package com.dailysatori.ui.feature.book

import com.dailysatori.R
import com.dailysatori.service.book.BookArtTheme
import com.dailysatori.service.book.storedBookArtTheme
import com.dailysatori.shared.db.Book_viewpoint

private val themeWords = mapOf(
    BookArtTheme.Lake to listOf("初心", "内心", "本心", "本质", "平静", "看见", "思考", "觉察", "真诚"),
    BookArtTheme.Sea to listOf("自由", "远方", "探索", "未知", "选择", "边界", "世界", "可能性", "航行"),
    BookArtTheme.Forest to listOf("成长", "学习", "改变", "进步", "认知", "知识", "积累", "理解", "好奇"),
    BookArtTheme.Sunrise to listOf("勇气", "勇敢", "希望", "开始", "行动", "突破", "挑战", "恐惧", "冒险"),
    BookArtTheme.Garden to listOf("关系", "朋友", "亲密", "爱", "陪伴", "彼此", "信任", "沟通", "温柔", "玫瑰"),
    BookArtTheme.Rain to listOf("接纳", "接受", "放下", "遗憾", "失去", "痛苦", "情绪", "悲伤", "宽容"),
    BookArtTheme.Field to listOf("坚持", "耐心", "努力", "时间", "长期", "习惯", "耕耘", "收获", "重复"),
    BookArtTheme.Snow to listOf("独处", "孤独", "孤单", "安静", "寂寞", "沉默", "自省", "清醒", "克制"),
)

internal enum class ReadingArt(
    val theme: BookArtTheme,
    val drawable: Int,
    val imagery: List<String>,
    val focus: Float = 0.75f,
    val needsMist: Boolean = false,
) {
    Lake(BookArtTheme.Lake, R.drawable.reading_lake, listOf("湖面", "湖水", "湖心", "湖边")),
    Sea(BookArtTheme.Sea, R.drawable.reading_sea, listOf("海浪", "大海", "浪花")),
    Forest(BookArtTheme.Forest, R.drawable.reading_forest, listOf("树林", "森林", "林间")),
    Sunrise(BookArtTheme.Sunrise, R.drawable.reading_sunrise, listOf("日出", "朝阳", "破晓")),
    Garden(BookArtTheme.Garden, R.drawable.reading_garden, listOf("花园", "玫瑰", "花开")),
    Rain(BookArtTheme.Rain, R.drawable.reading_rain, listOf("雨天", "小镇", "老街")),
    Field(BookArtTheme.Field, R.drawable.reading_field, listOf("麦田", "麦穗", "田野")),
    Snow(BookArtTheme.Snow, R.drawable.reading_snow, listOf("雪山", "雪地", "白雪")),

    Boat(BookArtTheme.Lake, R.drawable.reading_p009, listOf("烟岚", "远山", "扁舟", "小舟", "静水", "从容"), focus = .86f),
    Plum(BookArtTheme.Snow, R.drawable.reading_p010, listOf("雪景", "红梅", "梅花", "白墙", "花窗", "清寂"), needsMist = true),
    Bookshop(BookArtTheme.Rain, R.drawable.reading_p011, listOf("暮色", "书店", "暖灯", "石板路", "安顿")),
    Train(BookArtTheme.Sunrise, R.drawable.reading_p012, listOf("列车", "晨光", "出发", "海岸线")),
    Notebook(BookArtTheme.Forest, R.drawable.reading_p013, listOf("窗台", "绿植", "笔记", "书桌"), needsMist = true),
    Oak(BookArtTheme.Garden, R.drawable.reading_p014, listOf("橡树", "小狗", "草地", "温暖"), focus = .64f, needsMist = true),
    Terraces(BookArtTheme.Field, R.drawable.reading_p015, listOf("梯田", "丰收", "层叠", "耕耘")),
    Lighthouse(BookArtTheme.Sea, R.drawable.reading_p016, listOf("海崖", "灯塔", "海鸟", "远海"), focus = .51f),
    Cat(BookArtTheme.Garden, R.drawable.reading_p017, listOf("橘猫", "木廊", "香草", "雨后")),
    Harbour(BookArtTheme.Sea, R.drawable.reading_p018, listOf("港湾", "栈道", "白帆", "晨海")),
    Bamboo(BookArtTheme.Forest, R.drawable.reading_p019, listOf("竹林", "石阶", "山雾", "幽谷"), needsMist = true),
    Crane(BookArtTheme.Lake, R.drawable.reading_p020, listOf("白鹤", "孤鹤", "秋芦", "浅滩", "水墨"), focus = .68f),
    Bicycle(BookArtTheme.Field, R.drawable.reading_p021, listOf("向日葵", "骑行", "自行车", "乡间小路", "黄昏"), focus = .63f),
    Postbox(BookArtTheme.Snow, R.drawable.reading_p022, listOf("邮筒", "路灯", "冬雪")),
    Tea(BookArtTheme.Rain, R.drawable.reading_p023, listOf("雨窗", "热茶", "陶杯", "尤加利"), needsMist = true),
    Balcony(BookArtTheme.Sunrise, R.drawable.reading_p024, listOf("阳台", "白鸽", "晾衣", "微风", "清晨")),
    Reeds(BookArtTheme.Lake, R.drawable.reading_p025, listOf("渔舟", "芦苇", "水泽", "渔船")),
    Balloons(BookArtTheme.Sunrise, R.drawable.reading_p026, listOf("热气球", "山坡", "晨雾", "雏菊"), focus = .51f),
    Umbrella(BookArtTheme.Rain, R.drawable.reading_p027, listOf("石拱桥", "撑伞", "雨巷", "雨伞", "运河", "石桥"), focus = .54f),
    Gulls(BookArtTheme.Sea, R.drawable.reading_p028, listOf("海礁", "海鸥", "烟波", "双鸥"), focus = .50f),
    Courtyard(BookArtTheme.Garden, R.drawable.reading_p029, listOf("庭院", "石桌", "茶壶", "落花")),
    Bench(BookArtTheme.Lake, R.drawable.reading_p030, listOf("湖畔", "长椅", "野鸭", "静湖")),
    Stream(BookArtTheme.Forest, R.drawable.reading_p031, listOf("木桥", "小溪", "蕨叶", "苔藓")),
    Knitting(BookArtTheme.Snow, R.drawable.reading_p032, listOf("松果", "毛线", "编织", "冬日")),
    Haystacks(BookArtTheme.Field, R.drawable.reading_p033, listOf("麦垛", "秋日", "田间小路", "归鸟")),
    Ginkgo(BookArtTheme.Field, R.drawable.reading_p034, listOf("银杏", "月洞门", "落叶", "时光"), focus = .81f),
    Fox(BookArtTheme.Snow, R.drawable.reading_p035, listOf("雪林", "狐狸", "溪流", "脚印")),
    FlyingFish(BookArtTheme.Sunrise, R.drawable.reading_p036, listOf("飞鱼", "初日", "朝霞"), focus = .84f),
    Koi(BookArtTheme.Lake, R.drawable.reading_p037, listOf("锦鲤", "碧潭", "浮萍", "涟漪"), focus = .80f),
    Tram(BookArtTheme.Rain, R.drawable.reading_p038, listOf("电车"), focus = .84f),
    Grapes(BookArtTheme.Garden, R.drawable.reading_p039, listOf("葡萄", "斑鸠", "藤架", "相依"), focus = .91f),
    Stag(BookArtTheme.Forest, R.drawable.reading_p040, listOf("杉林", "红鹿", "山林"), focus = .85f),
    Canoe(BookArtTheme.Sea, R.drawable.reading_p041, listOf("木舟", "蓝海", "潮汐"), focus = .83f),
    Windmill(BookArtTheme.Field, R.drawable.reading_p042, listOf("风车", "荞麦", "花田"), focus = .69f),
    CableCar(BookArtTheme.Sunrise, R.drawable.reading_p043, listOf("缆车", "山谷", "群峰"), focus = .84f),
    Blossom(BookArtTheme.Garden, R.drawable.reading_p044, listOf("白花", "绿叶", "花香"), focus = .70f),
    Cabin(BookArtTheme.Snow, R.drawable.reading_p045, listOf("雪屋", "冬夜")),
    Lotus(BookArtTheme.Lake, R.drawable.reading_p046, listOf("荷花", "荷叶", "水榭", "莲池"), focus = .70f),
    Crab(BookArtTheme.Sea, R.drawable.reading_p047, listOf("寄居蟹", "贝壳", "沙滩", "退潮"), focus = .86f),
    Chime(BookArtTheme.Rain, R.drawable.reading_p048, listOf("风铃", "屋檐", "雨滴", "绣球"), focus = .87f),
    Falls(BookArtTheme.Forest, R.drawable.reading_p049, listOf("蕨草", "瀑布", "山涧", "岩石"), focus = .84f),
    Swallows(BookArtTheme.Sunrise, R.drawable.reading_p050, listOf("飞燕", "古城", "屋脊", "黎明")),
    Pine(BookArtTheme.Lake, R.drawable.reading_p051, listOf("古松", "清泉", "流水"), focus = .68f),
    Buffalo(BookArtTheme.Field, R.drawable.reading_p052, listOf("水牛", "牧童", "田埂", "归家"), focus = .83f),
    Sparrows(BookArtTheme.Garden, R.drawable.reading_p053, listOf("花枝", "小雀", "双鸟"), focus = .86f),
    Net(BookArtTheme.Sea, R.drawable.reading_p054, listOf("渔网", "竹篓", "码头"), focus = .81f),
    Temple(BookArtTheme.Sunrise, R.drawable.reading_p055, listOf("旭日", "云海", "寺庙", "群山"), focus = .81f),
    Frog(BookArtTheme.Rain, R.drawable.reading_p056, listOf("荷塘", "雨水", "青蛙"), focus = .87f),
    Fawn(BookArtTheme.Forest, R.drawable.reading_p057, listOf("小鹿", "母子", "松林", "幼鹿"), focus = .81f),
    Fisher(BookArtTheme.Snow, R.drawable.reading_p058, listOf("寒江", "竹筏", "渔翁", "垂钓")),
    Orchid(BookArtTheme.Garden, R.drawable.reading_p059, listOf("竹帘", "兰花", "闲坐")),
    Shoots(BookArtTheme.Forest, R.drawable.reading_p060, listOf("竹笋", "新芽", "破土", "生长"), focus = .70f),
    Reef(BookArtTheme.Sea, R.drawable.reading_p061, listOf("礁石", "青松", "海岸")),
    Canal(BookArtTheme.Rain, R.drawable.reading_p062, listOf("江南", "乌篷船", "雨雾"), focus = .89f),
    Sorghum(BookArtTheme.Field, R.drawable.reading_p063, listOf("高粱", "大雁", "飞翔")),
    Hiker(BookArtTheme.Sunrise, R.drawable.reading_p064, listOf("登山", "远峰", "徒步"), focus = .88f),
    Lemon(BookArtTheme.Garden, R.drawable.reading_p065, listOf("柠檬", "藤椅", "果树", "并肩"), focus = .88f),
    Snowman(BookArtTheme.Snow, R.drawable.reading_p066, listOf("雪人", "围巾", "知更鸟")),
    Bay(BookArtTheme.Sea, R.drawable.reading_p067, listOf("海湾", "白屋", "海岛", "碧海")),
    Camp(BookArtTheme.Forest, R.drawable.reading_p068, listOf("帐篷", "露营", "暖光"), focus = .83f),
    Florist(BookArtTheme.Rain, R.drawable.reading_p069, listOf("花车", "倒影", "鲜花"), focus = .83f),
    Orchard(BookArtTheme.Field, R.drawable.reading_p070, listOf("果园", "苹果", "木梯"), focus = .81f),
    Swans(BookArtTheme.Lake, R.drawable.reading_p071, listOf("天鹅", "小天鹅", "家庭"), focus = .82f),
    Station(BookArtTheme.Sunrise, R.drawable.reading_p072, listOf("火车", "车站", "山村", "红瓦"), focus = .82f),
    Pumpkin(BookArtTheme.Field, R.drawable.reading_p073, listOf("南瓜", "木车", "秋收", "乡野")),
    Skating(BookArtTheme.Snow, R.drawable.reading_p074, listOf("滑冰", "牵手", "冰面"), focus = .79f),
    Mushrooms(BookArtTheme.Forest, R.drawable.reading_p075, listOf("蘑菇", "萤火虫", "微光"), focus = .86f),
    Kittens(BookArtTheme.Garden, R.drawable.reading_p076, listOf("猫咪", "木门", "相伴", "小猫"), focus = .91f),
    Cave(BookArtTheme.Sea, R.drawable.reading_p077, listOf("岩洞")),
    Bakery(BookArtTheme.Rain, R.drawable.reading_p078, listOf("面包", "橱窗", "雨夜")),
    Hedgehog(BookArtTheme.Forest, R.drawable.reading_p079, listOf("刺猬", "树根"), focus = .86f),
    Starfish(BookArtTheme.Sea, R.drawable.reading_p080, listOf("海星", "螺壳", "海滩", "水纹"), focus = .86f),
    Cotton(BookArtTheme.Snow, R.drawable.reading_p081, listOf("棉花", "结霜"), focus = .91f),
    Slippers(BookArtTheme.Garden, R.drawable.reading_p082, listOf("拖鞋", "水仙", "毛毯"), focus = .84f),
    Backpack(BookArtTheme.Sunrise, R.drawable.reading_p083, listOf("背包", "水壶", "山巅"), focus = .70f),
    Iris(BookArtTheme.Lake, R.drawable.reading_p084, listOf("鸢尾花", "蜻蜓", "浅水"), focus = .67f),
    Boots(BookArtTheme.Rain, R.drawable.reading_p085, listOf("雨靴", "纸船", "水洼"), focus = .82f),
    Squirrel(BookArtTheme.Forest, R.drawable.reading_p086, listOf("松鼠", "橡果", "树洞", "储藏"), focus = .81f),
    Kite(BookArtTheme.Sea, R.drawable.reading_p087, listOf("风筝", "沙丘", "海风", "滨草"), focus = .68f),
    Lavender(BookArtTheme.Field, R.drawable.reading_p088, listOf("薰衣草", "谷仓", "收成", "花束"), focus = .69f),
    Raft(BookArtTheme.Lake, R.drawable.reading_p089, listOf("木筏", "木桨", "漂流")),
    Pie(BookArtTheme.Garden, R.drawable.reading_p090, listOf("蓝莓派", "银勺", "野餐", "分享")),
    Sled(BookArtTheme.Snow, R.drawable.reading_p091, listOf("雪橇", "初雪", "松枝"), focus = .84f),
    Bee(BookArtTheme.Sunrise, R.drawable.reading_p092, listOf("蜜蜂", "花朵")),
    Ducks(BookArtTheme.Lake, R.drawable.reading_p093, listOf("鸳鸯", "霞光"), focus = .81f),
    Treehouse(BookArtTheme.Forest, R.drawable.reading_p094, listOf("树屋", "梯子")),
    Turtle(BookArtTheme.Sea, R.drawable.reading_p095, listOf("海龟", "珊瑚", "潜水", "浅海")),
    Runner(BookArtTheme.Sunrise, R.drawable.reading_p096, listOf("跑步"), focus = .70f),
    Roses(BookArtTheme.Garden, R.drawable.reading_p097, listOf("蔷薇", "白兔", "拱门"), focus = .93f),
    Snail(BookArtTheme.Rain, R.drawable.reading_p098, listOf("芭蕉", "蜗牛", "叶片"), focus = .89f),
    Scarecrow(BookArtTheme.Field, R.drawable.reading_p099, listOf("稻草人", "守望", "草帽"), focus = .68f),
    Glacier(BookArtTheme.Snow, R.drawable.reading_p100, listOf("冰川", "雪峰", "极光")),
}

private val byTheme = ReadingArt.entries.groupBy { it.theme }

internal val LibraryReading.painting: ReadingArt?
    get() = ReadingArt.entries.firstOrNull { it.drawable == artwork }

private fun Book_viewpoint.score(words: List<String>): Int = words.sumOf { word ->
    (if (word in title) 12 else 0) + (if (word in content) 2 else 0) + (if (word in example) 1 else 0)
}

// A theme is a constraint, not a picture. Exclude the neighbouring pictures, not their theme.
internal fun readingArt(points: List<Book_viewpoint>): List<ReadingArt> = buildList {
    val usage = IntArray(ReadingArt.entries.size)
    points.forEachIndexed { index, point ->
        val preferred = storedBookArtTheme(point.outline_json)
        val candidates = preferred?.let(byTheme::getValue) ?: ReadingArt.entries
        val imagery = candidates.associateWith { point.score(it.imagery) }
        val scores = if (preferred != null) emptyMap() else themeWords.mapValues { (theme, words) ->
            point.score(words) + byTheme.getValue(theme).maxOf { imagery.getValue(it) }
        }
        val seed = (point.title + point.content + point.example).hashCode()
        val ranked = compareByDescending<ReadingArt> { scores[it.theme] ?: 0 }
            .thenByDescending { imagery.getValue(it) }
            .thenBy { usage[it.ordinal] }
            .thenBy { Math.floorMod(it.ordinal - seed, ReadingArt.entries.size) }
        val art = candidates.filter {
            it != lastOrNull() &&
                (index != points.lastIndex || it != firstOrNull())
        }.minWith(ranked)
        add(art)
        usage[art.ordinal]++
    }
}

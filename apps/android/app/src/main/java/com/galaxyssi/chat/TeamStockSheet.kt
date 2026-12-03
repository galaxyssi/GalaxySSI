package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** A single-unit stock note with explicit counts. Ambiguous prose stays on the ordinary writing path. */
internal class TeamStockSheet private constructor(private val entries: List<Entry>, private val unit: String) {
    private data class Entry(val type: String, val quantity: Int, val quote: String, val site: String = "")
    private val lots = entries.filter { it.type == "stock" }
    private val exclusions = entries.filter { it.type == "unusable" }.associateBy { it.site }
    private val demand = entries.single { it.type == "need" }.quantity.toLong()
    private val available = lots.sumOf { it.quantity.toLong() - (exclusions[it.site]?.quantity ?: 0) }
    private val shortfall = (demand - available).coerceAtLeast(0)
    private val pending = entries.filter { it.type == "pending" }
    private val actions = buildList {
        if (pending.isNotEmpty()) add("confirm_receipt")
        if (exclusions.isNotEmpty()) add("inspect_unusable")
        add("recount_stock")
    }

    fun evidence() = JSONObject().put("unit", unit).put("demand", demand).put("available", available)
        .put("shortfall", shortfall).put("allowed_next_checks", JSONArray(actions))
        .put("entries", JSONArray(entries.map { row ->
            JSONObject().put("kind", row.type).put("quantity", row.quantity).put("source", row.quote)
                .apply { if (row.site.isNotEmpty()) put("site", row.site) }
        }))

    fun checksFor(index: Int, size: Int): JSONArray? = entries.filterIndexed { i, _ -> i % size == index }
        .takeIf { it.isNotEmpty() }?.let { rows -> JSONArray(rows.map { it.quote }) }

    fun render(reply: JSONObject): String {
        require(reply.length() == 1 && reply.opt("next_check") in actions) { "Unsupported stock follow-up." }
        return buildString {
            append("需求为${demand}${unit}，目前可用${available}${unit}。")
            append(if (shortfall > 0) "尚缺${shortfall}${unit}，暂不能承诺足额交付。" else "现有可用数量已满足需求，实际交付仍需确认。")
            append("\n")
            append(lots.joinToString("；") { row ->
                val loss = exclusions[row.site]?.quantity
                if (loss == null) "${row.site}可用${row.quantity}${unit}"
                else "${row.site}实盘${row.quantity}${unit}，其中${loss}${unit}不可用，可用${row.quantity - loss}${unit}"
            })
            append("。")
            entries.singleOrNull { it.type == "plan" }?.let { append("原计划${it.quantity}${unit}，不计入实盘。") }
            if (pending.isNotEmpty()) append("待确认补货${pending.sumOf { it.quantity.toLong() }}${unit}未计入，须以实际到货并验收可用为准。")
            append("\n下一步：")
            append(when (reply.getString("next_check")) {
                "confirm_receipt" -> "向供货方核实补货情况，到货后复核可用数量。"
                "inspect_unusable" -> "复核不可用物品的状态，再更新可交付数量。"
                else -> "按库位复点可用数量，再确认交付安排。"
            })
        }
    }

    companion object {
        private val count = Regex("""(0|[1-9][0-9]{0,8})\s*(台|件|套|箱|册|把|辆|张|份)""")
        private val digit = Regex("""\p{Nd}""")
        private val split = Regex("""[。！？；，,;\n]+""")
        private val day = """(?:周[一二三四五六日天]的?)?"""
        private val need = Regex("""(?:[\p{IsHan}]{0,12}(?:要用|需要|需用)|需求(?:数量)?(?:为|是)?)\s*#(?:可用)?[\p{IsHan}]{0,6}""")
        private val plan = Regex("""$day(?:原|原先的)?(?:备货|装箱|采购)?计划(?:为|是)?\s*#""")
        private val stock = Regex("""([\p{IsHan}A-Za-z]{1,6}[库仓])(?:现有|实有|实盘|有)\s*#\s*(完好|可用)?""")
        private val loss = Regex("""其中\s*#\s*(?:无法开机|损坏|故障|不可用|不能交付)""")
        private val incoming = Regex("""(?:供应商表示|供货方表示)?(?:可能|预计|待)(?:周[一二三四五六日天])?(?:补货|补发|补|到货)\s*#""")
        private val ambiguous = Regex("更正|作废|重复清点|另计|不含|已含|已调出|已领走|冻结|至少|至多|大约|预留|借出|改为|分别|(?:[零〇一二三四五六七八九十百千万两半]+|[０-９]+)\\s*(?:台|件|套|箱|册|把|辆|张|份)")

        fun evaluate(objective: String): TeamStockSheet? {
            if (!Regex("备货说明|库存说明|库存简报|备货简报").containsMatchIn(objective) ||
                !Regex("缺口|差多少|还差|缺多少|足额").containsMatchIn(objective) ||
                Regex("翻译|英文|JSON|表格|逐字|只回答|只输出|虚拟人体|药物|试剂").containsMatchIn(objective) ||
                ambiguous.containsMatchIn(objective) ||
                Regex("不需要|不再|无需|还需|另需|追加|额外|上限|下限|左右|如果|假如|可能需要|预计需要|已到货|已补齐|已转出|(?i:json)").containsMatchIn(objective)) return null
            val rows = mutableListOf<Entry>()
            var last: Entry? = null
            var net = false
            var unit: String? = null
            for (raw in split.split(objective)) {
                val clause = raw.trim()
                if (clause.isEmpty()) continue
                if (!digit.containsMatchIn(clause)) {
                    val status = (last?.type == "unusable" && clause in setOf("不能交付", "不可交付")) ||
                        (last?.type == "pending" && Regex("(?:但)?(?:尚未到货|未确认到货|没有到货确认|尚未确认)").matches(clause))
                    val context = Regex("""(?:记录[\p{IsHan}A-Za-z]{1,4}[：:])?$day(?:实际清点|实盘|清点)""").matches(clause)
                    val instruction = Regex("^(?:请(?:自动组队|组队|独立审核|根据|写|整理|说明)|为.{0,24}写|写|说明|以及|不要编造|不执行|不发送|能不能|离需求|只用|是否|给.{0,15}写)").containsMatchIn(clause)
                    if (!status && !context && !instruction) return null
                    last = null
                    continue
                }
                if (rows.size >= 24) return null
                val mention = count.findAll(clause).singleOrNull() ?: return null
                val masked = clause.replaceRange(mention.range, "#")
                if (digit.containsMatchIn(masked)) return null
                val body = masked.replaceFirst(Regex("""^记录[\p{IsHan}A-Za-z]{1,4}[：:]\s*"""), "")
                val value = mention.groupValues[1].toInt()
                val measure = mention.groupValues[2]
                if (unit != null && unit != measure) return null
                unit = measure
                val lot = stock.matchEntire(body)
                val row = when {
                    need.matches(body) && value > 0 && rows.none { it.type == "need" } -> Entry("need",value,clause)
                    plan.matches(body) && rows.none { it.type == "plan" } -> Entry("plan",value,clause)
                    incoming.matches(body) && rows.none { it.type == "pending" } -> Entry("pending",value,clause)
                    lot != null -> {
                        val site = lot.groupValues[1]
                        if (Regex("和|与|及|合计|以前|可能|原先|未|不").containsMatchIn(site) || rows.any { it.type == "stock" && it.site == site }) return null
                        net = lot.groupValues[2].isNotEmpty()
                        Entry("stock",value,clause,site)
                    }
                    loss.matches(body) -> {
                        val parent = last?.takeIf { it.type == "stock" && !net && value <= it.quantity } ?: return null
                        Entry("unusable",value,clause,parent.site)
                    }
                    else -> return null
                }
                rows += row
                last = row
            }
            if (rows.none { it.type == "stock" } || rows.count { it.type == "need" } != 1) return null
            return TeamStockSheet(rows, unit ?: return null)
        }
    }
}

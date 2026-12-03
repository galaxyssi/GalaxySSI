package com.galaxyssi.chat

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TeamStockSheetTest {
    private val objective = "请自动组队并独立审核最终报告。请写一段备货说明。需求为 26 套。" +
        "原计划为 40 套。东仓实有 9 套，西仓实有 13 套，其中 2 套损坏。预计补货 8 套，尚未到货。说明可用数量、缺口和下一步。"

    @Test fun evidenceBindsTheSubsetToItsParentAndPreservesOriginalQuotes() {
        val sheet = checkNotNull(TeamStockSheet.evaluate(objective))
        val e = sheet.evidence()
        assertEquals(20L, e.getLong("available"))
        assertEquals(6L, e.getLong("shortfall"))
        val rows = e.getJSONArray("entries").let { a -> (0 until a.length()).map(a::getJSONObject) }
        assertEquals(listOf("need","plan","stock","stock","unusable","pending"), rows.map { it.getString("kind") })
        assertEquals("西仓", rows.single { it.getString("kind") == "unusable" }.getString("site"))
        assertTrue(rows.all { it.getString("source") in objective })
        val note = sheet.render(JSONObject().put("next_check", "confirm_receipt"))
        assertTrue("尚缺6套" in note && "可用11套" in note && "补货8套未计入" in note)
    }

    @Test fun changesInCountsOrUnitsRecomputeAndUnknownStatementsDoNotBecomeCertifiedFacts() {
        for (unit in listOf("件","把","台","册")) for (n in listOf(3,12,37)) {
            val text = "请写库存说明。需求为 ${n} ${unit}。南库有 ${n + 7} ${unit}，其中 3 ${unit}不可用。说明缺口。"
            val sheet = checkNotNull(TeamStockSheet.evaluate(text))
            assertEquals(n + 4L, sheet.evidence().getLong("available"))
            assertEquals(0L, sheet.evidence().getLong("shortfall"))
            assertTrue(runCatching { sheet.render(JSONObject().put("next_check", "confirm_receipt")) }.isFailure)
        }
        for (bad in listOf("其中 2 套损坏" to "另有 2 套损坏", "13 套，其中" to "13 套完好，其中",
            "2 套损坏" to "15 套损坏", "西仓" to "东仓", "13 套" to "13 箱", "13 套" to "13.5 套",
            "13 套" to "至少 13 套", "13 套" to "十三套", "西仓实有" to "西仓昨天调出",
            "尚未到货" to "已经到货", "需求为" to "可能需要", "说明可用" to "甲库被封存。说明可用",
            "请写一段备货说明" to "请翻译一段备货说明")) {
            assertNull(bad.toString(), TeamStockSheet.evaluate(objective.replace(bad.first,bad.second)))
        }
    }

    @Test fun reviewerSeesExactRenderedNoteAndMayVetoEvenIfBothWorkersAgreeOnWrongCounts() = runBlocking {
        for (veto in listOf(false,true)) {
            var draft = ""
            val checks = mutableListOf<List<String>>()
            val result = runCatching { runAutoGoalTeamDelivery(objective, TeamResultLabels(), { system, raw ->
                val p = JSONObject(raw)
                when (p.getString("stage")) {
                    "plan" -> JSONObject().put("roles",JSONArray(listOf("Count", "Check dispatch")))
                        .put("synthesis","Claim there are 9").put("final_review","Check the actual note").toString()
                    "role" -> {
                        val a = p.getJSONArray("source_checks")
                        checks += (0 until a.length()).map(a::getString)
                        """{"finding":"Only 9 available.","sum_terms":[26,9,31],"dissent":"null"}"""
                    }
                    "synthesis" -> {
                        assertEquals(stockNoteWriterSystem,system)
                        assertFalse(raw.contains("checked_sum"))
                        assertEquals(6L,p.getJSONObject("source_stock_sheet").getLong("shortfall"))
                        """{"next_check":"confirm_receipt"}"""
                    }
                    "audit" -> {
                        draft = p.getString("draft")
                        assertTrue("目前可用20套" in draft && "尚缺6套" in draft)
                        assertEquals(0,p.getJSONArray("reports").length())
                        if (veto) """{"verdict":"withhold","objection":"The inspection is not signed."}""" else """{"verdict":"accept"}"""
                    }
                    else -> error("Unexpected call")
                }
            }) }
            assertEquals(6, checks.flatten().distinct().size)
            if (veto) assertTrue(result.exceptionOrNull() is TeamAnswerWithheld)
            else assertEquals(draft,result.getOrThrow().text)
        }
    }

    @Test fun inventedOrRepeatedOperandsCannotBePresentedAsSourceBackedArithmetic() = runBlocking {
        runAutoGoalTeamDelivery("Count 7 and 5 spare units. Then independently review the final report.", TeamResultLabels(), { _, raw ->
            val p = JSONObject(raw)
            when (p.getString("stage")) {
                "plan" -> "WORK|-|Count stock\nREVIEW|-|Check draft\nSYNTHESIS|Summarize"
                "role" -> """{"finding":"A guess.","sum_terms":[7,7,0],"dissent":"null"}"""
                "synthesis" -> {
                    val row = p.getJSONArray("reports").getJSONObject(0)
                    assertFalse(row.has("checked_sum"))
                    assertEquals("operands_not_in_source",row.getString("calculation_status"))
                    assertTrue(row.isNull("dissent"))
                    """{"answer":"Count needs checking."}"""
                }
                "audit" -> """{"verdict":"accept"}"""
                else -> error("Unexpected call")
            }
        })
        Unit
    }
}

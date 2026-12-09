package com.lifeassistant.collector

import com.lifeassistant.collector.core.HyperOsAssistantParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperOsAssistantParserTest {

    @Test
    fun `extracts two parcels from real HyperOS minus-one screen and ignores usage and calendar`() {
        val screenshotLines = listOf(
            "Happy everyday",
            "6小时19分钟",
            "1小时47分钟",
            "1小时35分钟",
            "1小时25分钟",
            "27分钟",
            "1个快递待领取",
            "韵达快递",
            "待取件",
            "运单号：435466878765427",
            "顺丰速运",
            "运输中",
            "快递状态已更新，点击查看>>",
            "12月",
            "今日无日程",
            "大雪",
            "12月7日",
            "6天"
        )

        val cards = HyperOsAssistantParser.extractCards(screenshotLines)
        assertEquals(2, cards.size)

        val yunda = cards[0]
        assertEquals("parcel", yunda.categoryHint)
        assertTrue(yunda.title.contains("韵达快递"))
        assertTrue(yunda.title.contains("待取件"))
        assertTrue(yunda.text.contains("5427"))
        // 严禁把完整 15 位运单号明文传出
        assertFalse(yunda.text.contains("435466878765427"))

        val sf = cards[1]
        assertEquals("parcel", sf.categoryHint)
        assertTrue(sf.title.contains("顺丰速运"))
        assertTrue(sf.title.contains("运输中"))
        assertFalse(sf.text.contains("点击查看"))
    }

    @Test
    fun `blocks mode isolates neighbor schedule card and supports status before carrier`() {
        val blocks = listOf(
            listOf(
                "2个快递待领取",
                "待取件",
                "极兔速递",
                "已放至南门菜鸟驿站 运单号：JT501234562508",
                "待取件",
                "韵达快递",
                "运单号：435466878765427"
            ),
            listOf(
                "12月",
                "新建日程",
                "今日无日程"
            )
        )
        val cards = HyperOsAssistantParser.extractCardsFromBlocks(blocks)
        assertEquals(2, cards.size)

        val jt = cards[0]
        assertTrue(jt.title.contains("极兔速递"))
        assertTrue(jt.title.contains("待取件"))
        assertTrue(jt.text.contains("运单尾号：2508"))
        assertTrue(jt.text.contains("南门菜鸟驿站"))
        assertFalse(jt.text.contains("JT501234562508"))
        assertTrue(jt.highPriority)

        val yd = cards[1]
        assertTrue(yd.title.contains("韵达快递"))
        assertTrue(yd.title.contains("待取件"))
        assertTrue(yd.text.contains("运单尾号：5427"))
        assertFalse("绝不能把隔壁日程卡的新建日程串进韵达卡片", yd.text.contains("新建日程"))
    }

    @Test
    fun `distinguishes proxy station sign vs authoritative minus-one sign vs verified picked`() {
        val proxySigned = HyperOsAssistantParser.extractCards(
            listOf("极兔速递", "已由菜鸟驿站签收", "运单号：JT999999992508")
        ).single()
        assertTrue(proxySigned.title.contains("待取件"))

        // 澎湃负一屏自身干净显示「已签收」：直接输出「已签收」并触发快传，且截断隔壁「临近日程」不粘连
        val plainSigned = HyperOsAssistantParser.extractCards(
            listOf("韵达快递", "已签收", "快递状态已更新", "临近日程")
        ).single()
        assertTrue(plainSigned.title.contains("已签收"))
        assertFalse(plainSigned.title.contains("物流已签收"))
        assertFalse("绝不能把隔壁卡片的「临近日程」串进快递正文", plainSigned.text.contains("临近日程"))
        assertTrue(plainSigned.highPriority)

        val verifiedPicked = HyperOsAssistantParser.extractCards(
            listOf("顺丰速运", "已从丰巢取出", "运单号：SF999999991420")
        ).single()
        assertTrue(verifiedPicked.title.contains("已出库取件"))
        assertTrue(verifiedPicked.highPriority)

        // 仅有驿站名、无真实快递公司且无运单尾号时，不生成未知快递卡片
        val unknownStationOnly = HyperOsAssistantParser.extractCards(
            listOf("东柏果园公交站台旁巷内46号妈妈驿站", "待取件")
        )
        assertTrue(unknownStationOnly.isEmpty())
    }

    @Test
    fun `parcel status transition produces a new dedupe hash`() {
        val inTransit = HyperOsAssistantParser.extractCards(
            listOf("顺丰速运", "运输中", "运单号：SF1234567890123")
        ).single()
        val arrived = HyperOsAssistantParser.extractCards(
            listOf("顺丰速运", "待取件", "取件码：3-2-1048", "运单号：SF1234567890123")
        ).single()

        assertNotEquals(inTransit.dedupeHash, arrived.dedupeHash)
        assertTrue(arrived.text.contains("3-2-1048"))
    }

    @Test
    fun `extracts train and flight trip cards with context only`() {
        val lines = listOf(
            "高铁行程",
            "G1234",
            "南京南 → 北京南",
            "检票口 A5 · 14:20 发车",
            "CA1502",
            "首都机场T3 登机口 C18",
            "无关联编号 G9999 只是普通商品型号"
        )

        val cards = HyperOsAssistantParser.extractCards(lines)
        assertEquals(2, cards.size)
        assertEquals("trip", cards[0].categoryHint)
        assertTrue(cards[0].title.contains("G1234"))
        assertEquals("trip", cards[1].categoryHint)
        assertTrue(cards[1].title.contains("CA1502"))
    }

    @Test
    fun `extracts parcels when Compose merges multiple lines into one accessibility text node`() {
        val mergedNodes = listOf(
            "1个快递待领取",
            "韵达快递\n待取件\n运单号：435466878765427",
            "顺丰速运\n运输中\n快递状态已更新，点击查看>>"
        )
        val cards = HyperOsAssistantParser.extractCards(mergedNodes)
        assertEquals(2, cards.size)
        assertTrue(cards[0].title.contains("韵达快递"))
        assertTrue(cards[0].text.contains("5427"))
        assertTrue(cards[1].title.contains("顺丰速运"))
    }

    @Test
    fun `parcel block never spawns fake train card and hub dispatch out does not mark picked`() {
        val blocks = listOf(
            listOf(
                "中通快递",
                "待取件",
                "已到达科技园A座菜鸟驿站 取件码 D1204",
                "单号 YT7482910293"
            ),
            listOf(
                "申通快递",
                "快件已从南京分拨中心已出库发往北京转运中心",
                "YT9988776655"
            )
        )
        val cards = HyperOsAssistantParser.extractCardsFromBlocks(blocks)
        assertEquals(2, cards.size)
        assertTrue("快递块绝不能伪造高铁行程卡", cards.none { it.categoryHint == "trip" })

        val zto = cards[0]
        assertTrue(zto.title.contains("中通快递"))
        assertTrue(zto.title.contains("待取件"))
        assertTrue("行内承运商单号应提取后4位尾号", zto.text.contains("0293"))
        assertFalse("10位承运商单号明文应打码", zto.text.contains("YT7482910293"))

        val sto = cards[1]
        assertFalse("分拨中心已出库绝不能误判为已出库取件", sto.title.contains("已出库取件"))
        assertTrue(sto.text.contains("6655"))
    }

    @Test
    fun `same carrier without tail or code distinguishes two different parcel texts in dedupe hash`() {
        val c1 = HyperOsAssistantParser.extractCards(
            listOf("顺丰速运", "运输中", "已到达上海浦东转运中心")
        ).single()
        val c2 = HyperOsAssistantParser.extractCards(
            listOf("顺丰速运", "运输中", "已到达南京江宁集散中心")
        ).single()
        assertNotEquals(c1.dedupeHash, c2.dedupeHash)
    }
}

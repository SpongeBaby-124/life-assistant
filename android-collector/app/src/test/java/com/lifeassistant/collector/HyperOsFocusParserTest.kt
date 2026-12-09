package com.lifeassistant.collector

import com.lifeassistant.collector.core.HyperOsFocusParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperOsFocusParserTest {

    @Test
    fun `解析澎湃超级岛快递待取JSON并过滤颜色码与图片键`() {
        val raw = """
            {
              "param_v2": {
                "business": "delivery",
                "ticker": "快递已到达驿站",
                "baseInfo": {
                  "type": 2,
                  "title": "待取件",
                  "content": "阳光花园南门菜鸟驿站",
                  "subContent": "取件码 28-3-1024",
                  "colorTitle": "#006EFF"
                },
                "hintInfo": {
                  "title": "2件包裹",
                  "pic": "miui.focus.pic_parcel"
                }
              }
            }
        """.trimIndent()

        val extracted = HyperOsFocusParser.extract(raw)
        assertNotNull(extracted)
        assertEquals("delivery", extracted!!.business)
        assertEquals("待取件", extracted.title)
        assertTrue(extracted.text.contains("菜鸟驿站"))
        assertTrue(extracted.text.contains("28-3-1024"))
        assertTrue(!extracted.text.contains("#006EFF"))
        assertTrue(!extracted.text.contains("miui.focus.pic"))
    }

    @Test
    fun `标准正文为空时融合焦点通知文案且不重复拼接`() {
        val focus = HyperOsFocusParser.FocusExtract(
            business = "train",
            title = "G123 即将检票",
            text = "检票口 B12 · 05车06F号"
        )
        val (title, text) = HyperOsFocusParser.mergeWithStandard("", "", focus)
        assertEquals("G123 即将检票", title)
        assertEquals("检票口 B12 · 05车06F号", text)

        val (title2, text2) = HyperOsFocusParser.mergeWithStandard("G123 即将检票", "检票口 B12", focus)
        assertEquals("G123 即将检票", title2)
        assertEquals("检票口 B12 · 05车06F号", text2)
    }

    @Test
    fun `动态距离与预计时间归一化防止外卖打车秒级刷屏`() {
        val t1 = HyperOsFocusParser.normalizeForDedupe("骑手正在派送 · 距你 450 米 · 预计 5 分钟送达 · 65%")
        val t2 = HyperOsFocusParser.normalizeForDedupe("骑手正在派送 · 距您 320m · 约 3 分钟 · 82%")
        assertEquals(t1, t2)
    }

    @Test
    fun `递归提取澎湃OS3深层嵌套外卖超级岛文案并过滤技术字段`() {
        val deepTakeoutJson = """
            {
              "param_v2": {
                "business": "takeout",
                "param_island": {
                  "islandProperty": 1,
                  "bigIslandArea": {
                    "imageTextInfoLeft": {
                      "type": 1,
                      "picInfo": { "pic": "miui.focus.pic_meituan" },
                      "textInfo": { "title": "老乡鸡(鼓楼店)", "subTitle": "骑手配送中" }
                    },
                    "imageTextInfoRight": {
                      "progressTextInfo": {
                        "textInfo": { "frontTitle": "预计12:35送达", "backTitle": "距你380m" }
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val extracted = HyperOsFocusParser.extract(deepTakeoutJson, extraTicker = "美团外卖")
        assertNotNull(extracted)
        assertEquals("takeout", extracted!!.business)
        val combined = "${extracted.title} ${extracted.text}"
        assertTrue(combined.contains("老乡鸡"))
        assertTrue(combined.contains("骑手配送中"))
        assertTrue(combined.contains("预计12:35送达"))
        assertTrue(!combined.contains("miui.focus.pic_meituan"))
    }

    @Test
    fun `非法或空JSON安全返回null`() {
        assertNull(HyperOsFocusParser.extract(null))
        assertNull(HyperOsFocusParser.extract(""))
        assertNull(HyperOsFocusParser.extract("{not-json"))
    }

    @Test
    fun `支持数值型digit与unit同层拼接并过滤数组纯英文枚举`() {
        val raw = """
            {
              "param_v2": {
                "business": "takeout",
                "baseInfo": {
                  "title": "美团外卖",
                  "content": "骑手配送中"
                },
                "eta": {
                  "digit": 3,
                  "unit": "分钟"
                },
                "tags": ["DELIVERING", "ON_TIME", "准时送达"]
              }
            }
        """.trimIndent()
        val extracted = HyperOsFocusParser.extract(raw)
        assertNotNull(extracted)
        val combined = "${extracted!!.title} ${extracted.text}"
        assertTrue("应保留拼接后的 3分钟：$combined", combined.contains("3分钟"))
        assertTrue(combined.contains("准时送达"))
        assertTrue("应过滤纯英文枚举词：$combined", !combined.contains("DELIVERING"))
        assertTrue("应过滤纯英文枚举词：$combined", !combined.contains("ON_TIME"))
    }
}

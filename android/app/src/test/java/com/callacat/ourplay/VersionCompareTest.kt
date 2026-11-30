package com.callacat.ourplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 版本比较是检查更新的判据核心：调试构建 0.1.0-roundN 必须按数字比，不能当字符串。 */
class VersionCompareTest {
    @Test
    fun roundBuildsCompareNumerically() {
        assertTrue(UpdateChecker.cmpVersion("0.1.0-round11", "0.1.0-round10") > 0)
        assertEquals(0, UpdateChecker.cmpVersion("0.1.0-round10", "0.1.0-round10"))
        assertTrue(UpdateChecker.cmpVersion("0.1.0-round9", "0.1.0-round10") < 0)
    }

    @Test
    fun semverAndPrefixes() {
        assertTrue(UpdateChecker.cmpVersion("v1.2.3", "1.2.2") > 0)
        assertEquals(0, UpdateChecker.cmpVersion("v1.2", "1.2.0"))
        assertTrue(UpdateChecker.cmpVersion("2.0.0", "1.99.99") > 0)
        assertEquals(0, UpdateChecker.cmpVersion("", ""))
    }

    /** ci-latest 的 tag 不带版本号，版本要从资产名里取最高者（round10 > round9）。 */
    @Test
    fun picksHighestAssetVersion() {
        assertEquals(
            "0.1.0-round16",
            UpdateChecker.pickVersionFromNames(
                listOf(
                    "ourplay-0.1.0-round9-debug.apk",
                    "ourplay-0.1.0-round10-debug.apk",
                    "ourplay-0.1.0-round16-debug.apk",
                    "ourplay-apk.sha256",
                    "ourplay-version.json",
                ),
            ),
        )
        assertEquals("", UpdateChecker.pickVersionFromNames(listOf("ourplay-apk.sha256")))
    }
}
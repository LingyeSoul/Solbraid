package com.galiais.agent

import com.galiais.agent.engine.ModelOption
import com.galiais.agent.ui.FileChangeSummary
import com.galiais.agent.ui.deduplicateModelOptions
import com.galiais.agent.ui.effortLabel
import com.galiais.agent.ui.partitionEditedFiles
import com.galiais.agent.engine.normalizeEffortValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EffortLabelAndTimelineListTest {
    @Test
    fun canonicalEffortLabelsAreDistinctAndPreserveNativeTopTiers() {
        val expected = listOf<Pair<String?, String>>(
            null to "默认",
            "none" to "关闭",
            "minimal" to "最低",
            "low" to "低",
            "medium" to "中",
            "high" to "高",
            "xhigh" to "极高",
            "max" to "Max",
            "ultra" to "Ultra",
            "custom-effort" to "custom-effort",
        )
        expected.forEach { (value, label) ->
            assertEquals("Label for $value", label, effortLabel(value))
        }
        val labels = expected.map { effortLabel(it.first) }
        assertEquals("Each tier needs a distinct label", expected.size, labels.toSet().size)
        assertFalse("Native top tiers must avoid conflicting superlatives", labels.any { it == "最高" || it == "超高" })
    }

    @Test
    fun unsetAgentEffortsNormalizeToNull() {
        assertEquals(null, normalizeEffortValue(null))
        assertEquals(null, normalizeEffortValue(""))
        assertEquals(null, normalizeEffortValue(" default "))
        assertEquals("off", normalizeEffortValue("off"))
        assertEquals("medium", normalizeEffortValue("medium"))
    }

    @Test
    fun duplicateModelIdsKeepFirstOccurrenceOrderAndMetadata() {
        val first = ModelOption(
            id = "model-b",
            label = "Original model",
            description = "Original description",
            isDefault = true,
            efforts = listOf("medium", "high"),
            defaultEffort = "high",
        )
        val second = ModelOption(id = "model-a", label = "Second model")
        val third = ModelOption(id = "model-c", label = "Third model")
        val duplicate = first.copy(
            label = "Replacement model",
            description = "Replacement description",
            isDefault = false,
            efforts = listOf("low"),
            defaultEffort = "low",
        )

        val result = deduplicateModelOptions(
            listOf(first, second, duplicate, third, second.copy(label = "Replacement second model")),
        )

        assertEquals(listOf(first, second, third), result)
        assertSame(first, result[0])
        assertSame(second, result[1])
        assertSame(third, result[2])
    }

    @Test
    fun emptyModelListStaysEmpty() {
        assertTrue(deduplicateModelOptions(emptyList()).isEmpty())
    }

    @Test
    fun distinctModelIdsStayUntouchedEvenWithMatchingMetadata() {
        val models = listOf("model-b", "model-a", "model-c").map { id ->
            ModelOption(id = id, label = "Shared label", description = "Shared description")
        }

        val result = deduplicateModelOptions(models)

        assertEquals(models, result)
        models.zip(result).forEach { (original, retained) -> assertSame(original, retained) }
    }

    @Test
    fun emptyFileListHasNoRows() {
        assertPartition(0, primary = 0, inline = 0, remaining = 0)
    }

    @Test
    fun twoFilesStayInPrimaryRows() {
        assertPartition(2, primary = 2, inline = 0, remaining = 0)
    }

    @Test
    fun threeFilesExactlyFillPrimaryRows() {
        assertPartition(3, primary = 3, inline = 0, remaining = 0)
    }

    @Test
    fun tenFilesFitInBoundedExpansion() {
        assertPartition(10, primary = 3, inline = 7, remaining = 0)
    }

    @Test
    fun fifteenFilesExactlyFillInlineCapacity() {
        assertPartition(15, primary = 3, inline = 12, remaining = 0)
    }

    @Test
    fun twoHundredFiftyFilesLeaveTheRestInOverview() {
        assertPartition(250, primary = 3, inline = 12, remaining = 235)
    }

    @Test
    fun customLimitsPreserveOrderAndAllowOverviewOnly() {
        val files = files(20)
        val limited = partitionEditedFiles(files, primaryLimit = 1, inlineOverflowLimit = 2)
        assertEquals(files.take(1), limited.primary)
        assertEquals(files.subList(1, 3), limited.inlineOverflow)
        assertEquals(17, limited.remainingInOverviewCount)

        val overviewOnly = partitionEditedFiles(files, primaryLimit = 0, inlineOverflowLimit = 0)
        assertTrue(overviewOnly.primary.isEmpty())
        assertTrue(overviewOnly.inlineOverflow.isEmpty())
        assertEquals(files.size, overviewOnly.remainingInOverviewCount)
    }

    private fun assertPartition(count: Int, primary: Int, inline: Int, remaining: Int) {
        val files = files(count)
        val partition = partitionEditedFiles(files)
        assertEquals(primary, partition.primary.size)
        assertEquals(inline, partition.inlineOverflow.size)
        assertEquals(remaining, partition.remainingInOverviewCount)
        assertTrue(partition.primary.size <= 3)
        assertTrue(partition.inlineOverflow.size <= 12)
        assertTrue(partition.remainingInOverviewCount >= 0)
        assertEquals(count, partition.primary.size + partition.inlineOverflow.size + partition.remainingInOverviewCount)
        assertEquals(files.take(primary + inline), partition.primary + partition.inlineOverflow)
    }

    private fun files(count: Int): List<FileChangeSummary> = List(count) { index ->
        FileChangeSummary(path = "src/File$index.kt", added = index, removed = 0, diffs = emptyList())
    }
}

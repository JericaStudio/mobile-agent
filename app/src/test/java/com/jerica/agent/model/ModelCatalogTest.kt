package com.jerica.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {

    @Test
    fun everyOptionUsesTheMirrorAndHasKnownOrExplicitlyUnknownSize() {
        assertTrue(ModelCatalog.allOptions.size >= 5)
        for (option in ModelCatalog.allOptions) {
            assertEquals(
                "https://hf-mirror.com/${option.repo}/resolve/main/${option.fileName}",
                option.downloadUrl,
            )
            assertTrue(option.downloadUrl.startsWith("https://hf-mirror.com/"))
            assertTrue("size of ${option.id}", option.sizeBytes == -1L || option.sizeBytes > 100_000_000L)
            assertTrue(option.fileName.endsWith(".gguf"))
            assertTrue(option.quant.isNotBlank())
            assertTrue(option.displayName.isNotBlank())
        }
    }

    @Test
    fun optionIdsAndFileNamesAreUnique() {
        val options = ModelCatalog.allOptions
        assertEquals(options.size, options.map { it.id }.distinct().size)
        assertEquals(options.size, options.map { it.fileName }.distinct().size)
    }

    @Test
    fun primaryListLeadsWithThreeBAndWarnsAboutHalfB() {
        val choices = ModelCatalog.choices(ModelRole.PRIMARY)
        assertEquals(ModelCatalog.qwen3b, choices.first().option)
        assertTrue(choices.first().highlight)
        val half = choices.first { it.option == ModelCatalog.qwen05b }
        assertNotNull("0.5B must carry an explicit warning for the primary role", half.warning)
        assertFalse(half.highlight)
    }

    @Test
    fun secondaryListLeadsWithHalfB() {
        val choices = ModelCatalog.choices(ModelRole.SECONDARY)
        assertEquals(ModelCatalog.qwen05b, choices.first().option)
        assertTrue(choices.first().highlight)
        assertNull(choices.first().warning)
    }

    @Test
    fun findResolvesTheInstalledFileNamePerRole() {
        assertEquals(
            ModelCatalog.qwen3b,
            ModelCatalog.find(ModelRole.PRIMARY, "qwen2.5-3b-instruct-q4_k_m.gguf"),
        )
        assertEquals(
            ModelCatalog.qwen05b,
            ModelCatalog.find(ModelRole.SECONDARY, "qwen2.5-0.5b-instruct-q4_k_m.gguf"),
        )
        assertNull(ModelCatalog.find(ModelRole.SECONDARY, "some-file-imported-via-saf.gguf"))
        assertNull(ModelCatalog.find(ModelRole.SECONDARY, null))
    }

    @Test
    fun pinnedTextModelSizesMatchTheMirrorContentLengths() {
        // These sizes are verified against hf-mirror.com Content-Length and are
        // used to validate that a download finished completely.
        assertEquals(491_400_032L, ModelCatalog.qwen05b.sizeBytes)
        assertEquals(1_117_320_736L, ModelCatalog.qwen15b.sizeBytes)
        assertEquals(2_104_932_768L, ModelCatalog.qwen3b.sizeBytes)
        assertEquals(4_683_074_240L, ModelCatalog.qwen7b.sizeBytes)
        assertEquals(2_019_377_696L, ModelCatalog.llama3b.sizeBytes)
        assertEquals(807_694_464L, ModelCatalog.llama1b.sizeBytes)
        // Hugging Face's UI rounds the two Qwen3-VL files; the downloader
        // discovers Content-Length at runtime rather than inventing a byte count.
        assertEquals(-1L, ModelCatalog.visionModel.sizeBytes)
        assertEquals(-1L, ModelCatalog.visionMmproj.sizeBytes)
    }

    @Test
    fun parsesContentRangeHeaders() {
        assertEquals(100L, parseContentRangeStart("bytes 100-199/200"))
        assertEquals(200L, parseContentRangeTotal("bytes 100-199/200"))
        assertEquals(-1L, parseContentRangeStart("bytes */200"))
        assertEquals(200L, parseContentRangeTotal("bytes */200"))
        assertEquals(0L, parseContentRangeStart("bytes 0-0/500"))
        assertEquals(-1L, parseContentRangeTotal("bytes 0-0/*"))
        assertEquals(-1L, parseContentRangeStart(null))
        assertEquals(-1L, parseContentRangeTotal(""))
        assertEquals(-1L, parseContentRangeStart("items 1-2/3"))
        assertEquals(-1L, parseContentRangeTotal("bytes 0-9"))
    }

    @Test
    fun formatsTransferSpeed() {
        assertEquals("", formatSpeed(0L))
        assertEquals("500 KB/s", formatSpeed(500L * 1024L))
        assertEquals("3.7 MB/s", formatSpeed((3.7 * 1024 * 1024).toLong()))
    }
}
